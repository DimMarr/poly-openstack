package fr.polytech.polyopenstack.operator;

import static fr.polytech.polyopenstack.model.PolyOpenStack.*;

import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.api.model.LimitRange;
import io.fabric8.kubernetes.api.model.LimitRangeBuilder;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import io.fabric8.kubernetes.api.model.rbac.ClusterRoleBinding;
import io.fabric8.kubernetes.api.model.rbac.ClusterRoleBindingBuilder;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingBuilder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Desired state of the objects the controller writes for an account (docs/ARCHITECTURE.md,
 * sections 8.3 and 10.1). Pure functions: no API call, so every object is unit-testable.
 */
public final class TenantObjects {

    static final String POD_SECURITY_ENFORCE = "pod-security.kubernetes.io/enforce";
    static final String CILIUM_NAMESPACE_KEY = "k8s:io.kubernetes.pod.namespace";
    static final String CILIUM_NAMESPACE_LABEL_PREFIX = "k8s:io.cilium.k8s.namespace.labels.";
    static final String CILIUM_API_VERSION = "cilium.io/v2";
    /** CDI namespaces allowed to reach tenant pods: host-assisted clone and upload servers. */
    static final List<String> CDI_NAMESPACES = List.of(IMAGES_NAMESPACE, "cdi");

    private final OperatorConfig config;

    public TenantObjects(OperatorConfig config) {
        this.config = config;
    }

    static String name(PolyUser user) {
        return user.getMetadata().getName();
    }

    static OwnerReference ownerReference(PolyUser user) {
        return new OwnerReferenceBuilder()
                .withApiVersion(user.getApiVersion())
                .withKind(user.getKind())
                .withName(name(user))
                .withUid(user.getMetadata().getUid())
                .withController(true)
                .withBlockOwnerDeletion(true)
                .build();
    }

    static Map<String, String> labels(PolyUser user) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(LABEL_MANAGED_BY, MANAGED_BY_VALUE);
        labels.put(LABEL_OWNER, name(user));
        return labels;
    }

    /** Metadata of an object owned by the account; {@code namespace} is null for cluster-scoped objects. */
    static ObjectMeta metadata(PolyUser user, String name, String namespace) {
        return new ObjectMetaBuilder()
                .withName(name)
                .withNamespace(namespace)
                .withLabels(labels(user))
                .withOwnerReferences(ownerReference(user))
                .build();
    }

    // 1. Namespace: baseline PodSecurity forbids privileged pods created with kubectl. KubeVirt
    //    gives each virt-launcher a memory limit equal to its request (default: twice), so a VM
    //    counts once in limits.memory as in requests.memory (docs/adr/0021).
    public Namespace namespace(PolyUser user) {
        ObjectMeta meta = metadata(user, userNamespace(name(user)), null);
        meta.getLabels().put(POD_SECURITY_ENFORCE, "baseline");
        meta.getLabels().put(AUTO_MEMORY_LIMITS_RATIO, "1");
        return new NamespaceBuilder().withMetadata(meta).build();
    }

    // 2. ResourceQuota (docs/adr/0011-quotas-and-clear-errors.md): requests for CPU and memory,
    //    limits.memory so that KubeVirt sets launcher limits, no LoadBalancer at all.
    public ResourceQuota resourceQuota(PolyUser user) {
        PolyUserSpec.Quota quota = user.getSpec() != null && user.getSpec().quota != null
                ? user.getSpec().quota : new PolyUserSpec.Quota();
        OperatorConfig.DefaultQuota defaults = config.defaultQuota();
        String memory = Objects.requireNonNullElse(quota.memory, defaults.memory());
        Map<String, Quantity> hard = new LinkedHashMap<>();
        hard.put("count/virtualmachines.kubevirt.io", count(quota.vms, defaults.vms()));
        hard.put("pods", count(quota.pods, defaults.pods()));
        hard.put("requests.cpu", new Quantity(Objects.requireNonNullElse(quota.cpu, defaults.cpu())));
        hard.put("requests.memory", new Quantity(memory));
        hard.put("limits.memory", new Quantity(memory));
        hard.put("requests.storage", new Quantity(Objects.requireNonNullElse(quota.storage, defaults.storage())));
        hard.put("persistentvolumeclaims", count(quota.volumes, defaults.volumes()));
        hard.put("services.nodeports", count(quota.nodePorts, defaults.nodePorts()));
        hard.put("services.loadbalancers", new Quantity("0"));
        return new ResourceQuotaBuilder()
                .withMetadata(metadata(user, QUOTA_NAME, userNamespace(name(user))))
                .withNewSpec().withHard(hard).endSpec()
                .build();
    }

    private static Quantity count(Integer value, int fallback) {
        return new Quantity(String.valueOf(value != null ? value : fallback));
    }

    // 3. LimitRange: plain containers without resources would otherwise be refused by the quota.
    public LimitRange limitRange(PolyUser user) {
        OperatorConfig.LimitRange limits = config.limitRange();
        return new LimitRangeBuilder()
                .withMetadata(metadata(user, LIMIT_RANGE_NAME, userNamespace(name(user))))
                .withNewSpec()
                .addNewLimit()
                .withType("Container")
                .withDefaultRequest(Map.of(
                        "cpu", new Quantity(limits.defaultRequestCpu()),
                        "memory", new Quantity(limits.defaultRequestMemory())))
                .withDefault(Map.of(
                        "cpu", new Quantity(limits.defaultCpu()),
                        "memory", new Quantity(limits.defaultMemory())))
                .endLimit()
                .endSpec()
                .build();
    }

    // 4. RoleBinding of the user's rights, in their namespace only.
    public RoleBinding userRoleBinding(PolyUser user) {
        return new RoleBindingBuilder()
                .withMetadata(metadata(user, USER_ROLE_BINDING, userNamespace(name(user))))
                .withNewRoleRef("rbac.authorization.k8s.io", "ClusterRole", USER_CLUSTER_ROLE)
                .addNewSubject().withApiGroup("rbac.authorization.k8s.io").withKind("User")
                .withName(kubernetesUser(name(user))).endSubject()
                .build();
    }

    // 5b. Image cloning by the VMs, authorized as the ServiceAccount "default" (docs/adr/0018).
    public RoleBinding imageCloneRoleBinding(PolyUser user) {
        return new RoleBindingBuilder()
                .withMetadata(metadata(user, PolyOpenStack.imageCloneRoleBinding(name(user)), IMAGES_NAMESPACE))
                .withNewRoleRef("rbac.authorization.k8s.io", "Role", IMAGE_CLONE_ROLE)
                .addNewSubject().withKind("ServiceAccount").withName("default")
                .withNamespace(userNamespace(name(user))).endSubject()
                .build();
    }

    // Admins: rights in every namespace (R7).
    public ClusterRoleBinding adminClusterRoleBinding(PolyUser user) {
        return new ClusterRoleBindingBuilder()
                .withMetadata(metadata(user, PolyOpenStack.adminClusterRoleBinding(name(user)), null))
                .withNewRoleRef("rbac.authorization.k8s.io", "ClusterRole", ADMIN_CLUSTER_ROLE)
                .addNewSubject().withApiGroup("rbac.authorization.k8s.io").withKind("User")
                .withName(kubernetesUser(name(user))).endSubject()
                .build();
    }

    // 5. Tenant isolation (docs/adr/0009-network-isolation.md, verified by tests/spikes/m0-cilium.sh):
    //    deny rules win over any allow rule the user writes in their namespace.
    public GenericKubernetesResource tenantPolicy(PolyUser user) {
        String ns = userNamespace(name(user));
        Map<String, Object> otherTenants = Map.of("matchExpressions", List.of(
                Map.of("key", CILIUM_NAMESPACE_LABEL_PREFIX + LABEL_OWNER, "operator", "Exists"),
                Map.of("key", CILIUM_NAMESPACE_KEY, "operator", "NotIn", "values", List.of(ns))));
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("endpointSelector", Map.of("matchLabels", Map.of(CILIUM_NAMESPACE_KEY, ns)));
        spec.put("ingressDeny", List.of(Map.of("fromEndpoints", List.of(otherTenants))));
        spec.put("egressDeny", List.of(
                Map.of("toEndpoints", List.of(otherTenants)),
                Map.of("toEntities", List.of("host", "remote-node"))));
        return new GenericKubernetesResourceBuilder()
                .withApiVersion(CILIUM_API_VERSION)
                .withKind("CiliumClusterwideNetworkPolicy")
                .withMetadata(metadata(user, PolyOpenStack.tenantPolicy(name(user)), null))
                .withAdditionalProperties(Map.of("spec", spec))
                .build();
    }

    // 5. Baseline, everything closed by default: ingress from the namespace itself (and from the
    //    CDI pods that clone images into it), egress to the namespace, DNS and the Internet.
    public GenericKubernetesResource baselinePolicy(PolyUser user) {
        Map<String, Object> sameNamespace = Map.of();
        List<Object> fromEndpoints = new ArrayList<>();
        fromEndpoints.add(sameNamespace);
        // A selector naming the namespace in matchLabels is not scoped to the policy's namespace.
        CDI_NAMESPACES.forEach(ns -> fromEndpoints.add(Map.of("matchLabels", Map.of(CILIUM_NAMESPACE_KEY, ns))));
        Map<String, Object> kubeDns = Map.of("matchLabels", Map.of(
                CILIUM_NAMESPACE_KEY, "kube-system", "k8s-app", "kube-dns"));
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("endpointSelector", Map.of());
        spec.put("ingress", List.of(Map.of("fromEndpoints", fromEndpoints)));
        spec.put("egress", List.of(
                Map.of("toEndpoints", List.of(sameNamespace)),
                Map.of("toEndpoints", List.of(kubeDns),
                        "toPorts", List.of(Map.of("ports", List.of(Map.of("port", "53", "protocol", "ANY"))))),
                Map.of("toEntities", List.of("world"))));
        ObjectMeta meta = metadata(user, BASELINE_POLICY, userNamespace(name(user)));
        meta.getLabels().put(LABEL_PROTECTED, "true");
        return new GenericKubernetesResourceBuilder()
                .withApiVersion(CILIUM_API_VERSION)
                .withKind("CiliumNetworkPolicy")
                .withMetadata(meta)
                .withAdditionalProperties(Map.of("spec", spec))
                .build();
    }
}
