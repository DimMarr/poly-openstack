package fr.polytech.polyopenstack.api;

import static fr.polytech.polyopenstack.api.ApiTest.COOKIE;
import static fr.polytech.polyopenstack.api.ApiTest.PASSWORD;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.polytech.polyopenstack.api.accounts.AccountMaintenance;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.mockwebserver.http.RecordedRequest;
import io.kubevirt.cdi.v1beta1.DataVolume;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.KubernetesServer;
import io.quarkus.test.kubernetes.client.KubernetesTestServer;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Workloads and volumes (M5: issues #43 to #46) against the fabric8 mock API server. */
@QuarkusTest
@WithKubernetesTestServer
class WorkloadsTest {

    static final String IMAGE = "docker.io/library/nginx:1.29-alpine";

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

    // --- #43 create

    @Test
    void createsADeploymentAsTheUser() throws Exception {
        String alice = user("wl-alice");
        String ns = "user-wl-alice";
        claim(ns, "site", true);
        NetworkTest.group(alice, "http", 80).statusCode(201);
        drain();
        post(alice, "/workloads", Map.of("name", "web", "kind", "Deployment", "image", IMAGE, "replicas", 2,
                "env", Map.of("MODE", "prod"), "ports", List.of(Map.of("port", 80)), "cpu", "1", "memory", "64Mi",
                "volumes", List.of(Map.of("name", "site", "mountPath", "/usr/share/nginx/html")),
                "securityGroups", List.of("http"))).statusCode(201)
                .body("kind", equalTo("Deployment")).body("replicas", equalTo(2)).body("status", equalTo("Starting"))
                .body("env.MODE", equalTo("prod")).body("ports[0].port", equalTo(80)).body("ports[0].protocol", equalTo("TCP"))
                .body("volumes[0].name", equalTo("site")).body("securityGroups", contains("http"));
        RecordedRequest create = drain().stream()
                .filter(r -> "POST".equals(r.getMethod()) && r.getPath().contains("/deployments")).findFirst().orElseThrow();
        assertEquals("polyopenstack:wl-alice", create.getHeader("Impersonate-User"));

        Deployment d = client.apps().deployments().inNamespace(ns).withName("web").get();
        var pod = d.getSpec().getTemplate();
        assertEquals(Map.of(PolyOpenStack.LABEL_WORKLOAD, "web"), d.getSpec().getSelector().getMatchLabels());
        assertEquals("web", pod.getMetadata().getLabels().get(PolyOpenStack.LABEL_WORKLOAD));
        assertEquals("true", pod.getMetadata().getLabels().get(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX + "http"));
        assertEquals("wl-alice", d.getMetadata().getLabels().get(PolyOpenStack.LABEL_OWNER));
        assertEquals(false, pod.getSpec().getAutomountServiceAccountToken());
        assertEquals("Recreate", d.getSpec().getStrategy().getType());
        var resources = pod.getSpec().getContainers().get(0).getResources();
        // Above the LimitRange's default CPU limit: the limit must follow, or Kubernetes refuses the pod.
        assertEquals(new Quantity("1"), resources.getLimits().get("cpu"));
        assertEquals(new Quantity("64Mi"), resources.getLimits().get("memory"));
        // The VM disk image of a prepared volume is hidden from the container.
        assertEquals("data", pod.getSpec().getContainers().get(0).getVolumeMounts().get(0).getSubPath());

        post(alice, "/workloads", Map.of("name", "web", "kind", "Pod", "image", IMAGE)).statusCode(409)
                .body("code", equalTo("ALREADY_EXISTS"));
        post(alice, "/workloads", Map.of("name", "other", "kind", "Pod", "image", IMAGE,
                "volumes", List.of(Map.of("name", "site")))).statusCode(409).body("code", equalTo("VOLUME_IN_USE"))
                .body("message", containsString("web"));
        vm(ns, "box", List.of());
        post(alice, "/workloads", Map.of("name", "box", "kind", "Pod", "image", IMAGE)).statusCode(409)
                .body("code", equalTo("ALREADY_EXISTS"));
        given().cookie(COOKIE, ApiTest.admin()).queryParam("namespace", ns).get("/api/v1/workloads").then().statusCode(200)
                .body("name", contains("web"));
    }

    @Test
    void createsASinglePod() {
        String bob = user("wl-bob");
        post(bob, "/workloads", Map.of("name", "one", "kind", "Pod", "image", IMAGE)).statusCode(201)
                .body("kind", equalTo("Pod")).body("replicas", equalTo(1)).body("cpu", equalTo("100m"))
                .body("memory", equalTo("128Mi")).body("pods.name", contains("one"));
        Pod pod = client.pods().inNamespace("user-wl-bob").withName("one").get();
        assertEquals(false, pod.getSpec().getAutomountServiceAccountToken());
        assertEquals("one", pod.getMetadata().getLabels().get(PolyOpenStack.LABEL_WORKLOAD));
        post(bob, "/workloads/one/scale", Map.of("replicas", 2)).statusCode(409).body("code", equalTo("INVALID_STATE"));
        delete(bob, "/workloads/one").statusCode(204);
        delete(bob, "/workloads/one").statusCode(404);
    }

    @Test
    void refusesInvalidWorkloads() {
        String carl = user("wl-carl");
        post(carl, "/workloads", Map.of("name", "Bad", "kind", "Pod", "image", "a b", "replicas", 2,
                "env", Map.of("1 A", "x"), "ports", List.of(Map.of("port", 70000)), "cpu", "0", "memory", "1",
                "volumes", List.of(Map.of("name", "v", "mountPath", "/a/../b")))).statusCode(400)
                .body("details.fields.name", notNullValue()).body("details.fields.image", notNullValue())
                .body("details.fields.replicas", notNullValue()).body("details.fields.env", notNullValue())
                .body("details.fields.ports", notNullValue()).body("details.fields.cpu", notNullValue())
                .body("details.fields.memory", notNullValue()).body("details.fields.volumes", notNullValue());
        post(carl, "/workloads", Map.of("name", "web", "kind", "Pod", "image", IMAGE,
                "volumes", List.of(Map.of("name", "ghost")))).statusCode(400)
                .body("details.fields.volumes", containsString("ghost"));
        patch(carl, "/workloads/web", Map.of()).statusCode(400);
        post(carl, "/workloads/web/scale", Map.of("replicas", -1)).statusCode(400);
        get(carl, "/workloads/web").statusCode(404);
    }

    // --- #44 update, scale, problem

    @Test
    void updatesAndScalesWithinTheQuota() {
        String dora = user("wl-dora");
        String ns = "user-wl-dora";
        post(dora, "/workloads", Map.of("name", "web", "kind", "Deployment", "image", IMAGE, "memory", "256Mi",
                "env", Map.of("A", "1"))).statusCode(201);
        quota(ns, Map.of("limits.memory", "1Gi", "pods", "4"), Map.of("limits.memory", "256Mi", "pods", "1"));

        post(dora, "/workloads/web/scale", Map.of("replicas", 5)).statusCode(409)
                .body("code", equalTo("QUOTA_EXCEEDED")).body("details.source", equalTo("preflight"))
                .body("message", equalTo("Quota dépassé : pods demandé 4, utilisé 1, limite 4 ; "
                        + "mémoire (limite) demandé 1024Mi, utilisé 256Mi, limite 1Gi"));
        assertEquals(1, deployment(ns, "web").getSpec().getReplicas());
        post(dora, "/workloads/web/scale", Map.of("replicas", 3)).statusCode(200).body("replicas", equalTo(3));
        assertEquals(3, deployment(ns, "web").getSpec().getReplicas());
        quota(ns, Map.of("limits.memory", "1Gi", "pods", "4"), Map.of("limits.memory", "768Mi", "pods", "3"));

        // Rolling update: one extra pod of 256Mi just fits; at 300Mi the peak is 3 × 44 + 256 = 388Mi.
        patch(dora, "/workloads/web", Map.of("image", "docker.io/library/nginx:1.30-alpine")).statusCode(200)
                .body("image", equalTo("docker.io/library/nginx:1.30-alpine")).body("env.A", equalTo("1"));
        patch(dora, "/workloads/web", Map.of("memory", "300Mi")).statusCode(409)
                .body("message", equalTo("Quota dépassé : mémoire (limite) demandé 388Mi, utilisé 768Mi, limite 1Gi"));
        patch(dora, "/workloads/web", Map.of("env", Map.of("B", "2"), "memory", "128Mi")).statusCode(200)
                .body("env.B", equalTo("2")).body("env.A", nullValue()).body("memory", equalTo("128Mi"))
                .body("cpu", equalTo("100m"));
        assertEquals("RollingUpdate", deployment(ns, "web").getSpec().getStrategy().getType());
        post(dora, "/workloads/web/scale", Map.of("replicas", 0)).statusCode(200).body("status", equalTo("Stopped"));
        delete(dora, "/workloads/web").statusCode(204);
        assertNull(deployment(ns, "web"));
    }

    @Test
    void showsPodsAddressesAndProblems() {
        String eve = user("wl-eve");
        String ns = "user-wl-eve";
        for (String name : List.of("web", "full")) {
            post(eve, "/workloads", Map.of("name", name, "kind", "Deployment", "image", IMAGE)).statusCode(201);
        }
        replicaSetPod(ns, "web", "abc12", new PodBuilder().withNewMetadata().endMetadata()
                .withNewSpec().withNodeName("dungbomb-1").addNewContainer().withName("web").endContainer().endSpec()
                .withNewStatus().withPhase("Running").withPodIP("10.0.1.9").addNewContainerStatus().withName("web")
                .withReady(false).withRestartCount(4)
                .withNewState().withNewWaiting().withReason("CrashLoopBackOff").endWaiting().endState()
                .withNewLastState().withNewTerminated().withExitCode(2).endTerminated().endLastState()
                .endContainerStatus().endStatus().build());
        client.apps().deployments().inNamespace(ns).withName("full").editStatus(d -> {
            d.setStatus(new io.fabric8.kubernetes.api.model.apps.DeploymentStatusBuilder().addNewCondition()
                    .withType("ReplicaFailure").withStatus("True").withReason("FailedCreate")
                    .withMessage("pods \"full-x\" is forbidden: exceeded quota: polyopenstack-quota, requested: pods=1, "
                            + "used: pods=10, limited: pods=10").endCondition().build());
            return d;
        });
        client.services().inNamespace(ns).resource(new io.fabric8.kubernetes.api.model.ServiceBuilder()
                .withNewMetadata().withName("web").endMetadata()
                .withNewSpec().withType("NodePort").addToSelector(PolyOpenStack.LABEL_WORKLOAD, "web")
                .addNewPort().withPort(80).withNodePort(31080).endPort().endSpec().build()).create();

        get(eve, "/workloads").statusCode(200).body("name", contains("full", "web"))
                .body("[0].problem.code", equalTo("QUOTA_EXCEEDED"))
                .body("[0].problem.message", equalTo("Quota dépassé : pods demandé 1, utilisé 10, limite 10"))
                .body("[0].pods", empty())
                .body("[1].pods[0].ip", equalTo("10.0.1.9")).body("[1].pods[0].node", equalTo("dungbomb-1"))
                .body("[1].externalAddresses", contains("162.38.112.223:31080"))
                .body("[1].problem.message", equalTo("Le conteneur s'arrête en boucle (code de sortie 2)."));
        get(eve, "/pods").statusCode(200).body("[0].problem.code", equalTo("CrashLoopBackOff"));
    }

    // --- #45 volumes

    @Test
    void createsListsAndDeletesVolumes() {
        String fred = user("wl-fred");
        String ns = "user-wl-fred";
        quota(ns, Map.of("requests.storage", "2Gi", "limits.memory", "2Gi"), Map.of("requests.storage", "0", "limits.memory", "0"));
        post(fred, "/volumes", Map.of("name", "big", "size", "3Gi")).statusCode(409)
                .body("message", equalTo("Quota dépassé : stockage demandé 3Gi, utilisé 0, limite 2Gi"));
        post(fred, "/volumes", Map.of("name", "X", "size", "5")).statusCode(400)
                .body("details.fields.name", notNullValue()).body("details.fields.size", notNullValue());
        post(fred, "/volumes", Map.of("name", "data", "size", "1Gi")).statusCode(201)
                .body("status", equalTo("Preparing")).body("size", equalTo("1Gi")).body("phase", nullValue());
        DataVolume dv = client.resources(DataVolume.class).inNamespace(ns).withName("data").get();
        assertNotNull(dv.getSpec().getSource().getBlank());
        assertEquals("local-path", dv.getSpec().getPvc().getStorageClassName());
        assertEquals("true", dv.getMetadata().getAnnotations().get("cdi.kubevirt.io/storage.bind.immediate.requested"));
        post(fred, "/volumes/data/attach", target("workload", "x")).statusCode(409).body("code", equalTo("VOLUME_NOT_READY"));

        client.resource(dv).delete();
        claim(ns, "data", true);
        claim(ns, "plain", false);
        pod(ns, "app", "plain");
        get(fred, "/volumes").statusCode(200).body("name", contains("data", "plain"))
                .body("[0].status", equalTo("Available")).body("[0].usedBy", empty()).body("[0].phase", equalTo("Bound"))
                .body("[1].status", equalTo("InUse")).body("[1].usedBy[0].kind", equalTo("workload"))
                .body("[1].usedBy[0].name", equalTo("app"));
        delete(fred, "/volumes/plain").statusCode(409).body("code", equalTo("VOLUME_IN_USE"));
        delete(fred, "/volumes/data").statusCode(204);
        // The DataVolume of a prepared PVC goes first: it would create the PVC again.
        assertNull(client.resources(DataVolume.class).inNamespace(ns).withName("data").get());
        delete(fred, "/volumes/ghost").statusCode(404);
    }

    // --- #46 attach and detach

    @Test
    void hotplugsAPreparedVolumeAsTheUser() throws Exception {
        String gus = user("wl-gus");
        String ns = "user-wl-gus";
        claim(ns, "data", true);
        claim(ns, "plain", false);
        vm(ns, "box", List.of());
        vmi(ns, "box", List.of());
        String base = "/apis/subresources.kubevirt.io/v1/namespaces/" + ns + "/virtualmachines/box/";
        mockServer.expect().put().withPath(base + "addvolume").andReturn(202, "").once();
        mockServer.expect().put().withPath(base + "removevolume").andReturn(202, "").once();

        quota(ns, Map.of("pods", "1"), Map.of("pods", "1"));
        post(gus, "/volumes/data/attach", target("vm", "box")).statusCode(409).body("code", equalTo("QUOTA_EXCEEDED"));
        quota(ns, Map.of("pods", "5"), Map.of("pods", "1"));
        drain();
        post(gus, "/volumes/data/attach", target("vm", "box")).statusCode(200).body("effect", equalTo("HOTPLUG"));
        RecordedRequest add = drain().stream().filter(r -> r.getPath().equals(base + "addvolume")).findFirst().orElseThrow();
        assertEquals("polyopenstack:wl-gus", add.getHeader("Impersonate-User"));
        String body = add.getBody().readUtf8();
        assertTrue(body.contains("\"claimName\":\"data\"") && body.contains("\"name\":\"vol-data\""), body);

        post(gus, "/volumes/plain/attach", target("vm", "box")).statusCode(409).body("code", equalTo("INVALID_STATE"));
        post(gus, "/volumes/data/detach", target("vm", "box")).statusCode(409).body("code", equalTo("NOT_ATTACHED"));
        post(gus, "/volumes/data/attach", target("vm", "ghost")).statusCode(404);
        post(gus, "/volumes/ghost/attach", target("vm", "box")).statusCode(404);
        post(gus, "/volumes/data/attach", target("node", "box")).statusCode(400);

        // As KubeVirt leaves the VM after addvolume.
        client.resources(VirtualMachine.class).inNamespace(ns).withName("box").delete();
        vm(ns, "box", List.of(Map.of("name", "vol-data", "persistentVolumeClaim",
                Map.of("claimName", "data", "hotpluggable", true))));
        client.v1().events().inNamespace(ns).resource(new EventBuilder()
                .withNewMetadata().withName("hp").endMetadata().withType("Warning").withReason("FailedCreate")
                .withMessage("no room").withLastTimestamp(java.time.Instant.now().toString())
                .withNewInvolvedObject().withKind("VirtualMachineInstance").withName("box").endInvolvedObject().build()).create();
        get(gus, "/volumes/data").body("status", equalTo("Attaching")).body("problem.message", equalTo("no room"));
        client.resources(VirtualMachineInstance.class).inNamespace(ns).withName("box").delete();
        vmi(ns, "box", List.of(Map.of("name", "vol-data", "target", "vdb", "phase", "Ready")));
        get(gus, "/volumes/data").body("status", equalTo("InUse")).body("problem", nullValue())
                .body("usedBy[0].kind", equalTo("vm")).body("usedBy[0].name", equalTo("box"));
        post(gus, "/volumes/data/detach", target("vm", "box")).statusCode(200).body("effect", equalTo("HOTPLUG"));
    }

    @Test
    void changesTheDisksOfAStoppedVm() {
        String hal = user("wl-hal");
        String ns = "user-wl-hal";
        claim(ns, "plain", false);
        claim(ns, "box-root", true);
        vm(ns, "box", List.of(Map.of("name", "root", "dataVolume", Map.of("name", "box-root"))));
        // Just stopped: the finished instance is still there.
        client.resource(client.getKubernetesSerialization().convertValue(Map.of(
                "apiVersion", "kubevirt.io/v1", "kind", "VirtualMachineInstance",
                "metadata", Map.of("name", "box", "namespace", ns), "spec", Map.of(),
                "status", Map.of("phase", "Succeeded")), VirtualMachineInstance.class)).create();
        post(hal, "/volumes/plain/attach", target("vm", "box")).statusCode(200).body("effect", equalTo("NEXT_START"));
        client.resources(VirtualMachineInstance.class).inNamespace(ns).withName("box").delete();
        var spec = vmSpec(ns);
        assertEquals("plain", spec.getVolumes().get(1).getPersistentVolumeClaim().getClaimName());
        assertEquals("vol-plain", spec.getDomain().getDevices().getDisks().get(1).getName());
        post(hal, "/volumes/plain/attach", target("vm", "box")).statusCode(409).body("code", equalTo("VOLUME_IN_USE"));

        vmi(ns, "box", List.of());
        post(hal, "/volumes/plain/detach", target("vm", "box")).statusCode(409).body("code", equalTo("INVALID_STATE"));
        client.resources(VirtualMachineInstance.class).inNamespace(ns).withName("box").delete();
        post(hal, "/volumes/box-root/detach", target("vm", "box")).statusCode(409).body("message", containsString("racine"));
        post(hal, "/volumes/plain/detach", target("vm", "box")).statusCode(200);
        assertEquals(1, vmSpec(ns).getVolumes().size());
        assertEquals("root", vmSpec(ns).getDomain().getDevices().getDisks().get(0).getName());
        assertEquals(1, vmSpec(ns).getDomain().getDevices().getDisks().size());
    }

    @Test
    void attachesToADeploymentAndToASinglePod() {
        String ida = user("wl-ida");
        String ns = "user-wl-ida";
        claim(ns, "data", true);
        claim(ns, "plain", false);
        post(ida, "/workloads", Map.of("name", "web", "kind", "Deployment", "image", IMAGE)).statusCode(201);
        post(ida, "/workloads", Map.of("name", "one", "kind", "Pod", "image", IMAGE)).statusCode(201);

        post(ida, "/volumes/data/attach", Map.of("target", Map.of("kind", "workload", "name", "web"), "mountPath", "/data"))
                .statusCode(200).body("effect", equalTo("ROLLOUT"));
        var template = deployment(ns, "web").getSpec().getTemplate().getSpec();
        assertEquals("data", template.getVolumes().get(0).getPersistentVolumeClaim().getClaimName());
        assertEquals("/data", template.getContainers().get(0).getVolumeMounts().get(0).getMountPath());
        // Two generations of pods must not write to the same files.
        assertEquals("Recreate", deployment(ns, "web").getSpec().getStrategy().getType());
        post(ida, "/volumes/data/attach", target("workload", "one")).statusCode(409).body("code", equalTo("VOLUME_IN_USE"));
        post(ida, "/volumes/plain/attach", Map.of("target", Map.of("kind", "workload", "name", "web"), "mountPath", "/data"))
                .statusCode(400).body("details.fields.mountPath", notNullValue());
        post(ida, "/volumes/data/detach", target("workload", "web")).statusCode(200);
        assertTrue(deployment(ns, "web").getSpec().getTemplate().getSpec().getVolumes().isEmpty());
        assertTrue(deployment(ns, "web").getSpec().getTemplate().getSpec().getContainers().get(0).getVolumeMounts().isEmpty());
        assertEquals("RollingUpdate", deployment(ns, "web").getSpec().getStrategy().getType());

        String uid = client.pods().inNamespace(ns).withName("one").get().getMetadata().getUid();
        post(ida, "/volumes/plain/attach", target("workload", "one")).statusCode(200)
                .body("effect", equalTo("RECREATED")).body("message", containsString("recréé"));
        Pod one = client.pods().inNamespace(ns).withName("one").get();
        assertNotEquals(uid, one.getMetadata().getUid());
        assertEquals("one", one.getMetadata().getLabels().get(PolyOpenStack.LABEL_WORKLOAD));
        var mount = one.getSpec().getContainers().get(0).getVolumeMounts().get(0);
        assertEquals("/mnt/plain", mount.getMountPath());
        assertNull(mount.getSubPath()); // made with kubectl: its files are at the root
        patch(ida, "/workloads/one", Map.of("image", "busybox")).statusCode(200).body("image", equalTo("busybox"))
                .body("volumes[0].name", equalTo("plain"));
        post(ida, "/volumes/plain/detach", target("workload", "one")).statusCode(200);
        assertFalse(client.pods().inNamespace(ns).withName("one").get().getSpec().getVolumes().stream()
                .anyMatch(v -> v.getPersistentVolumeClaim() != null));
    }

    @Test
    void openApiListsTheEndpoints() {
        String doc = given().get("/api/openapi").then().statusCode(200).extract().asString();
        for (String path : List.of("/workloads", "/workloads/{name}", "/workloads/{name}/scale", "/volumes",
                "/volumes/{name}", "/volumes/{name}/attach", "/volumes/{name}/detach")) {
            assertTrue(doc.contains("/api/v1" + path + ":"), path);
        }
    }

    // --- fixtures

    String user(String name) {
        String admin = ApiTest.admin();
        if (client.resources(PolyUser.class).withName(name).get() == null) {
            ApiTest.createUser(admin, name);
        }
        return ApiTest.login(name, PASSWORD);
    }

    static Map<String, Object> target(String kind, String name) {
        return Map.of("target", Map.of("kind", kind, "name", name));
    }

    static ValidatableResponse post(String session, String path, Object body) {
        return given().cookie(COOKIE, session).contentType(ContentType.JSON).body(body).post("/api/v1" + path).then();
    }

    static ValidatableResponse patch(String session, String path, Object body) {
        return given().cookie(COOKIE, session).contentType(ContentType.JSON).body(body).patch("/api/v1" + path).then();
    }

    static ValidatableResponse get(String session, String path) {
        return given().cookie(COOKIE, session).get("/api/v1" + path).then();
    }

    static ValidatableResponse delete(String session, String path) {
        return given().cookie(COOKIE, session).delete("/api/v1" + path).then();
    }

    Deployment deployment(String ns, String name) {
        return client.apps().deployments().inNamespace(ns).withName(name).get();
    }

    io.kubevirt.v1.virtualmachinespec.template.Spec vmSpec(String ns) {
        return client.resources(VirtualMachine.class).inNamespace(ns).withName("box").get().getSpec().getTemplate().getSpec();
    }

    /** @param prepared made by CDI for a DataVolume, so it holds a disk image */
    void claim(String ns, String name, boolean prepared) {
        var meta = new ObjectMetaBuilder().withName(name);
        if (prepared) {
            meta.addNewOwnerReference().withApiVersion("cdi.kubevirt.io/v1beta1").withKind("DataVolume").withName(name)
                    .withUid("u").endOwnerReference();
            client.resource(client.getKubernetesSerialization().convertValue(Map.of(
                    "apiVersion", "cdi.kubevirt.io/v1beta1", "kind", "DataVolume",
                    "metadata", Map.of("name", name, "namespace", ns),
                    "status", Map.of("phase", "Succeeded")), DataVolume.class)).create();
        }
        client.persistentVolumeClaims().inNamespace(ns).resource(new PersistentVolumeClaimBuilder()
                .withMetadata(meta.build()).withNewSpec().withNewResources().addToRequests("storage", new Quantity("1Gi"))
                .endResources().endSpec().withNewStatus().withPhase("Bound").endStatus().build()).create();
    }

    void pod(String ns, String name, String claim) {
        client.pods().inNamespace(ns).resource(new PodBuilder().withNewMetadata().withName(name).endMetadata()
                .withNewSpec().addNewContainer().withName("c").endContainer().addNewVolume().withName("v")
                .withNewPersistentVolumeClaim().withClaimName(claim).endPersistentVolumeClaim().endVolume().endSpec()
                .build()).create();
    }

    void replicaSetPod(String ns, String deployment, String hash, Pod pod) {
        pod.setMetadata(new ObjectMetaBuilder().withName(deployment + "-" + hash + "-x").withNamespace(ns)
                .addToLabels("pod-template-hash", hash).addToLabels(PolyOpenStack.LABEL_WORKLOAD, deployment)
                .addNewOwnerReference().withApiVersion("apps/v1").withKind("ReplicaSet").withName(deployment + "-" + hash)
                .withUid("u").endOwnerReference().build());
        client.pods().inNamespace(ns).resource(pod).create();
    }

    void vm(String ns, String name, List<Map<String, Object>> volumes) {
        client.resource(client.getKubernetesSerialization().convertValue(Map.of(
                "apiVersion", "kubevirt.io/v1", "kind", "VirtualMachine",
                "metadata", Map.of("name", name, "namespace", ns),
                "spec", Map.of("runStrategy", "Always", "template", Map.of("spec", Map.of(
                        "domain", Map.of("devices", Map.of("disks",
                                volumes.stream().map(v -> Map.of("name", v.get("name"))).toList())),
                        "volumes", volumes)))), VirtualMachine.class)).create();
    }

    void vmi(String ns, String name, List<Map<String, Object>> volumeStatus) {
        client.resource(client.getKubernetesSerialization().convertValue(Map.of(
                "apiVersion", "kubevirt.io/v1", "kind", "VirtualMachineInstance",
                "metadata", Map.of("name", name, "namespace", ns), "spec", Map.of(),
                "status", Map.of("phase", "Running", "volumeStatus", volumeStatus)), VirtualMachineInstance.class)).create();
    }

    void quota(String ns, Map<String, String> hard, Map<String, String> used) {
        Map<String, Quantity> h = new LinkedHashMap<>();
        hard.forEach((k, v) -> h.put(k, new Quantity(v)));
        Map<String, Quantity> u = new LinkedHashMap<>();
        used.forEach((k, v) -> u.put(k, new Quantity(v)));
        client.resourceQuotas().inNamespace(ns).resource(new ResourceQuotaBuilder()
                .withNewMetadata().withName(PolyOpenStack.QUOTA_NAME).withNamespace(ns).endMetadata()
                .withNewStatus().withHard(h).withUsed(u).endStatus().build()).createOr(r -> r.update());
    }

    List<RecordedRequest> drain() throws InterruptedException {
        List<RecordedRequest> requests = new ArrayList<>();
        RecordedRequest r;
        while ((r = mockServer.getKubernetesMockServer().takeRequest(100, TimeUnit.MILLISECONDS)) != null) {
            requests.add(r);
        }
        return requests;
    }
}
