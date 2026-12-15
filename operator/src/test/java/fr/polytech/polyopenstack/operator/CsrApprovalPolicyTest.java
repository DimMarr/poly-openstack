package fr.polytech.polyopenstack.operator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequest;
import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequestBuilder;
import java.security.KeyPair;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.junit.jupiter.api.Test;

/** The controller approves its own requests for the exact identity, and nothing else (rule 3). */
class CsrApprovalPolicyTest {

    static final String CN = "polyopenstack:alice";
    static final String USERS = "polyopenstack:users";
    static final KeyPair KEYS;

    static {
        try {
            KEYS = CredentialsIssuer.newKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] request(String subject) throws Exception {
        return CredentialsIssuer.pem(new JcaPKCS10CertificationRequestBuilder(new X500Name(subject), KEYS.getPublic())
                .build(new JcaContentSignerBuilder("SHA256withECDSA").build(KEYS.getPrivate())));
    }

    static CertificateSigningRequest csr(String name, Map<String, String> labels, String signer, List<String> usages,
                                         byte[] request) {
        return new CertificateSigningRequestBuilder()
                .withNewMetadata().withName(name).withLabels(labels).endMetadata()
                .withNewSpec().withSignerName(signer).withUsages(usages)
                .withRequest(Base64.getEncoder().encodeToString(request)).endSpec()
                .build();
    }

    static final Map<String, String> LABELS = Map.of(
            "app.kubernetes.io/managed-by", "polyopenstack", "polyopenstack.polytech.fr/owner", "alice");

    static List<String> check(CertificateSigningRequest csr, byte[] expected) {
        return CsrApprovalPolicy.refusals(csr, "alice", CN, USERS, expected);
    }

    static CertificateSigningRequest valid(byte[] request) {
        return csr("polyopenstack-alice-1", LABELS, CsrApprovalPolicy.SIGNER, List.of("client auth"), request);
    }

    @Test
    void approvesTheControllersOwnRequest() throws Exception {
        byte[] request = CredentialsIssuer.pem(CredentialsIssuer.certificationRequest(KEYS, CN, USERS));
        assertEquals(List.of(), check(valid(request), request));
    }

    @Test
    void refusesSystemMasters() throws Exception {
        byte[] request = request("CN=polyopenstack:alice,O=system:masters");
        assertFalse(check(valid(request), request).isEmpty());
    }

    @Test
    void refusesAnExtraOrganization() throws Exception {
        byte[] request = request("CN=polyopenstack:alice,O=polyopenstack:users,O=system:masters");
        assertFalse(check(valid(request), request).isEmpty());
    }

    @Test
    void refusesTheAdminGroupForAUser() throws Exception {
        byte[] request = request("CN=polyopenstack:alice,O=polyopenstack:admins");
        assertFalse(check(valid(request), request).isEmpty());
    }

    @Test
    void refusesAnotherUser() throws Exception {
        byte[] request = request("CN=polyopenstack:bob,O=polyopenstack:users");
        assertFalse(check(valid(request), request).isEmpty());
    }

    @Test
    void refusesAMultiValuedRdn() throws Exception {
        byte[] request = request("CN=polyopenstack:alice+O=polyopenstack:users");
        assertFalse(check(valid(request), request).isEmpty());
    }

    @Test
    void refusesAnExtraAttribute() throws Exception {
        byte[] request = request("CN=polyopenstack:alice,O=polyopenstack:users,OU=x");
        assertFalse(check(valid(request), request).isEmpty());
    }

    @Test
    void refusesExtensionsSuchAsSans() throws Exception {
        ExtensionsGenerator extensions = new ExtensionsGenerator();
        extensions.addExtension(Extension.subjectAlternativeName, false,
                new GeneralNames(new GeneralName(GeneralName.dNSName, "kubernetes")));
        byte[] request = CredentialsIssuer.pem(new JcaPKCS10CertificationRequestBuilder(
                new X500Name("CN=polyopenstack:alice,O=polyopenstack:users"), KEYS.getPublic())
                .addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, extensions.generate())
                .build(new JcaContentSignerBuilder("SHA256withECDSA").build(KEYS.getPrivate())));
        assertTrue(check(valid(request), request).stream().anyMatch(r -> r.contains("attributes")));
    }

    @Test
    void refusesARequestItDidNotGenerate() throws Exception {
        byte[] ours = CredentialsIssuer.pem(CredentialsIssuer.certificationRequest(KEYS, CN, USERS));
        byte[] theirs = CredentialsIssuer.pem(CredentialsIssuer.certificationRequest(CredentialsIssuer.newKeyPair(), CN, USERS));
        assertTrue(check(valid(theirs), ours).stream().anyMatch(r -> r.contains("differs")));
    }

    @Test
    void refusesAnotherSignerOrUsage() throws Exception {
        byte[] request = CredentialsIssuer.pem(CredentialsIssuer.certificationRequest(KEYS, CN, USERS));
        assertFalse(check(csr("polyopenstack-alice-1", LABELS, "kubernetes.io/kubelet-serving",
                List.of("client auth"), request), request).isEmpty());
        assertFalse(check(csr("polyopenstack-alice-1", LABELS, CsrApprovalPolicy.SIGNER,
                List.of("client auth", "server auth"), request), request).isEmpty());
    }

    @Test
    void refusesACsrWithoutTheControllersNameAndLabels() throws Exception {
        byte[] request = CredentialsIssuer.pem(CredentialsIssuer.certificationRequest(KEYS, CN, USERS));
        assertFalse(check(csr("alice-csr", LABELS, CsrApprovalPolicy.SIGNER, List.of("client auth"), request),
                request).isEmpty());
        assertFalse(check(csr("polyopenstack-alice-1", Map.of("polyopenstack.polytech.fr/owner", "bob"),
                CsrApprovalPolicy.SIGNER, List.of("client auth"), request), request).isEmpty());
    }

    @Test
    void refusesATamperedSignature() throws Exception {
        byte[] request = CredentialsIssuer.pem(CredentialsIssuer.certificationRequest(KEYS, CN, USERS));
        String pem = new String(request);
        // Flip one character of the base64 body, near the end (the signature).
        int i = pem.lastIndexOf("-----END") - 10;
        char c = pem.charAt(i) == 'A' ? 'B' : 'A';
        byte[] tampered = (pem.substring(0, i) + c + pem.substring(i + 1)).getBytes();
        assertFalse(CsrApprovalPolicy.requestRefusals(tampered, CN, USERS).isEmpty());
    }
}
