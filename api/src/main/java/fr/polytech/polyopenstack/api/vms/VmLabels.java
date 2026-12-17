package fr.polytech.polyopenstack.api.vms;

import fr.polytech.polyopenstack.api.resources.Labels;
import fr.polytech.polyopenstack.api.resources.Labels.Effect;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;

/**
 * Changes a label of a VM's pod without restarting it (docs/adr/0023). KubeVirt copies the labels of
 * the template only when the VM starts, so the running instance and its virt-launcher pod, which
 * Cilium reads, are changed as well.
 */
public final class VmLabels {

    /** Label of a virt-launcher pod: UID of its VirtualMachineInstance. */
    private static final String CREATED_BY = "kubevirt.io/created-by";
    private static final PatchContext MERGE = PatchContext.of(PatchType.JSON_MERGE);

    private VmLabels() {
    }

    /** @param value null to remove the label */
    public static Effect set(KubernetesClient kube, String ns, String name, String key, String value) {
        kube.resources(VirtualMachine.class).inNamespace(ns).withName(name).patch(MERGE, Labels.templatePatch(key, value));
        var instance = kube.resources(VirtualMachineInstance.class).inNamespace(ns).withName(name);
        VirtualMachineInstance vmi = instance.get();
        if (!VmDtos.running(vmi)) {
            return Effect.NEXT_START;
        }
        // The instance first: a launcher pod created in between takes its labels from it.
        instance.patch(MERGE, Labels.patch(key, value));
        kube.pods().inNamespace(ns).withLabel(CREATED_BY, vmi.getMetadata().getUid()).list().getItems()
                .forEach(p -> kube.pods().inNamespace(ns).withName(p.getMetadata().getName())
                        .patch(MERGE, Labels.patch(key, value)));
        return Effect.LIVE;
    }
}
