package fr.polytech.polyopenstack.operator;

import static fr.polytech.polyopenstack.model.PolyOpenStack.LABEL_MANAGED_BY;
import static fr.polytech.polyopenstack.model.PolyOpenStack.LABEL_OWNER;
import static fr.polytech.polyopenstack.model.PolyOpenStack.MANAGED_BY_VALUE;

import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequest;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.x500.AttributeTypeAndValue;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequest;

/**
 * Decides whether the controller may approve a CertificateSigningRequest (rule 3 of CLAUDE.md,
 * docs/ARCHITECTURE.md section 9.2). The approval right could otherwise issue a certificate for
 * any identity, {@code system:masters} included, so every condition below must hold:
 * <ul>
 * <li>the CSR is the one this controller just created: name, labels and the exact request bytes;</li>
 * <li>signer {@code kubernetes.io/kube-apiserver-client}, usage {@code client auth} only;</li>
 * <li>the PKCS#10 signature is valid and the request carries no attribute (no extension, no SAN);</li>
 * <li>the subject is exactly {@code CN=polyopenstack:<name>, O=<group of the account's role>}.</li>
 * </ul>
 */
public final class CsrApprovalPolicy {

    public static final String SIGNER = "kubernetes.io/kube-apiserver-client";
    public static final String USAGE = "client auth";

    private CsrApprovalPolicy() {
    }

    /** CSR names chosen by the controller start with this prefix. */
    public static String namePrefix(String username) {
        return "polyopenstack-" + username + "-";
    }

    /**
     * @param expectedRequestPem the PEM request the controller generated for this CSR
     * @return the reasons to refuse; empty when the CSR may be approved
     */
    public static List<String> refusals(CertificateSigningRequest csr, String username, String expectedCommonName,
                                        String expectedOrganization, byte[] expectedRequestPem) {
        List<String> refusals = new ArrayList<>();
        String name = csr.getMetadata() != null ? csr.getMetadata().getName() : null;
        if (name == null || !name.startsWith(namePrefix(username))) {
            refusals.add("name " + name + " was not chosen by the controller");
        }
        Map<String, String> labels = csr.getMetadata() != null ? csr.getMetadata().getLabels() : null;
        if (labels == null || !MANAGED_BY_VALUE.equals(labels.get(LABEL_MANAGED_BY))
                || !username.equals(labels.get(LABEL_OWNER))) {
            refusals.add("labels do not mark a CSR of the controller for " + username);
        }
        if (csr.getSpec() == null) {
            refusals.add("no spec");
            return refusals;
        }
        if (!SIGNER.equals(csr.getSpec().getSignerName())) {
            refusals.add("signer " + csr.getSpec().getSignerName() + " instead of " + SIGNER);
        }
        if (!List.of(USAGE).equals(csr.getSpec().getUsages())) {
            refusals.add("usages " + csr.getSpec().getUsages() + " instead of [" + USAGE + "]");
        }
        byte[] requestPem;
        try {
            requestPem = Base64.getDecoder().decode(Objects.requireNonNullElse(csr.getSpec().getRequest(), ""));
        } catch (IllegalArgumentException e) {
            refusals.add("request is not base64");
            return refusals;
        }
        if (!Arrays.equals(requestPem, expectedRequestPem)) {
            refusals.add("request differs from the one the controller generated");
        }
        refusals.addAll(requestRefusals(requestPem, expectedCommonName, expectedOrganization));
        return refusals;
    }

    /** Checks of the PKCS#10 request itself. */
    static List<String> requestRefusals(byte[] requestPem, String expectedCommonName, String expectedOrganization) {
        PKCS10CertificationRequest request;
        try (PEMParser parser = new PEMParser(new StringReader(new String(requestPem, StandardCharsets.US_ASCII)))) {
            Object parsed = parser.readObject();
            if (!(parsed instanceof PKCS10CertificationRequest r)) {
                return List.of("request is not a PEM certificate request");
            }
            request = r;
        } catch (IOException | RuntimeException e) {
            return List.of("request cannot be parsed: " + e.getMessage());
        }
        List<String> refusals = new ArrayList<>();
        try {
            JcaPKCS10CertificationRequest jca = new JcaPKCS10CertificationRequest(request);
            if (!request.isSignatureValid(new JcaContentVerifierProviderBuilder().build(jca.getPublicKey()))) {
                refusals.add("request signature is invalid");
            }
        } catch (Exception e) {
            refusals.add("request signature cannot be verified: " + e.getMessage());
        }
        if (request.getAttributes().length != 0) {
            refusals.add("request carries attributes (extensions, SANs)");
        }
        RDN[] rdns = request.getSubject().getRDNs();
        boolean subjectOk = rdns.length == 2
                && Arrays.stream(rdns).noneMatch(RDN::isMultiValued)
                && count(rdns, BCStyle.CN, expectedCommonName) == 1
                && count(rdns, BCStyle.O, expectedOrganization) == 1;
        if (!subjectOk) {
            refusals.add("subject " + request.getSubject() + " instead of CN=" + expectedCommonName
                    + ", O=" + expectedOrganization);
        }
        return refusals;
    }

    private static long count(RDN[] rdns, ASN1ObjectIdentifier type, String value) {
        return Arrays.stream(rdns)
                .map(RDN::getFirst)
                .filter(atv -> type.equals(atv.getType()))
                .map(AttributeTypeAndValue::getValue)
                .filter(v -> v instanceof ASN1String str && value.equals(str.getString()))
                .count();
    }
}
