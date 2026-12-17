package fr.polytech.polyopenstack.api.volumes;

import fr.polytech.polyopenstack.api.resources.Problem;
import fr.polytech.polyopenstack.api.volumes.Volumes.Consumer;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.kubevirt.cdi.v1beta1.DataVolume;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/** Views of volumes returned to the console (never the raw objects, spec 11.1). */
public final class VolumeDtos {

    private static final Set<String> DISK_KINDS = Set.of("DataVolume", "PersistentVolumeClaim");
    private static final Set<String> HOTPLUG_FAILURES = Set.of("FailedCreate", "HotplugFailed");
    /** KubeVirt repeats the event while it retries: an older one is about a previous attachment. */
    private static final Duration HOTPLUG_EVENT_AGE = Duration.ofMinutes(5);

    private VolumeDtos() {
    }

    public enum Status { Preparing, Available, Attaching, InUse, Deleting }

    /** What attaching or detaching does to the target. */
    public enum Effect { HOTPLUG, NEXT_START, ROLLOUT, RECREATED }

    @Schema(name = "Volume")
    public record VolumeView(String name, String namespace, String size, Status status,
            @Schema(description = "Binding state of the PVC: Pending, Bound or Lost; null before the PVC exists") String phase,
            @Schema(description = "VMs and workloads using the volume, stopped ones included") List<Consumer> usedBy,
            Problem problem, String createdAt) {
    }

    @Schema(name = "Attachment")
    public record AttachmentView(String volume, Consumer target,
            @Schema(description = "HOTPLUG: running VM, no restart. NEXT_START: stopped VM. ROLLOUT: the Deployment's pods "
                    + "are replaced. RECREATED: the pod was deleted and created again.") Effect effect,
            @Schema(description = "Says the same to the user, in French") String message) {
    }

    /** @param pvc null until CDI creates it; {@code dv} is null for a PVC made with kubectl */
    static VolumeView view(PersistentVolumeClaim pvc, DataVolume dv, Set<Consumer> consumers, List<VirtualMachine> vms,
            List<VirtualMachineInstance> vmis, List<Event> events) {
        var meta = pvc != null ? pvc.getMetadata() : dv.getMetadata();
        String name = meta.getName();
        String size = null;
        if (pvc != null && pvc.getSpec() != null && pvc.getSpec().getResources() != null
                && pvc.getSpec().getResources().getRequests() != null) {
            size = Objects.toString(pvc.getSpec().getResources().getRequests().get("storage"), null);
        } else if (dv != null && dv.getSpec() != null && dv.getSpec().getPvc() != null
                && dv.getSpec().getPvc().getResources() != null && dv.getSpec().getPvc().getResources().getRequests() != null
                && dv.getSpec().getPvc().getResources().getRequests().get("storage") != null) {
            var storage = dv.getSpec().getPvc().getResources().getRequests().get("storage");
            size = storage.getStrVal() != null ? storage.getStrVal() : String.valueOf(storage.getIntVal());
        }
        String hotplugging = consumers.stream().filter(c -> Volumes.VM.equals(c.kind())).map(Consumer::name)
                .filter(vm -> attaching(name, vm, vms, vmis)).findFirst().orElse(null);
        Status status;
        if (meta.getDeletionTimestamp() != null) {
            status = Status.Deleting;
        } else if (pvc == null || !Volumes.ready(dv)) {
            status = Status.Preparing;
        } else if (hotplugging != null) {
            status = Status.Attaching;
        } else {
            status = consumers.isEmpty() ? Status.Available : Status.InUse;
        }
        Instant created = Problem.instant(meta.getCreationTimestamp());
        Instant recent = Instant.now().minus(HOTPLUG_EVENT_AGE);
        Problem problem = events.stream()
                .filter(e -> "Warning".equals(e.getType()) && e.getInvolvedObject() != null)
                .filter(e -> {
                    String kind = e.getInvolvedObject().getKind();
                    String object = e.getInvolvedObject().getName();
                    return status == Status.Preparing && DISK_KINDS.contains(kind) && name.equals(object)
                            && Problem.diskError(e) && !Problem.eventTime(e).isBefore(created)
                            || status == Status.Attaching && "VirtualMachineInstance".equals(kind)
                            && hotplugging.equals(object) && HOTPLUG_FAILURES.contains(e.getReason())
                            && Problem.eventTime(e).isAfter(recent);
                })
                .max(Comparator.comparing(Problem::eventTime))
                .map(e -> Problem.of(e.getReason(), e.getMessage())).orElse(null);
        return new VolumeView(name, meta.getNamespace(), size, status,
                pvc == null || pvc.getStatus() == null ? null : pvc.getStatus().getPhase(),
                new ArrayList<>(consumers), problem, meta.getCreationTimestamp());
    }

    /** Hotplugged into a running VM whose guest does not have the disk yet. */
    private static boolean attaching(String claim, String vmName, List<VirtualMachine> vms, List<VirtualMachineInstance> vmis) {
        var vmi = vmis.stream().filter(i -> vmName.equals(i.getMetadata().getName())).findFirst().orElse(null);
        var vm = vms.stream().filter(v -> vmName.equals(v.getMetadata().getName())).findFirst().orElse(null);
        if (vmi == null || vm == null || vm.getSpec().getTemplate().getSpec().getVolumes() == null) {
            return false;
        }
        return vm.getSpec().getTemplate().getSpec().getVolumes().stream()
                .filter(v -> v.getPersistentVolumeClaim() != null
                        && claim.equals(v.getPersistentVolumeClaim().getClaimName())
                        && Boolean.TRUE.equals(v.getPersistentVolumeClaim().getHotpluggable()))
                .anyMatch(v -> vmi.getStatus() == null || vmi.getStatus().getVolumeStatus() == null
                        || vmi.getStatus().getVolumeStatus().stream()
                                .noneMatch(s -> v.getName().equals(s.getName()) && "Ready".equals(s.getPhase())));
    }
}
