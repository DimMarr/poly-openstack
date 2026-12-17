package fr.polytech.polyopenstack.api.volumes;

import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.vms.VmDtos;
import fr.polytech.polyopenstack.api.workloads.Workloads;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.kubevirt.cdi.v1beta1.DataVolume;
import io.kubevirt.v1.VirtualMachine;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/** What a volume is and who uses it (docs/adr/0022). Every call reads Kubernetes as the user. */
public final class Volumes {

    public static final String VM = "vm";
    public static final String WORKLOAD = "workload";

    /** Name of a volume inside a VM or pod: {@code vol-<pvc>}. */
    public static final String POD_VOLUME_PREFIX = "vol-";
    /**
     * Directory of a prepared volume mounted in containers, so that they do not see the VM disk
     * image at its root (PostgreSQL, for one, refuses a data directory that is not empty).
     */
    public static final String CONTAINER_SUB_PATH = "data";

    private static final Set<String> FINISHED = Set.of("Succeeded", "Failed");
    private static final String KUBEVIRT_APP = "kubevirt.io";
    private static final String LAUNCHER_VM = "vm.kubevirt.io/name";
    private static final String HOTPLUG_VM = "kubevirt.io/owner-vmi-name";
    private static final String CDI_APP = "cdi.kubevirt.io";

    @Schema(name = "VolumeConsumer")
    public record Consumer(@Schema(description = "vm or workload", enumeration = {VM, WORKLOAD}) String kind, String name) {
    }

    private Volumes() {
    }

    /**
     * Whether the volume holds an empty VM disk image, written by CDI for a blank DataVolume.
     * KubeVirt only creates one when the VM starts: without it, hotplug never completes.
     */
    public static boolean prepared(PersistentVolumeClaim pvc) {
        return pvc.getMetadata().getOwnerReferences() != null && pvc.getMetadata().getOwnerReferences().stream()
                .anyMatch(o -> "DataVolume".equals(o.getKind()));
    }

    public static boolean ready(DataVolume dv) {
        return dv == null || dv.getStatus() != null && "Succeeded".equals(dv.getStatus().getPhase());
    }

    /**
     * Claim name to the VMs and workloads using it. Stopped VMs and Deployments scaled to 0 count;
     * pods cover what is still running after a detach.
     */
    static Map<String, Set<Consumer>> consumers(List<VirtualMachine> vms, List<Deployment> deployments, List<Pod> pods) {
        Map<String, Set<Consumer>> result = new LinkedHashMap<>();
        vms.forEach(vm -> VmDtos.claims(vm).forEach(c -> add(result, c, VM, vm.getMetadata().getName())));
        deployments.stream().filter(d -> d.getSpec() != null && d.getSpec().getTemplate() != null)
                .forEach(d -> claims(d.getSpec().getTemplate().getSpec() == null ? null
                        : d.getSpec().getTemplate().getSpec().getVolumes())
                        .forEach(c -> add(result, c, WORKLOAD, d.getMetadata().getName())));
        for (Pod pod : pods) {
            Map<String, String> labels = pod.getMetadata().getLabels() == null ? Map.of() : pod.getMetadata().getLabels();
            Map<String, String> annotations = pod.getMetadata().getAnnotations() == null
                    ? Map.of() : pod.getMetadata().getAnnotations();
            boolean finished = pod.getStatus() != null && FINISHED.contains(String.valueOf(pod.getStatus().getPhase()));
            // CDI pods fill the volume: that is "not ready", not "in use".
            if (finished || pod.getSpec() == null || labels.containsKey(CDI_APP)) {
                continue;
            }
            String vm = labels.containsKey(KUBEVIRT_APP)
                    ? labels.getOrDefault(LAUNCHER_VM, annotations.get(HOTPLUG_VM)) : null;
            String deployment = Workloads.deploymentOf(pod);
            for (String claim : claims(pod.getSpec().getVolumes())) {
                if (vm != null) {
                    add(result, claim, VM, vm);
                } else {
                    add(result, claim, WORKLOAD, deployment != null ? deployment : pod.getMetadata().getName());
                }
            }
        }
        return result;
    }

    private static void add(Map<String, Set<Consumer>> result, String claim, String kind, String name) {
        result.computeIfAbsent(claim, c -> new LinkedHashSet<>()).add(new Consumer(kind, name));
    }

    private static List<String> claims(List<Volume> volumes) {
        return volumes == null ? List.of() : volumes.stream().filter(v -> v.getPersistentVolumeClaim() != null)
                .map(v -> v.getPersistentVolumeClaim().getClaimName()).toList();
    }

    static Map<String, Set<Consumer>> consumers(KubernetesClient kube, String ns) {
        return consumers(kube.resources(VirtualMachine.class).inNamespace(ns).list().getItems(),
                kube.apps().deployments().inNamespace(ns).list().getItems(),
                kube.pods().inNamespace(ns).list().getItems());
    }

    /**
     * The volumes exist, are ready and nothing uses them: ReadWriteOnce does not stop two pods of
     * the same node from writing to one volume.
     *
     * @return the claims, by name
     */
    public static Map<String, PersistentVolumeClaim> requireFree(KubernetesClient kube, String ns, List<String> volumes) {
        Map<String, PersistentVolumeClaim> claims = new LinkedHashMap<>();
        if (volumes.isEmpty()) {
            return claims;
        }
        for (String volume : volumes) {
            PersistentVolumeClaim pvc = kube.persistentVolumeClaims().inNamespace(ns).withName(volume).get();
            DataVolume dv = kube.resources(DataVolume.class).inNamespace(ns).withName(volume).get();
            if (pvc == null && dv == null) {
                throw ApiException.invalid("volumes", "Volume introuvable : " + volume + ".");
            }
            if (pvc == null || !ready(dv)) {
                throw new ApiException(409, "VOLUME_NOT_READY",
                        "Le volume " + volume + " est encore en préparation, réessayez dans quelques secondes.");
            }
            claims.put(volume, pvc);
        }
        Map<String, Set<Consumer>> used = consumers(kube, ns);
        for (String volume : volumes) {
            if (used.containsKey(volume)) {
                throw inUse(volume, used.get(volume));
            }
        }
        return claims;
    }

    static ApiException inUse(String volume, Set<Consumer> consumers) {
        Consumer first = consumers.iterator().next();
        return new ApiException(409, "VOLUME_IN_USE", "Le volume " + volume + " est déjà utilisé par "
                + (VM.equals(first.kind()) ? "la machine virtuelle " : "le conteneur ") + first.name()
                + " : détachez-le d'abord.");
    }
}
