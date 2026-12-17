package fr.polytech.polyopenstack.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.polytech.polyopenstack.api.accounts.AccountMaintenance;
import fr.polytech.polyopenstack.api.audit.AuditStore;
import fr.polytech.polyopenstack.api.auth.CredentialStore;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.kube.QuotaPreflight;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.mockwebserver.http.RecordedRequest;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.KubernetesServer;
import io.quarkus.test.kubernetes.client.KubernetesTestServer;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * API core against the fabric8 mock API server (no RBAC: Kubernetes refusals are covered by
 * KubernetesErrorsTest and tests/e2e/t3.sh) and a Dev Services PostgreSQL.
 */
@QuarkusTest
@WithKubernetesTestServer
class ApiTest {

    static final String COOKIE = "polyopenstack_session";
    static final String ADMIN_PASSWORD = "bootstrap-password-123";
    static final String PASSWORD = "a-good-password";

    @KubernetesTestServer
    KubernetesServer mockServer;

    @Inject
    KubernetesClient client;

    @Inject
    AccountMaintenance maintenance;

    @Inject
    CredentialStore credentials;

    @Inject
    AuditStore audit;

    @BeforeEach
    void bootstrap() {
        client.secrets().inNamespace(PolyOpenStack.SYSTEM_NAMESPACE).resource(new SecretBuilder()
                .withNewMetadata().withName(AccountMaintenance.BOOTSTRAP_SECRET).endMetadata()
                .addToData("password", b64(ADMIN_PASSWORD)).build()).createOr(r -> r.update());
        maintenance.ensureInitialAdmin();
    }

    static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    static String login(String name, String password) {
        return given().contentType(ContentType.JSON)
                .body(Map.of("username", name, "password", password))
                .post("/api/v1/auth/login")
                .then().statusCode(200)
                .cookie(COOKIE, notNullValue())
                .extract().cookie(COOKIE);
    }

    static String admin() {
        return login("admin", ADMIN_PASSWORD);
    }

    static void createUser(String admin, String name) {
        given().cookie(COOKIE, admin).contentType(ContentType.JSON)
                .body(Map.of("name", name, "password", PASSWORD, "displayName", "Test " + name,
                        "quota", Map.of("vms", 1, "memory", "1Gi")))
                .post("/api/v1/admin/users")
                .then().statusCode(201)
                .body("name", equalTo(name)).body("role", equalTo("user")).body("passwordSet", equalTo(true));
    }

    // --- #30 initial admin

    @Test
    void initialAdminIsCreatedOnceAndItsPasswordNeverOverwritten() {
        PolyUser admin = client.resources(PolyUser.class).withName("admin").get();
        assertEquals(PolyUserSpec.Role.admin, admin.getSpec().role);
        assertEquals(PolyOpenStack.MANAGED_BY_VALUE, admin.getMetadata().getLabels().get(PolyOpenStack.LABEL_MANAGED_BY));

        client.secrets().inNamespace(PolyOpenStack.SYSTEM_NAMESPACE).withName(AccountMaintenance.BOOTSTRAP_SECRET)
                .edit(s -> new SecretBuilder(s).addToData("password", b64("another-password-456")).build());
        maintenance.ensureInitialAdmin();
        maintenance.ensureInitialAdmin();
        admin(); // still the first bootstrap password
        assertEquals(admin.getMetadata().getResourceVersion(),
                client.resources(PolyUser.class).withName("admin").get().getMetadata().getResourceVersion());
    }

    // --- #29 login, logout, sessions

    @Test
    void loginSetsAHardenedCookieAndLogoutRevokesIt() {
        String cookie = given().contentType(ContentType.JSON)
                .body(Map.of("username", "admin", "password", ADMIN_PASSWORD))
                .post("/api/v1/auth/login")
                .then().statusCode(200)
                .body("name", equalTo("admin")).body("role", equalTo("admin")).body("namespace", nullValue())
                .header("Set-Cookie", containsString("HttpOnly"))
                .header("Set-Cookie", containsString("SameSite=Strict"))
                .extract().cookie(COOKIE);

        given().cookie(COOKIE, cookie).get("/api/v1/me").then().statusCode(200).body("name", equalTo("admin"));
        given().cookie(COOKIE, cookie).post("/api/v1/auth/logout").then().statusCode(204);
        // The JWT is still valid cryptographically, but its jti is revoked.
        given().cookie(COOKIE, cookie).get("/api/v1/me").then().statusCode(401).body("code", equalTo("UNAUTHENTICATED"));
        given().get("/api/v1/me").then().statusCode(401);
        // A stale cookie does not prevent logging in again.
        given().cookie(COOKIE, cookie).contentType(ContentType.JSON)
                .body(Map.of("username", "admin", "password", ADMIN_PASSWORD))
                .post("/api/v1/auth/login").then().statusCode(200);
    }

    @Test
    void wrongPasswordsAreRefusedThenRateLimited() {
        String admin = admin();
        createUser(admin, "ratelimited");
        for (int i = 0; i < 5; i++) {
            given().contentType(ContentType.JSON).body(Map.of("username", "ratelimited", "password", "wrong-password"))
                    .post("/api/v1/auth/login")
                    .then().statusCode(401).body("code", equalTo("INVALID_CREDENTIALS"));
        }
        given().contentType(ContentType.JSON).body(Map.of("username", "ratelimited", "password", PASSWORD))
                .post("/api/v1/auth/login")
                .then().statusCode(429).body("code", equalTo("TOO_MANY_ATTEMPTS"));
        // Unknown and malformed names get the same answer as a wrong password.
        given().contentType(ContentType.JSON).body(Map.of("username", "nobody", "password", "x"))
                .post("/api/v1/auth/login").then().statusCode(401).body("code", equalTo("INVALID_CREDENTIALS"));
        given().contentType(ContentType.JSON).body(Map.of("username", "../etc", "password", "x"))
                .post("/api/v1/auth/login").then().statusCode(401).body("code", equalTo("INVALID_CREDENTIALS"));
    }

    // --- #31 impersonation

    @Test
    void kubernetesCallsImpersonateTheSessionOwnerNeverAClientValue() throws Exception {
        String admin = admin();
        createUser(admin, "alice");
        String alice = login("alice", PASSWORD);
        drainRequests();

        given().cookie(COOKIE, alice)
                .header("Impersonate-User", "system:admin")
                .header("Impersonate-Group", "system:masters")
                .queryParam("namespace", "user-bob")
                .get("/api/v1/pods")
                .then().statusCode(200);

        RecordedRequest pods = drainRequests().stream()
                .filter(r -> r.getPath().startsWith("/api/v1/namespaces/user-bob/pods"))
                .findFirst().orElseThrow();
        assertEquals("polyopenstack:alice", pods.getHeader("Impersonate-User"));
        assertEquals(List.of("polyopenstack:users"), pods.getHeaders().headers("Impersonate-Group"));

        given().cookie(COOKIE, admin).queryParam("namespace", "user-alice").get("/api/v1/pods").then().statusCode(200);
        RecordedRequest asAdmin = drainRequests().stream()
                .filter(r -> r.getPath().startsWith("/api/v1/namespaces/user-alice/pods"))
                .findFirst().orElseThrow();
        assertEquals("polyopenstack:admin", asAdmin.getHeader("Impersonate-User"));
        assertEquals(List.of("polyopenstack:admins"), asAdmin.getHeaders().headers("Impersonate-Group"));

        given().cookie(COOKIE, admin).get("/api/v1/pods").then().statusCode(400).body("code", equalTo("NAMESPACE_REQUIRED"));
        given().cookie(COOKIE, alice).queryParam("namespace", "Bad_NS").get("/api/v1/pods").then().statusCode(400);
    }

    @Test
    void adminEndpointsNeedTheAdminRoleOfThePolyUser() {
        String admin = admin();
        createUser(admin, "mallory");
        String mallory = login("mallory", PASSWORD);
        given().cookie(COOKIE, mallory).get("/api/v1/admin/users").then().statusCode(403).body("code", equalTo("FORBIDDEN"));
        given().cookie(COOKIE, mallory).get("/api/v1/admin/audit").then().statusCode(403);

        // Promoting the account ends its sessions: the role always comes from Kubernetes.
        given().cookie(COOKIE, admin).contentType(ContentType.JSON).body(Map.of("role", "admin"))
                .patch("/api/v1/admin/users/mallory").then().statusCode(200).body("role", equalTo("admin"));
        given().cookie(COOKIE, mallory).get("/api/v1/me").then().statusCode(401);
        given().cookie(COOKIE, login("mallory", PASSWORD)).get("/api/v1/admin/users").then().statusCode(200);
    }

    // --- #34 /me, quota, kubeconfig

    @Test
    void meQuotaAndKubeconfig() {
        String admin = admin();
        createUser(admin, "dora");
        String dora = login("dora", PASSWORD);
        given().cookie(COOKIE, dora).get("/api/v1/me").then().statusCode(200)
                .body("name", equalTo("dora")).body("namespace", equalTo("user-dora")).body("role", equalTo("user"));

        given().cookie(COOKIE, dora).get("/api/v1/me/quota").then().statusCode(404).body("code", equalTo("NO_QUOTA"));
        quota("user-dora", "2Gi", "1536Mi");
        given().cookie(COOKIE, dora).get("/api/v1/me/quota").then().statusCode(200)
                .body("namespace", equalTo("user-dora"))
                .body("resources.find { it.resource == 'requests.memory' }.limit", equalTo("2Gi"))
                .body("resources.find { it.resource == 'requests.memory' }.used", equalTo("1536Mi"))
                .body("resources.find { it.resource == 'requests.memory' }.label", equalTo("mémoire"));
        given().cookie(COOKIE, admin).get("/api/v1/me/quota").then().statusCode(404).body("code", equalTo("NO_QUOTA"));
        given().cookie(COOKIE, admin).queryParam("namespace", "user-dora").get("/api/v1/me/quota").then().statusCode(200);

        given().cookie(COOKIE, dora).get("/api/v1/me/kubeconfig").then().statusCode(404)
                .body("code", equalTo("KUBECONFIG_NOT_READY"));
        client.secrets().inNamespace("user-dora").resource(new SecretBuilder()
                .withNewMetadata().withName(PolyOpenStack.KUBECONFIG_SECRET).endMetadata()
                .addToData(PolyOpenStack.KUBECONFIG_KEY, b64("apiVersion: v1\nkind: Config\n")).build()).create();
        given().cookie(COOKIE, dora).get("/api/v1/me/kubeconfig").then().statusCode(200)
                .header("Content-Disposition", containsString("dora.kubeconfig"))
                .body(containsString("kind: Config"));
    }

    // --- #32 quota pre-flight

    @Test
    void preflightRefusesWhatDoesNotFit() {
        quota("user-preflight", "2Gi", "1536Mi");
        QuotaPreflight.check(client, "user-preflight", Map.of("requests.memory", new Quantity("512Mi")));
        ApiException e = org.junit.jupiter.api.Assertions.assertThrows(ApiException.class, () -> QuotaPreflight.check(
                client, "user-preflight", Map.of("requests.memory", new Quantity("521Mi"), "pods", new Quantity("1"))));
        assertEquals("QUOTA_EXCEEDED", e.code());
        assertEquals("Quota dépassé : mémoire demandé 521Mi, utilisé 1536Mi, limite 2Gi", e.getMessage());
        // No quota (admin namespace): nothing to check.
        QuotaPreflight.check(client, "user-noquota", Map.of("requests.memory", new Quantity("100Gi")));
    }

    // --- #35 account management, #36 orphans, #33 audit

    @Test
    void accountLifecycleAndNameReuse() {
        String admin = admin();
        createUser(admin, "erin");
        PolyUser erin = client.resources(PolyUser.class).withName("erin").get();
        assertEquals(1, erin.getSpec().quota.vms);
        assertEquals("1Gi", erin.getSpec().quota.memory);

        given().cookie(COOKIE, admin).contentType(ContentType.JSON)
                .body(Map.of("name", "erin", "password", PASSWORD))
                .post("/api/v1/admin/users").then().statusCode(409).body("code", equalTo("ALREADY_EXISTS"));
        given().cookie(COOKIE, admin).contentType(ContentType.JSON)
                .body(Map.of("name", "Bad-Name", "password", PASSWORD))
                .post("/api/v1/admin/users").then().statusCode(400).body("code", equalTo("INVALID"));
        given().cookie(COOKIE, admin).contentType(ContentType.JSON)
                .body(Map.of("name", "shortpw", "password", "short"))
                .post("/api/v1/admin/users").then().statusCode(400).body("details.fields.password", notNullValue());

        String erinSession = login("erin", PASSWORD);
        // Quota change: merge patch, a null field goes back to the default.
        given().cookie(COOKIE, admin).contentType(ContentType.JSON)
                .body("{\"quota\": {\"vms\": 3, \"memory\": null}, \"displayName\": \"Erin\"}")
                .patch("/api/v1/admin/users/erin").then().statusCode(200)
                .body("quota.vms", equalTo(3)).body("quota.memory", nullValue()).body("displayName", equalTo("Erin"));
        given().cookie(COOKIE, erinSession).get("/api/v1/me").then().statusCode(200);
        given().cookie(COOKIE, admin).contentType(ContentType.JSON).body(Map.of("namespace", "x"))
                .patch("/api/v1/admin/users/erin").then().statusCode(400);

        // Suspension ends the sessions and refuses logins.
        given().cookie(COOKIE, admin).contentType(ContentType.JSON).body(Map.of("suspended", true))
                .patch("/api/v1/admin/users/erin").then().statusCode(200).body("suspended", equalTo(true));
        given().cookie(COOKIE, erinSession).get("/api/v1/me").then().statusCode(401);
        given().contentType(ContentType.JSON).body(Map.of("username", "erin", "password", PASSWORD))
                .post("/api/v1/auth/login").then().statusCode(403).body("code", equalTo("ACCOUNT_SUSPENDED"));
        given().cookie(COOKIE, admin).contentType(ContentType.JSON).body(Map.of("suspended", false, "password", "new-password-1"))
                .patch("/api/v1/admin/users/erin").then().statusCode(200);
        login("erin", "new-password-1");

        given().cookie(COOKIE, admin).get("/api/v1/admin/users").then().statusCode(200)
                .body("name", hasItem("erin")).body("name", hasItem("admin"));

        // Deletion tombstones the name.
        given().cookie(COOKIE, admin).delete("/api/v1/admin/users/erin").then().statusCode(204);
        assertNull(client.resources(PolyUser.class).withName("erin").get());
        assertFalse(credentials.find("erin").orElseThrow().live());
        given().cookie(COOKIE, admin).delete("/api/v1/admin/users/erin").then().statusCode(404);
        given().cookie(COOKIE, admin).contentType(ContentType.JSON)
                .body(Map.of("name", "erin", "password", PASSWORD))
                .post("/api/v1/admin/users").then().statusCode(409).body("code", equalTo("NAME_RECENTLY_DELETED"));

        // Self lockout.
        given().cookie(COOKIE, admin).delete("/api/v1/admin/users/admin").then().statusCode(409)
                .body("code", equalTo("SELF_LOCKOUT"));
        given().cookie(COOKIE, admin).contentType(ContentType.JSON).body(Map.of("role", "user"))
                .patch("/api/v1/admin/users/admin").then().statusCode(409);

        // Every write left one audit row, failures included.
        List<String> actions = new ArrayList<>();
        audit.page(null, "admin", 200).forEach(entry -> actions.add(entry.action() + " " + entry.target() + " " + entry.result()));
        assertTrue(actions.contains("user.create /admin/users ok"), actions.toString());
        assertTrue(actions.contains("user.delete /admin/users/erin ok"), actions.toString());
        assertTrue(actions.contains("user.create /admin/users NAME_RECENTLY_DELETED"), actions.toString());
        assertTrue(actions.contains("user.delete /admin/users/admin SELF_LOCKOUT"), actions.toString());
        given().cookie(COOKIE, admin).queryParam("username", "erin").queryParam("limit", 2)
                .get("/api/v1/admin/audit").then().statusCode(200)
                .body("entries.size()", equalTo(2)).body("entries[0].action", equalTo("auth.login"))
                .body("next", notNullValue());
    }

    @Test
    void accountDeletedWithKubectlLosesItsPassword() {
        String admin = admin();
        createUser(admin, "frank");
        String frank = login("frank", PASSWORD);
        client.resources(PolyUser.class).withName("frank").delete();

        given().cookie(COOKIE, frank).get("/api/v1/me").then().statusCode(401);
        assertTrue(maintenance.purgeOrphanCredentials() >= 1);
        assertFalse(credentials.find("frank").orElseThrow().live());
        given().contentType(ContentType.JSON).body(Map.of("username", "frank", "password", PASSWORD))
                .post("/api/v1/auth/login").then().statusCode(401);

        // Also caught at login when the job has not run yet.
        createUser(admin, "grace");
        client.resources(PolyUser.class).withName("grace").delete();
        given().contentType(ContentType.JSON).body(Map.of("username", "grace", "password", PASSWORD))
                .post("/api/v1/auth/login").then().statusCode(401);
        assertFalse(credentials.find("grace").orElseThrow().live());
        maintenance.runOnce();
    }

    // --- #37 OpenAPI

    @Test
    void openApiListsTheEndpoints() {
        String doc = given().get("/api/openapi").then().statusCode(200).extract().asString();
        for (String path : List.of("/api/v1/auth/login", "/api/v1/auth/logout", "/api/v1/me", "/api/v1/me/quota",
                "/api/v1/me/kubeconfig", "/api/v1/pods", "/api/v1/admin/users", "/api/v1/admin/users/{name}",
                "/api/v1/admin/audit")) {
            assertTrue(doc.contains(path + ":"), path);
        }
        assertTrue(doc.contains(COOKIE));
    }

    void quota(String namespace, String hardMemory, String usedMemory) {
        ResourceQuota rq = new ResourceQuotaBuilder()
                .withMetadata(new ObjectMetaBuilder().withName(PolyOpenStack.QUOTA_NAME).withNamespace(namespace).build())
                .withNewSpec().addToHard("requests.memory", new Quantity(hardMemory)).addToHard("pods", new Quantity("10"))
                .endSpec()
                .withNewStatus().addToHard("requests.memory", new Quantity(hardMemory)).addToHard("pods", new Quantity("10"))
                .addToUsed("requests.memory", new Quantity(usedMemory)).addToUsed("pods", new Quantity("3")).endStatus()
                .build();
        ResourceQuota created = client.resourceQuotas().inNamespace(namespace).resource(rq).createOr(r -> r.update());
        if (created.getStatus() == null || created.getStatus().getUsed() == null) {
            client.resourceQuotas().inNamespace(namespace).resource(rq).updateStatus();
        }
        assertNotNull(client.resourceQuotas().inNamespace(namespace).withName(PolyOpenStack.QUOTA_NAME).get().getStatus());
    }

    List<RecordedRequest> drainRequests() throws InterruptedException {
        List<RecordedRequest> requests = new ArrayList<>();
        RecordedRequest r;
        while ((r = mockServer.getKubernetesMockServer().takeRequest(100, TimeUnit.MILLISECONDS)) != null) {
            requests.add(r);
        }
        return requests;
    }
}
