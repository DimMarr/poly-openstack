package fr.polytech.polyopenstack.api.volumes;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.kube.QuotaPreflight;
import fr.polytech.polyopenstack.api.vms.VmDtos;
import fr.polytech.polyopenstack.api.vms.VmsResource;
import fr.polytech.polyopenstack.api.volumes.VolumeDtos.AttachmentView;
import fr.polytech.polyopenstack.api.volumes.VolumeDtos.Effect;
import fr.polytech.polyopenstack.api.volumes.Volumes.Consumer;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Attaches a volume to a VM and detaches it (docs/adr/0022). A volume holding a disk image goes
 * through KubeVirt's hotplug subresources, running VM or not. The others, and the disks given when
 * the VM was created, can only change while the VM is stopped.
 */
final class VmDisks {

    private static final String SUBRESOURCE = "/apis/subresources.kubevirt.io/v1/namespaces/%s/virtualmachines/%s/%s";
    private static final String TEMPLATE = "/spec/template/spec";

    private VmDisks() {
    }

    static AttachmentView attach(KubernetesClient kube, String ns, String vmName, PersistentVolumeClaim pvc,
            ApiConfig.Volumes config) {
        VirtualMachine vm = VmsResource.require(kube, ns, vmName);
        String claim = pvc.getMetadata().getName();
        String disk = Volumes.POD_VOLUME_PREFIX + claim;
        boolean running = running(kube, ns, vmName);
        if (Volumes.prepared(pvc)) {
            if (running) {
                Map<String, Quantity> pod = new LinkedHashMap<>();
                pod.put("pods", new Quantity("1"));
                pod.put("requests.cpu", new Quantity(config.hotplugCpu()));
                pod.put("requests.memory", new Quantity(config.hotplugMemory()));
                pod.put("limits.memory", new Quantity(config.hotplugMemoryLimit()));
                QuotaPreflight.check(kube, ns, pod);
            }
            kube.raw(String.format(SUBRESOURCE, ns, vmName, "addvolume"), "PUT", Map.of(
                    "name", disk,
                    "disk", disk(disk),
                    "volumeSource", Map.of("persistentVolumeClaim", Map.of("claimName", claim))));
        } else {
            requireStopped(running, "Le volume " + claim + " ne contient pas de disque préparé par la console : "
                    + "arrêtez la machine virtuelle pour l'attacher.");
            var spec = vm.getSpec().getTemplate().getSpec();
            Map<String, Object> volume = Map.of("name", disk, "persistentVolumeClaim", Map.of("claimName", claim));
            boolean noDisks = spec.getDomain() == null || spec.getDomain().getDevices() == null
                    || spec.getDomain().getDevices().getDisks() == null;
            boolean noVolumes = spec.getVolumes() == null;
            patch(kube, vm, List.of(
                    add(TEMPLATE + "/volumes", noVolumes, volume),
                    add(TEMPLATE + "/domain/devices/disks", noDisks, disk(disk))));
        }
        return new AttachmentView(claim, new Consumer(Volumes.VM, vmName), running ? Effect.HOTPLUG : Effect.NEXT_START,
                running ? "Le disque est ajouté à la machine virtuelle en marche, sans redémarrage. Formatez-le puis "
                        + "montez-le dans la machine virtuelle."
                        : "Le disque sera présent au prochain démarrage de la machine virtuelle.");
    }

    static AttachmentView detach(KubernetesClient kube, String ns, String vmName, String claim) {
        VirtualMachine vm = VmsResource.require(kube, ns, vmName);
        var spec = vm.getSpec() == null || vm.getSpec().getTemplate() == null ? null : vm.getSpec().getTemplate().getSpec();
        boolean running = running(kube, ns, vmName);
        for (int i = 0; spec != null && spec.getVolumes() != null && i < spec.getVolumes().size(); i++) {
            var volume = spec.getVolumes().get(i);
            var pvc = volume.getPersistentVolumeClaim();
            var dv = volume.getDataVolume();
            if (dv != null && claim.equals(dv.getName()) && !Boolean.TRUE.equals(dv.getHotpluggable())) {
                throw new ApiException(409, "INVALID_STATE",
                        "Le disque racine d'une machine virtuelle ne peut pas être détaché.");
            }
            boolean match = pvc != null && claim.equals(pvc.getClaimName()) || dv != null && claim.equals(dv.getName());
            if (!match) {
                continue;
            }
            if (dv != null || Boolean.TRUE.equals(pvc.getHotpluggable())) {
                kube.raw(String.format(SUBRESOURCE, ns, vmName, "removevolume"), "PUT", Map.of("name", volume.getName()));
            } else {
                requireStopped(running, "Ce disque n'a pas été attaché à chaud : arrêtez la machine virtuelle pour le "
                        + "détacher.");
                List<Map<String, Object>> ops = new ArrayList<>(remove(TEMPLATE + "/volumes/" + i, volume.getName()));
                var disks = spec.getDomain() == null || spec.getDomain().getDevices() == null
                        ? null : spec.getDomain().getDevices().getDisks();
                for (int d = 0; disks != null && d < disks.size(); d++) {
                    if (volume.getName().equals(disks.get(d).getName())) {
                        ops.addAll(remove(TEMPLATE + "/domain/devices/disks/" + d, volume.getName()));
                        break;
                    }
                }
                patch(kube, vm, ops);
            }
            return new AttachmentView(claim, new Consumer(Volumes.VM, vmName),
                    running ? Effect.HOTPLUG : Effect.NEXT_START,
                    running ? "Le disque est retiré de la machine virtuelle en marche, sans redémarrage."
                            : "Le disque est retiré de la machine virtuelle arrêtée.");
        }
        throw VolumesResource.notAttached(claim);
    }

    private static boolean running(KubernetesClient kube, String ns, String vm) {
        return VmDtos.running(kube.resources(VirtualMachineInstance.class).inNamespace(ns).withName(vm).get());
    }

    private static void requireStopped(boolean running, String message) {
        if (running) {
            throw new ApiException(409, "INVALID_STATE", message);
        }
    }

    private static Map<String, Object> disk(String name) {
        return Map.of("name", name, "disk", Map.of("bus", "virtio"));
    }

    private static Map<String, Object> add(String path, boolean missing, Map<String, Object> value) {
        return Map.of("op", "add", "path", missing ? path : path + "/-", "value", missing ? List.of(value) : value);
    }

    /** Removes a list item, only if it is still the expected one. */
    private static List<Map<String, Object>> remove(String path, String name) {
        return List.of(Map.of("op", "test", "path", path + "/name", "value", name), Map.of("op", "remove", "path", path));
    }

    private static void patch(KubernetesClient kube, VirtualMachine vm, List<Map<String, Object>> operations) {
        kube.resource(vm).patch(PatchContext.of(PatchType.JSON), kube.getKubernetesSerialization().asJson(operations));
    }
}
