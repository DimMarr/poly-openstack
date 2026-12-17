package fr.polytech.polyopenstack.api.workloads;

import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.error.QuotaErrors;
import fr.polytech.polyopenstack.api.resources.Names;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.KubernetesClientTimeoutException;
import io.kubevirt.v1.VirtualMachine;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Lookup and changes common to the two kinds of workload, Deployments and single pods. */
public final class Workloads {

    private static final long GRACE_PERIOD_SECONDS = 10;
    private static final long DELETE_TIMEOUT_SECONDS = 40;
    /** The quota releases a deleted pod's share a moment after the pod is gone. */
    private static final int CREATE_ATTEMPTS = 10;
    private static final String POD_TEMPLATE_HASH = "pod-template-hash";

    private Workloads() {
    }

    /** One of the two is null. */
    record Found(Deployment deployment, Pod pod) {

        PodSpec spec() {
            return deployment != null ? deployment.getSpec().getTemplate().getSpec() : pod.getSpec();
        }
    }

    static Found require(KubernetesClient kube, String ns, String name) {
        if (Names.OBJECT_NAME.matcher(name).matches()) {
            Deployment deployment = kube.apps().deployments().inNamespace(ns).withName(name).get();
            if (deployment != null) {
                return new Found(deployment, null);
            }
            Pod pod = kube.pods().inNamespace(ns).withName(name).get();
            if (pod != null && single(pod)) {
                return new Found(null, pod);
            }
        }
        throw new ApiException(404, "NOT_FOUND", "Conteneur introuvable.");
    }

    /** A pod nothing manages: not a Deployment's, a VM's nor a CDI pod. */
    public static boolean single(Pod pod) {
        return pod.getMetadata().getOwnerReferences() == null || pod.getMetadata().getOwnerReferences().isEmpty();
    }

    /** Name of the Deployment a pod belongs to, or null. */
    public static String deploymentOf(Pod pod) {
        List<OwnerReference> owners = pod.getMetadata().getOwnerReferences();
        String hash = pod.getMetadata().getLabels() == null ? null : pod.getMetadata().getLabels().get(POD_TEMPLATE_HASH);
        if (owners == null || hash == null) {
            return null;
        }
        return owners.stream().filter(o -> "ReplicaSet".equals(o.getKind()) && o.getName().endsWith("-" + hash))
                .map(o -> o.getName().substring(0, o.getName().length() - hash.length() - 1)).findFirst().orElse(null);
    }

    /**
     * VMs, Deployments and single pods share one set of names: the Services that expose them select
     * the label {@code workload=<name>}.
     */
    public static void requireFreeName(KubernetesClient kube, String ns, String name) {
        boolean container = kube.apps().deployments().inNamespace(ns).withName(name).get() != null
                || kube.pods().inNamespace(ns).withName(name).get() != null;
        if (container) {
            throw new ApiException(409, "ALREADY_EXISTS", "Un conteneur nommé " + name + " existe déjà.");
        }
    }

    static void requireFreeNameForContainer(KubernetesClient kube, String ns, String name) {
        requireFreeName(kube, ns, name);
        if (kube.resources(VirtualMachine.class).inNamespace(ns).withName(name).get() != null) {
            throw new ApiException(409, "ALREADY_EXISTS", "Une machine virtuelle nommée " + name + " existe déjà.");
        }
    }

    /** What one pod of this spec takes from the quota, in base units. */
    static Map<String, BigDecimal> perPod(PodSpec spec) {
        Map<String, BigDecimal> total = new LinkedHashMap<>();
        for (Container c : spec.getContainers()) {
            if (c.getResources() != null) {
                sum(total, "requests.cpu", c.getResources().getRequests(), "cpu");
                sum(total, "requests.memory", c.getResources().getRequests(), "memory");
                sum(total, "limits.memory", c.getResources().getLimits(), "memory");
            }
        }
        return total;
    }

    private static void sum(Map<String, BigDecimal> total, String key, Map<String, Quantity> amounts, String resource) {
        if (amounts != null && amounts.get(resource) != null) {
            total.merge(key, Quantity.getAmountInBytes(amounts.get(resource)), BigDecimal::add);
        }
    }

    /**
     * Deletes a single pod and creates it again with another spec: a pod's volumes, environment
     * and resources are immutable. Waits for the deletion, at most {@value #DELETE_TIMEOUT_SECONDS} s.
     */
    static Pod recreate(KubernetesClient kube, String ns, Pod old, PodSpec spec) {
        spec.setNodeName(null);
        Pod replacement = new PodBuilder()
                .withMetadata(new ObjectMetaBuilder().withName(old.getMetadata().getName()).withNamespace(ns)
                        .withLabels(old.getMetadata().getLabels()).withAnnotations(old.getMetadata().getAnnotations()).build())
                .withSpec(spec).build();
        var resource = kube.pods().inNamespace(ns).withName(old.getMetadata().getName());
        resource.withGracePeriod(GRACE_PERIOD_SECONDS).delete();
        try {
            resource.waitUntilCondition(Objects::isNull, DELETE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (KubernetesClientTimeoutException e) {
            throw new ApiException(504, "TIMEOUT", "Le pod met trop de temps à s'arrêter : il est en cours de "
                    + "suppression et n'a pas été recréé. Créez-le à nouveau dans un instant.");
        }
        for (int attempt = 1; ; attempt++) {
            try {
                return kube.pods().inNamespace(ns).resource(replacement).create();
            } catch (KubernetesClientException e) {
                boolean quota = e.getCode() == 403 && QuotaErrors.parse(e.getMessage()).isPresent();
                if (!quota || attempt == CREATE_ATTEMPTS) {
                    throw e;
                }
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
