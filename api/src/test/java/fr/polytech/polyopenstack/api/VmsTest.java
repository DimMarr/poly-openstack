package fr.polytech.polyopenstack.api;

import static fr.polytech.polyopenstack.api.ApiTest.COOKIE;
import static fr.polytech.polyopenstack.api.ApiTest.PASSWORD;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.polytech.polyopenstack.api.accounts.AccountMaintenance;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.mockwebserver.http.RecordedRequest;
import io.kubevirt.cdi.v1beta1.DataSource;
import io.kubevirt.cdi.v1beta1.DataSourceStatus;
import io.kubevirt.cdi.v1beta1.datasourcestatus.Conditions;
import io.kubevirt.instancetype.v1beta1.VirtualMachineClusterInstancetype;
import io.kubevirt.instancetype.v1beta1.VirtualMachineClusterInstancetypeSpec;
import io.kubevirt.instancetype.v1beta1.virtualmachineclusterinstancetypespec.Cpu;
import io.kubevirt.instancetype.v1beta1.virtualmachineclusterinstancetypespec.Memory;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.KubernetesServer;
import io.quarkus.test.kubernetes.client.KubernetesTestServer;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Flavors, images and VMs (M4: issues #39, #40, #41) against the fabric8 mock API server. */
@QuarkusTest
@WithKubernetesTestServer
class VmsTest {

    static final String KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGZ0b3RhbGx5LWZha2Uta2V5LWZvci10ZXN0cw== me@laptop";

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
        flavor("polyopenstack-small", 1, "512Mi", true);
        flavor("polyopenstack-large", 2, "2Gi", true);
        flavor("u1.medium", 1, "4Gi", false);
        image("debian-12", "Debian 12 (bookworm)", true);
        image("pending-image", "Pending", false);
    }

    String user(String name) {
        String admin = ApiTest.admin();
        if (client.resources(fr.polytech.polyopenstack.model.PolyUser.class).withName(name).get() == null) {
            ApiTest.createUser(admin, name);
        }
        return ApiTest.login(name, PASSWORD);
    }

    // --- #39 flavors and images

    @Test
    void usersSeeOnlyPolyOpenStackFlavorsAndTheAdminManagesThem() {
        String user = user("vm-flavors");
        given().cookie(COOKIE, user).get("/api/v1/flavors").then().statusCode(200)
                .body("name", hasItem("polyopenstack-small"))
                .body("name", not(hasItem("u1.medium")))
                .body("find { it.name == 'polyopenstack-large' }.cpu", equalTo(2))
                .body("find { it.name == 'polyopenstack-large' }.memory", equalTo("2Gi"));

        String admin = ApiTest.admin();
        given().cookie(COOKIE, user).contentType(ContentType.JSON)
                .body(Map.of("name", "huge", "cpu", 4, "memory", "4Gi"))
                .post("/api/v1/admin/flavors").then().statusCode(403);
        given().cookie(COOKIE, admin).contentType(ContentType.JSON)
                .body(Map.of("name", "Bad Name", "cpu", 0, "memory", "12"))
                .post("/api/v1/admin/flavors").then().statusCode(400)
                .body("details.fields.name", not(nullValue()))
                .body("details.fields.cpu", not(nullValue()))
                .body("details.fields.memory", not(nullValue()));
        given().cookie(COOKIE, admin).contentType(ContentType.JSON)
                .body(Map.of("name", "polyopenstack-xl", "displayName", "Extra large", "cpu", 4, "memory", "4Gi"))
                .post("/api/v1/admin/flavors").then().statusCode(201)
                .body("name", equalTo("polyopenstack-xl")).body("displayName", equalTo("Extra large"));
        VirtualMachineClusterInstancetype xl = client.resources(VirtualMachineClusterInstancetype.class)
                .withName("polyopenstack-xl").get();
        assertEquals("true", xl.getMetadata().getLabels().get(PolyOpenStack.LABEL_FLAVOR));
        assertEquals(4, xl.getSpec().getCpu().getGuest());
        given().cookie(COOKIE, user).get("/api/v1/flavors").then().body("name", hasItem("polyopenstack-xl"));

        given().cookie(COOKIE, admin).delete("/api/v1/admin/flavors/u1.medium").then().statusCode(404);
        given().cookie(COOKIE, admin).delete("/api/v1/admin/flavors/polyopenstack-xl").then().statusCode(204);
        assertNull(client.resources(VirtualMachineClusterInstancetype.class).withName("polyopenstack-xl").get());
        assertNotNull(client.resources(VirtualMachineClusterInstancetype.class).withName("u1.medium").get());
    }

    @Test
    void imagesShowTheirReadiness() {
        given().cookie(COOKIE, user("vm-images")).get("/api/v1/images").then().statusCode(200)
                .body("find { it.name == 'debian-12' }.ready", equalTo(true))
                .body("find { it.name == 'debian-12' }.displayName", equalTo("Debian 12 (bookworm)"))
                .body("find { it.name == 'debian-12' }.defaultUser", equalTo("debian"))
                .body("find { it.name == 'pending-image' }.ready", equalTo(false));
    }

    // --- #40 create

    @Test
    void createsTheVmAsTheUserWithClonedDiskCloudInitAndLabels() throws Exception {
        String alice = user("vm-alice");
        quota("user-vm-alice", "2Gi", "0");
        client.persistentVolumeClaims().inNamespace("user-vm-alice").resource(new PersistentVolumeClaimBuilder()
                .withNewMetadata().withName("data").endMetadata()
                .withNewSpec().withAccessModes("ReadWriteOnce").withNewResources()
                .addToRequests("storage", new Quantity("1Gi")).endResources().endSpec().build()).create();
        NetworkTest.group(alice, "ssh", 22).statusCode(201);
        drain();

        given().cookie(COOKIE, alice).contentType(ContentType.JSON)
                .body(Map.of("name", "web", "image", "debian-12", "flavor", "polyopenstack-small",
                        "sshPublicKey", KEY, "volumes", List.of("data"), "securityGroups", List.of("ssh")))
                .post("/api/v1/vms").then().statusCode(201)
                .body("name", equalTo("web")).body("flavor", equalTo("polyopenstack-small"))
                .body("image", equalTo("debian-12")).body("runStrategy", equalTo("Always"))
                .body("volumes", contains("data")).body("securityGroups", contains("ssh"));

        RecordedRequest create = drain().stream()
                .filter(r -> "POST".equals(r.getMethod()) && r.getPath().contains("/virtualmachines"))
                .findFirst().orElseThrow();
        assertEquals("polyopenstack:vm-alice", create.getHeader("Impersonate-User"));

        VirtualMachine vm = client.resources(VirtualMachine.class).inNamespace("user-vm-alice").withName("web").get();
        String yaml = Serialization.asYaml(vm);
        assertEquals("VirtualMachineClusterInstancetype", vm.getSpec().getInstancetype().getKind());
        assertEquals("polyopenstack-small", vm.getSpec().getInstancetype().getName());
        var dvt = vm.getSpec().getDataVolumeTemplates().get(0);
        assertEquals("web-root", dvt.getMetadata().getAdditionalProperties().get("name"));
        assertEquals("DataSource", dvt.getSpec().getSourceRef().getKind());
        assertEquals(PolyOpenStack.IMAGES_NAMESPACE, dvt.getSpec().getSourceRef().getNamespace());
        assertEquals("local-path", dvt.getSpec().getStorage().getStorageClassName());
        assertEquals("5Gi", dvt.getSpec().getStorage().getResources().getRequests().get("storage").getValue());
        assertTrue(yaml.contains("masquerade: {}"), yaml);
        String mac = vm.getSpec().getTemplate().getSpec().getDomain().getDevices().getInterfaces().get(0).getMacAddress();
        assertTrue(mac.matches("02(:[0-9a-f]{2}){5}"), mac);
        assertTrue(yaml.contains("claimName: \"data\""), yaml);
        assertTrue(yaml.contains("polyopenstack.polytech.fr/sg-ssh: \"true\""), yaml);
        assertTrue(yaml.contains("polyopenstack.polytech.fr/workload: \"web\""), yaml);
        assertEquals("vm-alice", vm.getMetadata().getLabels().get(PolyOpenStack.LABEL_OWNER));
        String userData = vm.getSpec().getTemplate().getSpec().getVolumes().stream()
                .filter(v -> v.getCloudInitNoCloud() != null).findFirst().orElseThrow()
                .getCloudInitNoCloud().getUserData();
        assertEquals("#cloud-config\nssh_authorized_keys:\n  - \"" + KEY + "\"\n", userData);

        given().cookie(COOKIE, alice).contentType(ContentType.JSON)
                .body(Map.of("name", "web", "image", "debian-12", "flavor", "polyopenstack-small", "sshPublicKey", KEY))
                .post("/api/v1/vms").then().statusCode(409); // ALREADY_EXISTS on a real API server
    }

    @Test
    void refusesInvalidRequestsAndWhatDoesNotFitWithoutCreatingAnything() {
        String bob = user("vm-bob");
        // 2Gi of memory, 1.5Gi used: a 512Mi VM needs 811Mi with its launcher overhead.
        quota("user-vm-bob", "2Gi", "1536Mi");
        given().cookie(COOKIE, bob).contentType(ContentType.JSON)
                .body(Map.of("name", "big", "image", "debian-12", "flavor", "polyopenstack-small", "sshPublicKey", KEY))
                .post("/api/v1/vms").then().statusCode(409)
                .body("code", equalTo("QUOTA_EXCEEDED"))
                .body("details.source", equalTo("preflight"))
                .body("message", equalTo("Quota dépassé : mémoire demandé 811Mi, utilisé 1536Mi, limite 2Gi ; "
                        + "mémoire (limite) demandé 835Mi, utilisé 1536Mi, limite 2Gi"));
        assertTrue(client.resources(VirtualMachine.class).inNamespace("user-vm-bob").list().getItems().isEmpty());

        given().cookie(COOKIE, bob).contentType(ContentType.JSON)
                .body(Map.of("name", "-bad", "image", "debian-12", "flavor", "polyopenstack-small",
                        "sshPublicKey", "ssh-ed25519 AAAA\n#cloud-config"))
                .post("/api/v1/vms").then().statusCode(400).body("code", equalTo("INVALID"))
                .body("details.fields.name", not(nullValue()))
                .body("details.fields.sshPublicKey", not(nullValue()));
        given().cookie(COOKIE, bob).contentType(ContentType.JSON)
                .body(Map.of("name", "vm1", "image", "debian-12", "flavor", "u1.medium", "sshPublicKey", KEY))
                .post("/api/v1/vms").then().statusCode(400).body("details.fields.flavor", containsString("u1.medium"));
        given().cookie(COOKIE, bob).contentType(ContentType.JSON)
                .body(Map.of("name", "vm1", "image", "pending-image", "flavor", "polyopenstack-small", "sshPublicKey", KEY))
                .post("/api/v1/vms").then().statusCode(409).body("code", equalTo("IMAGE_NOT_READY"));
        given().cookie(COOKIE, bob).contentType(ContentType.JSON)
                .body(Map.of("name", "vm1", "image", "debian-12", "flavor", "polyopenstack-small", "sshPublicKey", KEY,
                        "volumes", List.of("missing")))
                .post("/api/v1/vms").then().statusCode(400).body("details.fields.volumes", containsString("missing"));
        assertTrue(client.resources(VirtualMachine.class).inNamespace("user-vm-bob").list().getItems().isEmpty());

        given().cookie(COOKIE, ApiTest.admin()).contentType(ContentType.JSON)
                .body(Map.of("name", "vm1", "image", "debian-12", "flavor", "polyopenstack-small", "sshPublicKey", KEY))
                .post("/api/v1/vms").then().statusCode(400).body("code", equalTo("NAMESPACE_REQUIRED"));
    }

    @Test
    void refusesVolumesInUseAndATakenRootDiskName() {
        String erin = user("vm-erin");
        String ns = "user-vm-erin";
        for (String claim : List.of("data", "podded", "free", "web-root")) {
            client.persistentVolumeClaims().inNamespace(ns).resource(new PersistentVolumeClaimBuilder()
                    .withNewMetadata().withName(claim).endMetadata().build()).create();
        }
        client.pods().inNamespace(ns).resource(new io.fabric8.kubernetes.api.model.PodBuilder()
                .withNewMetadata().withName("app").endMetadata()
                .withNewSpec().addNewVolume().withName("v").withNewPersistentVolumeClaim().withClaimName("podded")
                .endPersistentVolumeClaim().endVolume().endSpec().build()).create();

        create(erin, "web", List.of()).statusCode(409).body("code", equalTo("ALREADY_EXISTS"))
                .body("message", containsString("web-root"));
        create(erin, "first", List.of("data")).statusCode(201);
        create(erin, "second", List.of("data")).statusCode(409).body("code", equalTo("VOLUME_IN_USE"));
        create(erin, "second", List.of("first-root")).statusCode(400); // no PVC in the mock: not cloned yet
        create(erin, "second", List.of("podded")).statusCode(409).body("code", equalTo("VOLUME_IN_USE"));
        create(erin, "second", List.of("free")).statusCode(201);
    }

    @Test
    void preflightCountsTheFilesystemOverheadOfTheRootDisk() {
        String frank = user("vm-frank");
        var rq = new ResourceQuotaBuilder()
                .withMetadata(new ObjectMetaBuilder().withName(PolyOpenStack.QUOTA_NAME).withNamespace("user-vm-frank").build())
                .withNewStatus().addToHard("requests.storage", new Quantity("5Gi"))
                .addToUsed("requests.storage", new Quantity("0")).endStatus().build();
        client.resourceQuotas().inNamespace("user-vm-frank").resource(rq).createOr(r -> r.update());
        create(frank, "web", List.of()).statusCode(409)
                .body("message", equalTo("Quota dépassé : stockage demandé 5428Mi, utilisé 0, limite 5Gi"));
    }

    // --- #41 details and lifecycle

    @Test
    void problemIgnoresNormalCloneStepsAndOldEvents() {
        String gina = user("vm-gina");
        String ns = "user-vm-gina";
        for (String name : List.of("normal", "recreated", "broken", "web.prod")) {
            vm(ns, name, "Provisioning", false, null);
        }
        String later = "2099-01-01T00:00:00Z";
        warning(ns, "DataVolume", "normal-root", "UploadTargetInUse", "pod x using PersistentVolumeClaim", later);
        warning(ns, "DataVolume", "normal-root", "Completed", "Clone Complete", later);
        warning(ns, "VirtualMachine", "recreated", "FailedCreate", "old refusal", "2020-01-01T00:00:00Z");
        warning(ns, "VirtualMachineInstance", "broken", "FailedCreate", "cannot create", later);
        warning(ns, "PersistentVolumeClaim", "web.prod-root", "ErrExceededQuota", "exceeded quota: polyopenstack-quota, "
                + "requested: requests.storage=6Gi, used: requests.storage=8Gi, limited: requests.storage=12Gi", later);

        given().cookie(COOKIE, gina).get("/api/v1/vms").then().statusCode(200)
                .body("find { it.name == 'normal' }.problem", nullValue())
                .body("find { it.name == 'recreated' }.problem", nullValue())
                .body("find { it.name == 'broken' }.problem.message", equalTo("cannot create"));
        // A name with a dot, possible with kubectl, can be opened and deleted.
        given().cookie(COOKIE, gina).get("/api/v1/vms/web.prod").then().statusCode(200)
                .body("problem.code", equalTo("QUOTA_EXCEEDED"));
        given().cookie(COOKIE, gina).delete("/api/v1/vms/web.prod").then().statusCode(204);
    }

    @Test
    void showsStateAddressNodeAndProblem() {
        String carol = user("vm-carol");
        String ns = "user-vm-carol";
        vm(ns, "running", "Running", true, null);
        vmi(ns, "running", "10.0.1.23", "dungbomb-1");
        vm(ns, "starved", "Starting", false,
                "pods \"virt-launcher-starved-x\" is forbidden: exceeded quota: polyopenstack-quota, "
                        + "requested: requests.memory=777Mi, used: requests.memory=1600Mi, limited: requests.memory=2Gi");
        client.services().inNamespace(ns).resource(new io.fabric8.kubernetes.api.model.ServiceBuilder()
                .withNewMetadata().withName("running-ssh").endMetadata()
                .withNewSpec().withType("NodePort").addToSelector(PolyOpenStack.LABEL_WORKLOAD, "running")
                .addNewPort().withPort(22).withNodePort(31022).endPort().endSpec().build()).create();

        given().cookie(COOKIE, carol).get("/api/v1/vms").then().statusCode(200)
                .body("name", contains("running", "starved"))
                .body("[0].status", equalTo("Running")).body("[0].ip", equalTo("10.0.1.23"))
                .body("[0].node", equalTo("dungbomb-1")).body("[0].problem", nullValue())
                .body("[0].externalAddresses", contains("162.38.112.223:31022"))
                .body("[1].problem.code", equalTo("QUOTA_EXCEEDED"))
                .body("[1].problem.message", equalTo("Quota dépassé : mémoire demandé 777Mi, utilisé 1600Mi, limite 2Gi"));
        given().cookie(COOKIE, carol).get("/api/v1/vms/running").then().statusCode(200).body("ip", equalTo("10.0.1.23"));
        given().cookie(COOKIE, carol).get("/api/v1/vms/nothing").then().statusCode(404).body("code", equalTo("NOT_FOUND"));
        given().cookie(COOKIE, ApiTest.admin()).queryParam("namespace", ns).get("/api/v1/vms").then().statusCode(200)
                .body("size()", equalTo(2));
    }

    @Test
    void startStopRestartGoThroughTheSubresourcesAsTheUser() throws Exception {
        String dave = user("vm-dave");
        String ns = "user-vm-dave";
        vm(ns, "box", "Stopped", false, null);
        String base = "/apis/subresources.kubevirt.io/v1/namespaces/" + ns + "/virtualmachines/box/";
        mockServer.expect().put().withPath(base + "start").andReturn(202, "").once();
        mockServer.expect().put().withPath(base + "stop").andReturn(409, new StatusBuilder().withCode(409)
                .withReason("Conflict").withMessage("Halted does not support manual stop requests").build()).once();
        mockServer.expect().put().withPath(base + "restart").andReturn(403, new StatusBuilder().withCode(403)
                .withReason("Forbidden").withMessage("forbidden: User \"polyopenstack:vm-dave\" cannot update").build())
                .once();
        drain();

        given().cookie(COOKIE, dave).post("/api/v1/vms/box/start").then().statusCode(204);
        RecordedRequest start = drain().stream().filter(r -> r.getPath().equals(base + "start")).findFirst().orElseThrow();
        assertEquals("PUT", start.getMethod());
        assertEquals("polyopenstack:vm-dave", start.getHeader("Impersonate-User"));
        assertEquals(List.of("polyopenstack:users"), start.getHeaders().headers("Impersonate-Group"));

        given().cookie(COOKIE, dave).post("/api/v1/vms/box/stop").then().statusCode(409)
                .body("code", equalTo("INVALID_STATE")).body("message", equalTo("La machine virtuelle est déjà arrêtée."));
        given().cookie(COOKIE, dave).post("/api/v1/vms/box/restart").then().statusCode(403)
                .body("details.source", equalTo("kubernetes"));
        given().cookie(COOKIE, dave).post("/api/v1/vms/ghost/start").then().statusCode(404);

        given().cookie(COOKIE, dave).delete("/api/v1/vms/box").then().statusCode(204);
        assertNull(client.resources(VirtualMachine.class).inNamespace(ns).withName("box").get());
        given().cookie(COOKIE, dave).delete("/api/v1/vms/box").then().statusCode(404);
    }

    @Test
    void openApiListsTheVmEndpoints() {
        String doc = given().get("/api/openapi").then().statusCode(200).extract().asString();
        for (String path : List.of("/api/v1/flavors", "/api/v1/images", "/api/v1/vms", "/api/v1/vms/{name}",
                "/api/v1/vms/{name}/start", "/api/v1/vms/{name}/stop", "/api/v1/vms/{name}/restart",
                "/api/v1/admin/flavors", "/api/v1/admin/flavors/{name}")) {
            assertTrue(doc.contains(path + ":"), path);
        }
    }

    // --- fixtures

    io.restassured.response.ValidatableResponse create(String session, String name, List<String> volumes) {
        return given().cookie(COOKIE, session).contentType(ContentType.JSON)
                .body(Map.of("name", name, "image", "debian-12", "flavor", "polyopenstack-small", "sshPublicKey", KEY,
                        "volumes", volumes))
                .post("/api/v1/vms").then();
    }

    void warning(String ns, String kind, String object, String reason, String message, String at) {
        client.v1().events().inNamespace(ns).resource(new io.fabric8.kubernetes.api.model.EventBuilder()
                .withNewMetadata().withName((object + "-" + reason).toLowerCase()).endMetadata()
                .withType("Warning").withReason(reason).withMessage(message).withLastTimestamp(at)
                .withNewInvolvedObject().withKind(kind).withName(object).withNamespace(ns).endInvolvedObject()
                .build()).create();
    }

    void flavor(String name, int cpu, String memory, boolean labelled) {
        Cpu c = new Cpu();
        c.setGuest(cpu);
        Memory m = new Memory();
        m.setGuest(new IntOrString(memory));
        VirtualMachineClusterInstancetypeSpec spec = new VirtualMachineClusterInstancetypeSpec();
        spec.setCpu(c);
        spec.setMemory(m);
        VirtualMachineClusterInstancetype it = new VirtualMachineClusterInstancetype();
        ObjectMetaBuilder meta = new ObjectMetaBuilder().withName(name);
        if (labelled) {
            meta.addToLabels(PolyOpenStack.LABEL_FLAVOR, "true");
        }
        it.setMetadata(meta.build());
        it.setSpec(spec);
        client.resource(it).createOr(r -> r.update());
    }

    void image(String name, String displayName, boolean ready) {
        DataSource ds = new DataSource();
        ds.setMetadata(new ObjectMetaBuilder().withName(name).withNamespace(PolyOpenStack.IMAGES_NAMESPACE)
                .addToLabels(PolyOpenStack.LABEL_IMAGE, "true")
                .addToAnnotations(PolyOpenStack.ANNOTATION_DISPLAY_NAME, displayName)
                .addToAnnotations(PolyOpenStack.ANNOTATION_DEFAULT_USER, "debian").build());
        if (ready) {
            Conditions c = new Conditions();
            c.setType("Ready");
            c.setStatus("True");
            DataSourceStatus status = new DataSourceStatus();
            status.setConditions(List.of(c));
            ds.setStatus(status);
        }
        client.resource(ds).createOr(r -> r.update());
    }

    void vm(String ns, String name, String printable, boolean ready, String failure) {
        Map<String, Object> status = new java.util.LinkedHashMap<>(Map.of("printableStatus", printable, "ready", ready));
        if (failure != null) {
            status.put("conditions", List.of(Map.of("type", "Failure", "status", "True", "reason", "FailedCreate",
                    "message", failure)));
        }
        VirtualMachine vm = client.getKubernetesSerialization().convertValue(Map.of(
                "apiVersion", "kubevirt.io/v1", "kind", "VirtualMachine",
                "metadata", Map.of("name", name, "namespace", ns),
                "spec", Map.of("runStrategy", "Always",
                        "instancetype", Map.of("kind", "VirtualMachineClusterInstancetype", "name", "polyopenstack-small"),
                        "template", Map.of("spec", Map.of())),
                "status", status), VirtualMachine.class);
        client.resource(vm).create();
    }

    void vmi(String ns, String name, String ip, String node) {
        VirtualMachineInstance vmi = client.getKubernetesSerialization().convertValue(Map.of(
                "apiVersion", "kubevirt.io/v1", "kind", "VirtualMachineInstance",
                "metadata", Map.of("name", name, "namespace", ns),
                "spec", Map.of(),
                "status", Map.of("phase", "Running", "nodeName", node,
                        "interfaces", List.of(Map.of("name", "default", "ipAddress", ip)))), VirtualMachineInstance.class);
        client.resource(vmi).create();
    }

    void quota(String ns, String memory, String usedMemory) {
        var rq = new ResourceQuotaBuilder()
                .withMetadata(new ObjectMetaBuilder().withName(PolyOpenStack.QUOTA_NAME).withNamespace(ns).build())
                .withNewSpec().addToHard("requests.memory", new Quantity(memory))
                .addToHard("limits.memory", new Quantity(memory)).endSpec()
                .withNewStatus().addToHard("requests.memory", new Quantity(memory))
                .addToHard("limits.memory", new Quantity(memory))
                .addToUsed("requests.memory", new Quantity(usedMemory))
                .addToUsed("limits.memory", new Quantity(usedMemory)).endStatus()
                .build();
        client.resourceQuotas().inNamespace(ns).resource(rq).createOr(r -> r.update());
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
