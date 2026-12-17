package fr.polytech.polyopenstack.api;

import static fr.polytech.polyopenstack.api.ApiTest.COOKIE;
import static fr.polytech.polyopenstack.api.ApiTest.PASSWORD;
import static fr.polytech.polyopenstack.api.WorkloadsTest.delete;
import static fr.polytech.polyopenstack.api.WorkloadsTest.get;
import static fr.polytech.polyopenstack.api.WorkloadsTest.post;
import static fr.polytech.polyopenstack.api.WorkloadsTest.target;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.polytech.polyopenstack.api.accounts.AccountMaintenance;
import fr.polytech.polyopenstack.api.vms.VmDtos;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import io.cilium.v2.CiliumNetworkPolicy;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.mockwebserver.http.RecordedRequest;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.KubernetesServer;
import io.quarkus.test.kubernetes.client.KubernetesTestServer;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Security groups and exposures (M6: issues #48 and #49) against the fabric8 mock API server. */
@QuarkusTest
@WithKubernetesTestServer
class NetworkTest {

    static final String IMAGE = WorkloadsTest.IMAGE;
    static final String SSH_LABEL = PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX + "ssh";

    @KubernetesTestServer
    KubernetesServer mockServer;

    @Inject
    KubernetesClient client;

    @Inject
    AccountMaintenance maintenance;

    @BeforeEach
    void bootstrap() {
        client.secrets().inNamespace(PolyOpenStack.SYSTEM_NAMESPACE).resource(new SecretBuilder()
                .withNewMetadata().withName(AccountMaintenance.BOOTSTRAP_SECRET).endMetadata()
                .addToData("password", ApiTest.b64(ApiTest.ADMIN_PASSWORD)).build()).createOr(r -> r.update());
        maintenance.ensureInitialAdmin();
    }

    // --- #48 security groups

    @Test
    void managesSecurityGroupsAsTheUser() throws Exception {
        String ann = user("net-ann");
        String ns = "user-net-ann";
        drain();
        post(ann, "/security-groups", Map.of("name", "web", "rules", List.of(Map.of("port", 80),
                Map.of("port", 53, "protocol", "UDP", "source", "namespace"), Map.of("port", 80)))).statusCode(201)
                .body("rules.port", contains(80, 53)).body("rules.protocol", contains("TCP", "UDP"))
                .body("rules.source", contains("world", "namespace")).body("attachedTo", empty())
                .body("custom", equalTo(false)).body("exposure", nullValue());
        assertTrue(drain("POST", "/ciliumnetworkpolicies").stream()
                .allMatch(r -> "polyopenstack:net-ann".equals(r.getHeader("Impersonate-User"))));

        GenericKubernetesResource policy = policy(ns, "sg-web");
        assertEquals("net-ann", policy.getMetadata().getLabels().get(PolyOpenStack.LABEL_OWNER));
        assertEquals(Map.of(
                "endpointSelector", Map.of("matchLabels", Map.of(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX + "web", "true")),
                "ingress", List.of(
                        Map.of("fromEntities", List.of("world"), "toPorts",
                                List.of(Map.of("ports", List.of(Map.of("port", "80", "protocol", "TCP"))))),
                        Map.of("fromEndpoints", List.of(Map.of()), "toPorts",
                                List.of(Map.of("ports", List.of(Map.of("port", "53", "protocol", "UDP"))))))),
                policy.get("spec"));

        post(ann, "/security-groups", Map.of("name", "web", "rules", List.of(Map.of("port", 81)))).statusCode(409);
        put(ann, "/security-groups/web", Map.of("rules", List.of(Map.of("port", 443)))).statusCode(200)
                .body("rules.port", contains(443));
        get(ann, "/security-groups").statusCode(200).body("name", contains("web")).body("[0].rules.port", contains(443));
        delete(ann, "/security-groups/web").statusCode(204);
        get(ann, "/security-groups/web").statusCode(404);
    }

    @Test
    void refusesInvalidGroupsAndRules() {
        String ben = user("net-ben");
        post(ben, "/security-groups", Map.of("name", "Bad_", "rules", List.of(Map.of("port", 0)))).statusCode(400)
                .body("details.fields.name", notNullValue()).body("details.fields.rules", notNullValue());
        post(ben, "/security-groups", Map.of("name", "ok", "rules", List.of())).statusCode(400);
        post(ben, "/security-groups", Map.of("name", "ok", "rules", List.of(Map.of("port", 1, "protocol", "ICMP")))).statusCode(400);
        put(ben, "/security-groups/ghost", Map.of("rules", List.of(Map.of("port", 1)))).statusCode(404);
        // Its label alone would open nothing now, and something if the group were created later.
        post(ben, "/workloads", Map.of("name", "web", "kind", "Pod", "image", IMAGE, "securityGroups", List.of("ghost")))
                .statusCode(400).body("details.fields.securityGroups", containsString("ghost"));
        assertNull(client.pods().inNamespace("user-net-ben").withName("web").get());
    }

    @Test
    void leavesProtectedAndKubectlPoliciesAlone() {
        String cat = user("net-cat");
        String ns = "user-net-cat";
        Map<String, Object> all = Map.of("endpointSelector", Map.of(), "ingress", List.of(Map.of("fromEntities", List.of("all"))));
        createPolicy(ns, PolyOpenStack.BASELINE_POLICY, Map.of(PolyOpenStack.LABEL_PROTECTED, "true"), all);
        createPolicy(ns, "sg-guarded", Map.of(PolyOpenStack.LABEL_PROTECTED, "true"), all);
        createPolicy(ns, "sg-mine", Map.of(), all);
        get(cat, "/security-groups").statusCode(200).body("name", contains("guarded", "mine"))
                .body("[1].custom", equalTo(true)).body("[1].rules", empty());
        for (String name : List.of(PolyOpenStack.BASELINE_POLICY, "../" + PolyOpenStack.BASELINE_POLICY)) {
            given().cookie(COOKIE, cat).delete("/api/v1/security-groups/{n}", name).then().statusCode(404);
        }
        delete(cat, "/security-groups/guarded").statusCode(403).body("code", equalTo("FORBIDDEN"));
        put(cat, "/security-groups/guarded", Map.of("rules", List.of(Map.of("port", 1)))).statusCode(403);
        put(cat, "/security-groups/mine", Map.of("rules", List.of(Map.of("port", 1)))).statusCode(409)
                .body("code", equalTo("INVALID_STATE"));
        post(cat, "/workloads", Map.of("name", "one", "kind", "Pod", "image", IMAGE)).statusCode(201);
        post(cat, "/security-groups/mine/attach", target("workload", "one")).statusCode(409)
                .body("code", equalTo("INVALID_STATE"));
        delete(cat, "/security-groups/mine").statusCode(204);
        assertNotNull(policy(ns, PolyOpenStack.BASELINE_POLICY));
    }

    @Test
    void attachesToARunningVmWithoutRestart() {
        String dan = user("net-dan");
        String ns = "user-net-dan";
        group(dan, "ssh", 22).statusCode(201);
        vm(ns, "box");
        post(dan, "/security-groups/ssh/attach", target("vm", "box")).statusCode(200).body("effect", equalTo("NEXT_START"));
        post(dan, "/security-groups/ssh/detach", target("vm", "box")).statusCode(200);
        assertNull(vmLabels(ns).get(SSH_LABEL));
        assertEquals("box", vmLabels(ns).get(PolyOpenStack.LABEL_WORKLOAD));

        client.resource(client.getKubernetesSerialization().convertValue(Map.of("apiVersion", "kubevirt.io/v1",
                "kind", "VirtualMachineInstance", "metadata", Map.of("name", "box", "namespace", ns), "spec", Map.of()),
                VirtualMachineInstance.class)).create();
        String uid = vmi(ns).getMetadata().getUid();
        client.pods().inNamespace(ns).resource(new PodBuilder().withNewMetadata().withName("virt-launcher-box-x")
                .addToLabels("kubevirt.io/created-by", uid).addNewOwnerReference().withApiVersion("kubevirt.io/v1")
                .withKind("VirtualMachineInstance").withName("box").withUid(uid).endOwnerReference().endMetadata()
                .withNewSpec().addNewContainer().withName("compute").endContainer().endSpec().build()).create();

        post(dan, "/security-groups/ssh/attach", target("vm", "box")).statusCode(200).body("effect", equalTo("LIVE"))
                .body("message", containsString("immédiat"));
        assertEquals("true", vmLabels(ns).get(SSH_LABEL));
        assertEquals("true", vmi(ns).getMetadata().getLabels().get(SSH_LABEL));
        assertEquals("true", launcherLabels(ns).get(SSH_LABEL));
        post(dan, "/security-groups/ssh/attach", target("vm", "box")).statusCode(409).body("code", equalTo("ALREADY_ATTACHED"));
        get(dan, "/vms/box").body("securityGroups", contains("ssh"));
        get(dan, "/security-groups/ssh").body("attachedTo.name", contains("box")).body("attachedTo.kind", contains("vm"));
        delete(dan, "/security-groups/ssh").statusCode(409).body("code", equalTo("SECURITY_GROUP_IN_USE"))
                .body("message", containsString("box"));

        post(dan, "/security-groups/ssh/detach", target("vm", "box")).statusCode(200).body("effect", equalTo("LIVE"));
        assertNull(launcherLabels(ns).get(SSH_LABEL)); // the mock server keeps a null
        assertEquals(uid, launcherLabels(ns).get("kubevirt.io/created-by"));
        post(dan, "/security-groups/ssh/detach", target("vm", "box")).statusCode(409).body("code", equalTo("NOT_ATTACHED"));
        post(dan, "/security-groups/ssh/attach", target("vm", "ghost")).statusCode(404);
        post(dan, "/security-groups/ssh/attach", target("node", "box")).statusCode(400);
    }

    @Test
    void attachesToContainers() {
        String eli = user("net-eli");
        String ns = "user-net-eli";
        group(eli, "ssh", 22).statusCode(201);
        post(eli, "/workloads", Map.of("name", "one", "kind", "Pod", "image", IMAGE)).statusCode(201);
        String uid = client.pods().inNamespace(ns).withName("one").get().getMetadata().getUid();
        post(eli, "/security-groups/ssh/attach", target("workload", "one")).statusCode(200).body("effect", equalTo("LIVE"));
        var pod = client.pods().inNamespace(ns).withName("one").get();
        assertEquals("true", pod.getMetadata().getLabels().get(SSH_LABEL));
        assertEquals(uid, pod.getMetadata().getUid());

        post(eli, "/workloads", Map.of("name", "web", "kind", "Deployment", "image", IMAGE)).statusCode(201);
        client.resourceQuotas().inNamespace(ns).resource(new ResourceQuotaBuilder()
                .withNewMetadata().withName(PolyOpenStack.QUOTA_NAME).withNamespace(ns).endMetadata()
                .withNewStatus().withHard(Map.of("pods", new Quantity("2"))).withUsed(Map.of("pods", new Quantity("2")))
                .endStatus().build()).create();
        post(eli, "/security-groups/ssh/attach", target("workload", "web")).statusCode(409).body("code", equalTo("QUOTA_EXCEEDED"));
        client.resourceQuotas().inNamespace(ns).withName(PolyOpenStack.QUOTA_NAME).delete();
        post(eli, "/security-groups/ssh/attach", target("workload", "web")).statusCode(200).body("effect", equalTo("ROLLOUT"));
        var deployment = client.apps().deployments().inNamespace(ns).withName("web").get();
        assertEquals("true", deployment.getSpec().getTemplate().getMetadata().getLabels().get(SSH_LABEL));
        assertEquals(Map.of(PolyOpenStack.LABEL_WORKLOAD, "web"), deployment.getSpec().getSelector().getMatchLabels());
        get(eli, "/security-groups/ssh").body("attachedTo.name", contains("web", "one"));
    }

    // --- #49 exposures

    @Test
    void exposesAVmAndOpensItsPort() {
        String fay = user("net-fay");
        String ns = "user-net-fay";
        vm(ns, "box");
        post(fay, "/exposures", Map.of("target", Map.of("kind", "vm", "name", "box"), "port", 22, "openPort", true))
                .statusCode(201).body("name", equalTo("box-22")).body("target.kind", equalTo("vm"))
                .body("securityGroup", equalTo("box-22")).body("ports[0].open", equalTo(true)).body("ports[0].port", equalTo(22));

        Service service = client.services().inNamespace(ns).withName("box-22").get();
        assertEquals("NodePort", service.getSpec().getType());
        assertEquals(Map.of(PolyOpenStack.LABEL_WORKLOAD, "box"), service.getSpec().getSelector());
        assertEquals("VirtualMachine", service.getMetadata().getOwnerReferences().get(0).getKind());
        GenericKubernetesResource policy = policy(ns, "sg-box-22");
        assertEquals(Map.of("matchLabels", Map.of(PolyOpenStack.LABEL_WORKLOAD, "box")), policy.get("spec", "endpointSelector"));
        assertEquals(service.getMetadata().getUid(), policy.getMetadata().getOwnerReferences().get(0).getUid());

        // The mock server allocates no node port.
        client.services().inNamespace(ns).withName("box-22").edit(s -> new ServiceBuilder(s).editSpec()
                .editFirstPort().withNodePort(31022).endPort().endSpec().build());
        get(fay, "/exposures").body("[0].ports[0].address", equalTo("162.38.112.223:31022"));
        get(fay, "/vms/box").body("externalAddresses", contains("162.38.112.223:31022"));
        get(fay, "/security-groups/box-22").body("exposure", equalTo("box-22")).body("attachedTo.name", contains("box"));

        delete(fay, "/security-groups/box-22").statusCode(409).body("message", containsString("exposition"));
        post(fay, "/security-groups/box-22/attach", target("vm", "box")).statusCode(409);
        delete(fay, "/exposures/box-22").statusCode(204);
        assertNull(policy(ns, "sg-box-22"));
        get(fay, "/exposures").body("$", empty());
        delete(fay, "/exposures/box-22").statusCode(404);
    }

    @Test
    void saysWhetherTheExposedPortIsOpen() {
        String gil = user("net-gil");
        String ns = "user-net-gil";
        group(gil, "ssh", 22).statusCode(201);
        post(gil, "/workloads", Map.of("name", "web", "kind", "Pod", "image", IMAGE, "securityGroups", List.of("ssh"))).statusCode(201);
        Map<String, String> web = Map.of("kind", "workload", "name", "web");
        post(gil, "/exposures", Map.of("target", web, "port", 80)).statusCode(201).body("ports[0].open", equalTo(false))
                .body("securityGroup", nullValue());
        post(gil, "/exposures", Map.of("target", web, "port", 22)).statusCode(201).body("ports[0].open", equalTo(true));
        post(gil, "/exposures", Map.of("target", web, "port", 22, "protocol", "UDP")).statusCode(201)
                .body("name", equalTo("web-22-udp")).body("ports[0].open", equalTo(false));
        post(gil, "/exposures", Map.of("target", web, "port", 80)).statusCode(409);
        post(gil, "/exposures", Map.of("target", web, "port", 22, "name", "ssh", "openPort", true)).statusCode(409);
        assertNull(client.services().inNamespace(ns).withName("ssh").get());

        post(gil, "/exposures", Map.of("target", web, "port", 0)).statusCode(400).body("details.fields.port", notNullValue());
        post(gil, "/exposures", Map.of("target", Map.of("kind", "vm", "name", "web"), "port", 22)).statusCode(400);
        client.services().inNamespace(ns).resource(new ServiceBuilder().withNewMetadata().withName("internal").endMetadata()
                .withNewSpec().withType("ClusterIP").addNewPort().withPort(80).endPort().endSpec().build()).create();
        delete(gil, "/exposures/internal").statusCode(404);

        // A later pod of the same name must not be exposed.
        delete(gil, "/workloads/web").statusCode(204);
        get(gil, "/exposures").body("$", empty());
        assertNotNull(client.services().inNamespace(ns).withName("internal").get());
    }

    @Test
    void undoesTheExposureWhenThePortCannotBeOpened() {
        String hua = user("net-hua");
        String ns = "user-net-hua";
        post(hua, "/workloads", Map.of("name", "web", "kind", "Deployment", "image", IMAGE)).statusCode(201);
        mockServer.expect().post().withPath("/apis/cilium.io/v2/namespaces/" + ns + "/ciliumnetworkpolicies")
                .andReturn(403, "{}").once();
        post(hua, "/exposures", Map.of("target", Map.of("kind", "workload", "name", "web"), "port", 80, "openPort", true))
                .statusCode(403);
        assertNull(client.services().inNamespace(ns).withName("web-80").get());
    }

    @Test
    void refusesATargetTheServiceCannotSelect() {
        String ivy = user("net-ivy");
        client.pods().inNamespace("user-net-ivy").resource(new PodBuilder().withNewMetadata().withName("raw").endMetadata()
                .withNewSpec().addNewContainer().withName("c").endContainer().endSpec().build()).create();
        post(ivy, "/exposures", Map.of("target", Map.of("kind", "workload", "name", "raw"), "port", 80)).statusCode(409)
                .body("code", equalTo("INVALID_STATE")).body("message", containsString(PolyOpenStack.LABEL_WORKLOAD));
    }

    @Test
    void openApiListsTheEndpoints() {
        String doc = given().get("/api/openapi").then().statusCode(200).extract().asString();
        for (String path : List.of("/security-groups", "/security-groups/{name}", "/security-groups/{name}/attach",
                "/security-groups/{name}/detach", "/exposures", "/exposures/{name}")) {
            assertTrue(doc.contains("/api/v1" + path + ":"), path);
        }
    }

    // --- fixtures

    static ValidatableResponse group(String session, String name, int port) {
        return post(session, "/security-groups", Map.of("name", name, "rules", List.of(Map.of("port", port))));
    }

    static ValidatableResponse put(String session, String path, Object body) {
        return given().cookie(COOKIE, session).contentType(ContentType.JSON).body(body).put("/api/v1" + path).then();
    }

    String user(String name) {
        String admin = ApiTest.admin();
        if (client.resources(PolyUser.class).withName(name).get() == null) {
            ApiTest.createUser(admin, name);
        }
        return ApiTest.login(name, PASSWORD);
    }

    NonNamespaceOperation<GenericKubernetesResource, ?, Resource<GenericKubernetesResource>> policies(String ns) {
        return client.genericKubernetesResources(ResourceDefinitionContext.fromResourceType(CiliumNetworkPolicy.class))
                .inNamespace(ns);
    }

    GenericKubernetesResource policy(String ns, String name) {
        return policies(ns).withName(name).get();
    }

    void createPolicy(String ns, String name, Map<String, String> labels, Map<String, Object> spec) {
        policies(ns).resource(client.getKubernetesSerialization().convertValue(Map.of("apiVersion", "cilium.io/v2",
                "kind", "CiliumNetworkPolicy", "metadata", Map.of("name", name, "namespace", ns, "labels", labels),
                "spec", spec), GenericKubernetesResource.class)).create();
    }

    void vm(String ns, String name) {
        client.resource(client.getKubernetesSerialization().convertValue(Map.of(
                "apiVersion", "kubevirt.io/v1", "kind", "VirtualMachine",
                "metadata", Map.of("name", name, "namespace", ns),
                "spec", Map.of("runStrategy", "Always", "template", Map.of(
                        "metadata", Map.of("labels", Map.of(PolyOpenStack.LABEL_WORKLOAD, name)),
                        "spec", Map.of("domain", Map.of())))), VirtualMachine.class)).create();
    }

    Map<String, String> vmLabels(String ns) {
        return VmDtos.templateLabels(client.resources(VirtualMachine.class).inNamespace(ns).withName("box").get());
    }

    VirtualMachineInstance vmi(String ns) {
        return client.resources(VirtualMachineInstance.class).inNamespace(ns).withName("box").get();
    }

    Map<String, String> launcherLabels(String ns) {
        return client.pods().inNamespace(ns).withName("virt-launcher-box-x").get().getMetadata().getLabels();
    }

    void drain() throws InterruptedException {
        drain("", "");
    }

    /** Requests recorded since the last call with this method and path; at least one if a method is given. */
    List<RecordedRequest> drain(String method, String path) throws InterruptedException {
        List<RecordedRequest> requests = new java.util.ArrayList<>();
        RecordedRequest r;
        while ((r = mockServer.getKubernetesMockServer().takeRequest(100, TimeUnit.MILLISECONDS)) != null) {
            if (r.getMethod().equals(method) && r.getPath().contains(path)) {
                requests.add(r);
            }
        }
        assertTrue(method.isEmpty() || !requests.isEmpty(), method + " " + path + " not called");
        return requests;
    }
}
