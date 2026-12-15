package fr.polytech.polyopenstack.operator;

import static fr.polytech.polyopenstack.model.PolyOpenStack.*;

import fr.polytech.polyopenstack.model.PolyUser;
import io.fabric8.kubernetes.api.model.Config;
import io.fabric8.kubernetes.api.model.ConfigBuilder;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequest;
import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequestBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import jakarta.inject.Singleton;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.bouncycastle.util.io.pem.PemObject;
import org.bouncycastle.util.io.pem.PemWriter;
import org.jboss.logging.Logger;

/**
 * Issues the kubeconfig of an account (docs/ARCHITECTURE.md section 9.3, docs/adr/0006): ECDSA
 * P-256 key generated in memory, CSR for {@code kubernetes.io/kube-apiserver-client}, approval
 * guarded by {@link CsrApprovalPolicy}, kubeconfig built around the signed certificate. The CSR
 * is deleted afterwards; the private key only ever exists in the returned kubeconfig.
 */
@Singleton
public class CredentialsIssuer {

    private static final Logger LOG = Logger.getLogger(CredentialsIssuer.class);
    /** Published by Kubernetes in every namespace; the CA that signs the API server certificate. */
    static final String ROOT_CA_CONFIG_MAP = "kube-root-ca.crt";
    static final String CONTEXT = "polyopenstack";

    public record Issued(String kubeconfig, Instant notAfter) {
    }

    private final KubernetesClient client;
    private final OperatorConfig config;
    private final CsrApprover approver;

    public CredentialsIssuer(KubernetesClient client, OperatorConfig config, CsrApprover approver) {
        this.client = client;
        this.config = config;
        this.approver = approver;
    }

    /**
     * @param namespace default namespace of the kubeconfig context, null for none (admins)
     */
    public Issued issue(PolyUser user, String group, String namespace) throws GeneralSecurityException, IOException {
        String username = TenantObjects.name(user);
        String commonName = kubernetesUser(username);
        deletePendingRequests(username);

        KeyPair keys = newKeyPair();
        byte[] requestPem = pem(certificationRequest(keys, commonName, group));
        String csrName = CsrApprovalPolicy.namePrefix(username) + Instant.now().getEpochSecond();
        CertificateSigningRequest csr = new CertificateSigningRequestBuilder()
                .withNewMetadata()
                .withName(csrName)
                .withLabels(TenantObjects.labels(user))
                .endMetadata()
                .withNewSpec()
                .withSignerName(CsrApprovalPolicy.SIGNER)
                .withUsages(CsrApprovalPolicy.USAGE)
                .withExpirationSeconds((int) config.credentials().validity().toSeconds())
                .withRequest(Base64.getEncoder().encodeToString(requestPem))
                .endSpec()
                .build();
        var csrs = client.certificates().v1().certificateSigningRequests();
        try {
            // Check what the API server stored, not what was sent.
            CertificateSigningRequest stored = csrs.resource(csr).create();
            List<String> refusals = CsrApprovalPolicy.refusals(stored, username, commonName, group, requestPem);
            if (!refusals.isEmpty()) {
                throw new IllegalStateException("Refusing to approve CSR " + csrName + ": " + String.join("; ", refusals));
            }
            approver.approve(csrName, username);
            X509Certificate certificate = waitForCertificate(csrName);
            LOG.infof("Issued a certificate for %s (%s), valid until %s", commonName, group,
                    certificate.getNotAfter().toInstant());
            return new Issued(kubeconfig(username, namespace, certificate, keys),
                    certificate.getNotAfter().toInstant());
        } finally {
            csrs.withName(csrName).delete();
        }
    }

    /** CSRs left by an interrupted issuance; also called by the finalizer. */
    public void deletePendingRequests(String username) {
        var csrs = client.certificates().v1().certificateSigningRequests();
        // One by one: a collection delete would need the deletecollection verb.
        csrs.withLabel(LABEL_MANAGED_BY, MANAGED_BY_VALUE).withLabel(LABEL_OWNER, username).list().getItems()
                .forEach(csr -> csrs.withName(csr.getMetadata().getName()).delete());
    }

    private X509Certificate waitForCertificate(String csrName) throws GeneralSecurityException {
        long deadline = System.nanoTime() + config.credentials().signingTimeout().toNanos();
        while (System.nanoTime() < deadline) {
            CertificateSigningRequest current = client.certificates().v1().certificateSigningRequests()
                    .withName(csrName).get();
            String certificate = current != null && current.getStatus() != null ? current.getStatus().getCertificate() : null;
            if (certificate != null && !certificate.isEmpty()) {
                return (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(Base64.getDecoder().decode(certificate)));
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for CSR " + csrName, e);
            }
        }
        throw new IllegalStateException("CSR " + csrName + " was approved but not signed within "
                + config.credentials().signingTimeout().toSeconds() + "s");
    }

    String kubeconfig(String username, String namespace, X509Certificate certificate, KeyPair keys) throws IOException {
        String authInfo = kubernetesUser(username);
        Config kubeconfig = new ConfigBuilder()
                .withApiVersion("v1")
                .withKind("Config")
                .addNewCluster().withName(CONTEXT).withNewCluster()
                .withServer(config.kube().publicUrl())
                .withCertificateAuthorityData(base64(clusterCa()))
                .endCluster().endCluster()
                .addNewUser().withName(authInfo).withNewUser()
                .withClientCertificateData(base64(pem(certificate)))
                .withClientKeyData(base64(privateKeyPem(keys.getPrivate())))
                .endUser().endUser()
                .addNewContext().withName(CONTEXT).withNewContext()
                .withCluster(CONTEXT).withUser(authInfo).withNamespace(namespace)
                .endContext().endContext()
                .withCurrentContext(CONTEXT)
                .build();
        return Serialization.asYaml(kubeconfig);
    }

    private byte[] clusterCa() {
        ConfigMap ca = client.configMaps().inNamespace(SYSTEM_NAMESPACE).withName(ROOT_CA_CONFIG_MAP).get();
        if (ca == null || ca.getData() == null || ca.getData().get("ca.crt") == null) {
            throw new IllegalStateException("ConfigMap " + SYSTEM_NAMESPACE + "/" + ROOT_CA_CONFIG_MAP + " has no ca.crt");
        }
        return ca.getData().get("ca.crt").getBytes(StandardCharsets.US_ASCII);
    }

    static KeyPair newKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    static PKCS10CertificationRequest certificationRequest(KeyPair keys, String commonName, String organization) {
        try {
            var subject = new X500NameBuilder(BCStyle.INSTANCE)
                    .addRDN(BCStyle.O, organization)
                    .addRDN(BCStyle.CN, commonName)
                    .build();
            return new JcaPKCS10CertificationRequestBuilder(subject, keys.getPublic())
                    .build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate()));
        } catch (OperatorCreationException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] pem(Object object) throws IOException {
        StringWriter out = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(out)) {
            writer.writeObject(object);
        }
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * PKCS#8 "PRIVATE KEY" block. JcaPEMWriter labels an EC key "EC PRIVATE KEY" (SEC1) while
     * writing its PKCS#8 encoding, which neither kubectl nor openssl can read.
     */
    static byte[] privateKeyPem(PrivateKey key) throws IOException {
        StringWriter out = new StringWriter();
        try (PemWriter writer = new PemWriter(out)) {
            writer.writeObject(new PemObject("PRIVATE KEY", key.getEncoded()));
        }
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }
}
