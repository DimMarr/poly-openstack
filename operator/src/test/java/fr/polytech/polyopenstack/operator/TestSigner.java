package fr.polytech.polyopenstack.operator;

import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequest;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.io.StringReader;
import java.math.BigInteger;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequest;

/**
 * Plays kube-controller-manager's kube-apiserver-client signer on the mock API server: signs the
 * approved CSRs with a throw-away CA, honouring expirationSeconds.
 */
final class TestSigner implements AutoCloseable {

    static final String CA_PEM;
    private static final KeyPair CA_KEYS;
    private static final X509CertificateHolder CA;

    static {
        try {
            CA_KEYS = CredentialsIssuer.newKeyPair();
            X500Name name = new X500Name("CN=test-ca");
            CA = new JcaX509v3CertificateBuilder(name, BigInteger.ONE, new Date(), Date.from(Instant.now().plus(Duration.ofDays(365))),
                    name, CA_KEYS.getPublic()).build(new JcaContentSignerBuilder("SHA256withECDSA").build(CA_KEYS.getPrivate()));
            CA_PEM = new String(CredentialsIssuer.pem(new JcaX509CertificateConverter().getCertificate(CA)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private final KubernetesClient client;
    private final Thread thread;
    private volatile boolean running = true;

    TestSigner(KubernetesClient client) {
        this.client = client;
        this.thread = new Thread(this::loop, "test-signer");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        while (running) {
            try {
                for (CertificateSigningRequest csr : client.certificates().v1().certificateSigningRequests().list().getItems()) {
                    boolean approved = csr.getStatus() != null && csr.getStatus().getConditions() != null
                            && csr.getStatus().getConditions().stream().anyMatch(c -> "Approved".equals(c.getType()));
                    if (approved && (csr.getStatus().getCertificate() == null || csr.getStatus().getCertificate().isEmpty())) {
                        csr.getStatus().setCertificate(Base64.getEncoder().encodeToString(sign(csr)));
                        client.certificates().v1().certificateSigningRequests().resource(csr).updateStatus();
                    }
                }
                Thread.sleep(100);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                // Raced with a deletion: retry on the next round.
            }
        }
    }

    private static byte[] sign(CertificateSigningRequest csr) throws Exception {
        String pem = new String(Base64.getDecoder().decode(csr.getSpec().getRequest()));
        PKCS10CertificationRequest request;
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            request = (PKCS10CertificationRequest) parser.readObject();
        }
        Instant now = Instant.now();
        X509CertificateHolder certificate = new JcaX509v3CertificateBuilder(CA.getSubject(), BigInteger.valueOf(now.toEpochMilli()),
                Date.from(now), Date.from(now.plusSeconds(csr.getSpec().getExpirationSeconds())),
                request.getSubject(), new JcaPKCS10CertificationRequest(request).getPublicKey())
                .build(new JcaContentSignerBuilder("SHA256withECDSA").build(CA_KEYS.getPrivate()));
        return CredentialsIssuer.pem(new JcaX509CertificateConverter().getCertificate(certificate));
    }

    @Override
    public void close() {
        running = false;
        thread.interrupt();
    }
}
