package fr.polytech.polyopenstack.operator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TenantObjectsTest {

    final TenantObjects objects = new TenantObjects(TestConfig.create(Map.of("polyopenstack.default-quota.pods", "7")));

    static PolyUser user(String name, PolyUserSpec.Quota quota) {
        PolyUser user = new PolyUser();
        user.setMetadata(new ObjectMetaBuilder().withName(name).withUid("uid-" + name).build());
        user.setSpec(new PolyUserSpec());
        user.getSpec().quota = quota;
        return user;
    }

    @Test
    void quotaTakesTheSpecAndFallsBackToTheDefaults() {
        PolyUserSpec.Quota quota = new PolyUserSpec.Quota();
        quota.vms = 3;
        quota.memory = "4Gi";
        ResourceQuota rq = objects.resourceQuota(user("alice", quota));

        Map<String, Quantity> hard = rq.getSpec().getHard();
        assertEquals("user-alice", rq.getMetadata().getNamespace());
        assertEquals("polyopenstack-quota", rq.getMetadata().getName());
        assertEquals(new Quantity("3"), hard.get("count/virtualmachines.kubevirt.io"));
        assertEquals(new Quantity("7"), hard.get("pods"), "default from configuration");
        assertEquals(new Quantity("2"), hard.get("requests.cpu"));
        assertEquals(new Quantity("4Gi"), hard.get("requests.memory"));
        assertEquals(new Quantity("4Gi"), hard.get("limits.memory"));
        assertEquals(new Quantity("10Gi"), hard.get("requests.storage"));
        assertEquals(new Quantity("5"), hard.get("persistentvolumeclaims"));
        assertEquals(new Quantity("3"), hard.get("services.nodeports"));
        assertEquals(new Quantity("0"), hard.get("services.loadbalancers"));
        assertTrue(!hard.containsKey("limits.cpu"), "no CPU limit quota (docs/adr/0011)");
    }

    @Test
    void everyObjectIsLabelledAndOwnedByTheAccount() {
        PolyUser alice = user("alice", null);
        List<HasMetadata> all = List.of(objects.namespace(alice), objects.resourceQuota(alice),
                objects.limitRange(alice), objects.userRoleBinding(alice), objects.imageCloneRoleBinding(alice),
                objects.adminClusterRoleBinding(alice), objects.tenantPolicy(alice), objects.baselinePolicy(alice));
        for (HasMetadata object : all) {
            var meta = object.getMetadata();
            assertEquals("polyopenstack", meta.getLabels().get("app.kubernetes.io/managed-by"), meta.getName());
            assertEquals("alice", meta.getLabels().get("polyopenstack.polytech.fr/owner"), meta.getName());
            assertEquals("uid-alice", meta.getOwnerReferences().get(0).getUid(), meta.getName());
        }
        assertEquals("baseline", objects.namespace(alice).getMetadata().getLabels()
                .get("pod-security.kubernetes.io/enforce"));
        // docs/adr/0021: a VM counts once in limits.memory.
        assertEquals("1", objects.namespace(alice).getMetadata().getLabels()
                .get("alpha.kubevirt.io/auto-memory-limits-ratio"));
        assertEquals("true", objects.baselinePolicy(alice).getMetadata().getLabels()
                .get("polyopenstack.polytech.fr/protected"));
    }

    @Test
    void bindingsTargetTheAccountIdentity() {
        PolyUser alice = user("alice", null);
        var user = objects.userRoleBinding(alice);
        assertEquals("polyopenstack-user", user.getRoleRef().getName());
        assertEquals("ClusterRole", user.getRoleRef().getKind());
        assertEquals("polyopenstack:alice", user.getSubjects().get(0).getName());
        assertEquals("User", user.getSubjects().get(0).getKind());

        var clone = objects.imageCloneRoleBinding(alice);
        assertEquals("polyopenstack-images", clone.getMetadata().getNamespace());
        assertEquals("Role", clone.getRoleRef().getKind());
        assertEquals("ServiceAccount", clone.getSubjects().get(0).getKind());
        assertEquals("user-alice", clone.getSubjects().get(0).getNamespace());

        var admin = objects.adminClusterRoleBinding(alice);
        assertEquals("polyopenstack-admin-alice", admin.getMetadata().getName());
        assertEquals("polyopenstack-admin", admin.getRoleRef().getName());
    }

    /** Same shape as the policy verified on the cluster by tests/spikes/m0-cilium.sh. */
    @Test
    void tenantPolicyDeniesOtherTenantsAndTheNodes() {
        GenericKubernetesResource ccnp = objects.tenantPolicy(user("alice", null));
        String yaml = Serialization.asYaml(ccnp);
        assertEquals("polyopenstack-tenant-alice", ccnp.getMetadata().getName());
        assertEquals(null, ccnp.getMetadata().getNamespace());
        assertTrue(yaml.contains("k8s:io.kubernetes.pod.namespace: \"user-alice\""), yaml);
        assertTrue(yaml.contains("key: \"k8s:io.cilium.k8s.namespace.labels.polyopenstack.polytech.fr/owner\""), yaml);
        assertTrue(yaml.contains("operator: \"NotIn\""), yaml);
        assertTrue(yaml.contains("- \"host\"") && yaml.contains("- \"remote-node\""), yaml);
        assertTrue(yaml.contains("ingressDeny:") && yaml.contains("egressDeny:"), yaml);
    }

    @Test
    void baselineOpensOnlyTheNamespaceDnsAndTheInternet() {
        String yaml = Serialization.asYaml(objects.baselinePolicy(user("alice", null)));
        assertTrue(yaml.contains("toEntities:\n    - \"world\""), yaml);
        assertTrue(yaml.contains("k8s-app: \"kube-dns\""), yaml);
        assertTrue(!yaml.contains("cluster") && !yaml.contains("host"), yaml);
    }
}
