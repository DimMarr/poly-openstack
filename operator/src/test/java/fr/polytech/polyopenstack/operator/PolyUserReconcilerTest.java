package fr.polytech.polyopenstack.operator;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec;
import fr.polytech.polyopenstack.model.PolyUserStatus;
import io.fabric8.kubernetes.api.model.Config;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Reconciliation against the fabric8 mock API server (CRUD mode), with {@link TestSigner} in
 * place of kube-controller-manager. RBAC, admission and garbage collection are not simulated:
 * tests/e2e/t1.sh, t2.sh and t4.sh cover them on a real cluster.
 */
@QuarkusTest
@WithKubernetesTestServer
class PolyUserReconcilerTest {

    static final Duration TIMEOUT = Duration.ofSeconds(30);

    @Inject
    KubernetesClient client;

    TestSigner signer;

    @BeforeEach
    void setUp() {
        client.configMaps().inNamespace("polyopenstack-system").resource(new ConfigMapBuilder()
                .withNewMetadata().withName("kube-root-ca.crt").endMetadata()
                .addToData("ca.crt", TestSigner.CA_PEM).build()).createOr(r -> r.update());
        signer = new TestSigner(client);
    }

    @AfterEach
    void tearDown() {
        signer.close();
    }

    PolyUser create(String name, PolyUserSpec spec) {
        PolyUser user = new PolyUser();
        user.setMetadata(new ObjectMetaBuilder().withName(name).build());
        user.setSpec(spec);
        return client.resource(user).create();
    }

    PolyUser awaitReady(String name) {
        await().atMost(TIMEOUT).untilAsserted(() -> {
            PolyUser current = client.resources(PolyUser.class).withName(name).get();
            assertNotNull(current.getStatus(), "status not written yet");
            assertEquals(current.getMetadata().getGeneration(), current.getStatus().observedGeneration);
            assertEquals(PolyUserStatus.Phase.Ready, current.getStatus().phase, current.getStatus().message);
        });
        return client.resources(PolyUser.class).withName(name).get();
    }

    static X509Certificate certificate(Secret secret) throws Exception {
        String kubeconfig = new String(Base64.getDecoder().decode(secret.getData().get("kubeconfig")));
        Config config = Serialization.unmarshal(kubeconfig, Config.class);
        byte[] pem = Base64.getDecoder().decode(config.getUsers().get(0).getUser().getClientCertificateData());
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(pem));
    }

    @Test
    void userAccountIsMaterialised() throws Exception {
        PolyUserSpec spec = new PolyUserSpec();
        spec.quota = new PolyUserSpec.Quota();
        spec.quota.vms = 1;
        PolyUser alice = awaitReady(create("alice", spec).getMetadata().getName());

        assertEquals("user-alice", alice.getStatus().namespace);
        assertEquals(5, alice.getStatus().conditions.size());
        assertTrue(alice.getStatus().conditions.stream().allMatch(c -> "True".equals(c.getStatus())));
        assertTrue(alice.getMetadata().getFinalizers().contains("polyopenstack.polytech.fr/cleanup"));

        var ns = client.namespaces().withName("user-alice").get();
        assertEquals("alice", ns.getMetadata().getLabels().get("polyopenstack.polytech.fr/owner"));
        assertEquals("baseline", ns.getMetadata().getLabels().get("pod-security.kubernetes.io/enforce"));
        assertEquals(alice.getMetadata().getUid(), ns.getMetadata().getOwnerReferences().get(0).getUid());

        var quota = client.resourceQuotas().inNamespace("user-alice").withName("polyopenstack-quota").get();
        assertEquals(new Quantity("1"), quota.getSpec().getHard().get("count/virtualmachines.kubevirt.io"));
        assertNotNull(client.limitRanges().inNamespace("user-alice").withName("polyopenstack-defaults").get());
        assertNotNull(client.rbac().roleBindings().inNamespace("user-alice").withName("polyopenstack-user").get());
        assertNotNull(client.rbac().roleBindings().inNamespace("polyopenstack-images")
                .withName("polyopenstack-image-clone-alice").get());
        assertNotNull(client.genericKubernetesResources(PolyUserReconciler.CCNP).withName("polyopenstack-tenant-alice").get());
        assertNotNull(client.genericKubernetesResources(PolyUserReconciler.CNP).inNamespace("user-alice")
                .withName("polyopenstack-baseline").get());

        Secret secret = client.secrets().inNamespace("user-alice").withName("polyopenstack-kubeconfig").get();
        String kubeconfig = new String(Base64.getDecoder().decode(secret.getData().get("kubeconfig")));
        Config config = Serialization.unmarshal(kubeconfig, Config.class);
        assertEquals("https://162.38.112.223:6443", config.getClusters().get(0).getCluster().getServer());
        assertEquals("user-alice", config.getContexts().get(0).getContext().getNamespace());
        X509Certificate certificate = certificate(secret);
        // The key is a PKCS#8 "PRIVATE KEY" block (what kubectl parses) matching the certificate.
        String keyPem = new String(Base64.getDecoder().decode(config.getUsers().get(0).getUser().getClientKeyData()));
        assertTrue(keyPem.startsWith("-----BEGIN PRIVATE KEY-----"), keyPem);
        PrivateKey key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.getMimeDecoder()
                .decode(keyPem.replaceAll("-----[A-Z ]+-----", ""))));
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(new byte[] {1});
        byte[] signature = signer.sign();
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(certificate.getPublicKey());
        verifier.update(new byte[] {1});
        assertTrue(verifier.verify(signature), "private key matches the certificate");
        assertEquals("CN=polyopenstack:alice,O=polyopenstack:users", certificate.getSubjectX500Principal().getName());
        Duration validity = Duration.between(certificate.getNotBefore().toInstant(), certificate.getNotAfter().toInstant());
        assertTrue(validity.toDays() >= 89 && validity.toDays() <= 90, "90-day certificate: " + validity);
        assertEquals(certificate.getNotAfter().toInstant().toString(), alice.getStatus().certificateNotAfter);
        assertTrue(client.certificates().v1().certificateSigningRequests().list().getItems().isEmpty(), "CSR deleted");
    }

    @Test
    void quotaChangesAndSuspensionAreApplied() {
        create("carol", new PolyUserSpec());
        PolyUser carol = awaitReady("carol");
        String notAfter = carol.getStatus().certificateNotAfter;

        carol.getSpec().quota = new PolyUserSpec.Quota();
        carol.getSpec().quota.memory = "3Gi";
        carol.getSpec().suspended = true;
        client.resource(carol).update();
        await().atMost(TIMEOUT).untilAsserted(() -> {
            var quota = client.resourceQuotas().inNamespace("user-carol").withName("polyopenstack-quota").get();
            assertEquals(new Quantity("3Gi"), quota.getSpec().getHard().get("requests.memory"));
            assertNull(client.rbac().roleBindings().inNamespace("user-carol").withName("polyopenstack-user").get());
        });
        assertEquals(notAfter, awaitReady("carol").getStatus().certificateNotAfter, "no reissue without reason");

        carol = client.resources(PolyUser.class).withName("carol").get();
        carol.getSpec().suspended = false;
        client.resource(carol).update();
        await().atMost(TIMEOUT).untilAsserted(() ->
                assertNotNull(client.rbac().roleBindings().inNamespace("user-carol").withName("polyopenstack-user").get()));
    }

    @Test
    void adminAccountGetsClusterRightsAndASystemKubeconfig() throws Exception {
        PolyUserSpec spec = new PolyUserSpec();
        spec.role = PolyUserSpec.Role.admin;
        create("root", spec);
        PolyUser root = awaitReady("root");

        assertNull(root.getStatus().namespace);
        assertEquals("polyopenstack-kubeconfig-root", root.getStatus().kubeconfigSecret);
        assertNull(client.namespaces().withName("user-root").get(), "no namespace for an admin");
        assertEquals("polyopenstack-admin", client.rbac().clusterRoleBindings()
                .withName("polyopenstack-admin-root").get().getRoleRef().getName());
        Secret secret = client.secrets().inNamespace("polyopenstack-system").withName("polyopenstack-kubeconfig-root").get();
        assertEquals("CN=polyopenstack:root,O=polyopenstack:admins",
                certificate(secret).getSubjectX500Principal().getName());
    }

    @Test
    void deletionRemovesTheClusterScopedObjects() {
        create("dave", new PolyUserSpec());
        awaitReady("dave");
        assertNotNull(client.genericKubernetesResources(PolyUserReconciler.CCNP).withName("polyopenstack-tenant-dave").get());

        client.resources(PolyUser.class).withName("dave").delete();
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertNull(client.resources(PolyUser.class).withName("dave").get());
            assertNull(client.genericKubernetesResources(PolyUserReconciler.CCNP).withName("polyopenstack-tenant-dave").get());
        });
    }

    @Test
    void renewalIsDecidedFromTheSecretAnnotations() {
        Duration renewBefore = Duration.ofDays(30);
        Instant now = Instant.parse("2027-01-01T00:00:00Z");
        Secret valid = new io.fabric8.kubernetes.api.model.SecretBuilder().withNewMetadata()
                .addToAnnotations(PolyUserReconciler.ANNOTATION_NOT_AFTER, "2027-03-01T00:00:00Z")
                .addToAnnotations(PolyUserReconciler.ANNOTATION_KUBE_GROUP, "polyopenstack:users")
                .addToAnnotations(PolyUserReconciler.ANNOTATION_SERVER, TestConfig.PUBLIC_URL)
                .endMetadata().addToData("kubeconfig", "eA==").build();
        assertNull(PolyUserReconciler.renewalReason(valid, "polyopenstack:users", TestConfig.PUBLIC_URL, now, renewBefore));
        assertNotNull(PolyUserReconciler.renewalReason(null, "polyopenstack:users", TestConfig.PUBLIC_URL, now, renewBefore));
        assertNotNull(PolyUserReconciler.renewalReason(valid, "polyopenstack:admins", TestConfig.PUBLIC_URL, now, renewBefore), "role change");
        assertNotNull(PolyUserReconciler.renewalReason(valid, "polyopenstack:users", "https://other:6443", now, renewBefore), "server change");
        assertNotNull(PolyUserReconciler.renewalReason(valid, "polyopenstack:users", TestConfig.PUBLIC_URL,
                Instant.parse("2027-02-01T00:00:00Z"), renewBefore), "expires within 30 days");
    }
}
