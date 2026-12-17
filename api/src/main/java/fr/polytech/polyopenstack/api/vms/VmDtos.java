package fr.polytech.polyopenstack.api.vms;

import fr.polytech.polyopenstack.api.error.QuotaErrors;
import fr.polytech.polyopenstack.api.resources.Exposed;
import fr.polytech.polyopenstack.api.resources.Problem;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.Service;
import io.kubevirt.cdi.v1beta1.DataSource;
import io.kubevirt.cdi.v1beta1.DataVolume;
import io.kubevirt.instancetype.v1beta1.VirtualMachineClusterInstancetype;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;
import io.kubevirt.v1.virtualmachineinstancestatus.Interfaces;
import io.kubevirt.v1.virtualmachinespec.DataVolumeTemplates;
import io.kubevirt.v1.virtualmachinestatus.Conditions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/** Views of flavors, images and VMs returned to the console (never the raw objects, spec 11.1). */
public final class VmDtos {

    /** Suffix of the root disk DataVolume cloned for each VM. */
    public static final String ROOT_DISK_SUFFIX = "-root";

    /** printableStatus values of a VM that is not where it should be (KubeVirt v1.10). */
    private static final Set<String> ERROR_STATES = Set.of("CrashLoopBackOff", "ErrorUnschedulable",
            "ErrImagePull", "ImagePullBackOff", "ErrorPvcNotFound", "ErrorDataVolumeNotFound", "DataVolumeError",
            "Unknown");
    private static final Set<String> SETTLED_STATES = Set.of("Running", "Stopped", "Stopping", "Terminating");
    private static final Set<String> FINAL_PHASES = Set.of("Succeeded", "Failed");
    private static final Set<String> VM_KINDS = Set.of("VirtualMachine", "VirtualMachineInstance");
    private static final Set<String> DISK_KINDS = Set.of("DataVolume", "PersistentVolumeClaim");

    private VmDtos() {
    }

    @Schema(name = "Flavor")
    public record Flavor(String name, String displayName,
            @Schema(description = "Guest vCPUs") int cpu,
            @Schema(description = "Guest memory, e.g. 1Gi") String memory) {

        static final Comparator<Flavor> ORDER = Comparator.comparingInt(Flavor::cpu)
                .thenComparing(f -> QuotaErrors.amount(f.memory() == null ? "0" : f.memory()))
                .thenComparing(Flavor::name);

        public static Flavor of(VirtualMachineClusterInstancetype it) {
            var spec = it.getSpec();
            Integer cpu = spec == null || spec.getCpu() == null ? null : spec.getCpu().getGuest();
            IntOrString memory = spec == null || spec.getMemory() == null ? null : spec.getMemory().getGuest();
            Map<String, String> annotations = it.getMetadata().getAnnotations() == null
                    ? Map.of() : it.getMetadata().getAnnotations();
            return new Flavor(it.getMetadata().getName(),
                    annotations.getOrDefault(PolyOpenStack.ANNOTATION_DISPLAY_NAME, it.getMetadata().getName()),
                    cpu == null ? 0 : cpu, memory == null ? null : quantity(memory));
        }

        static String quantity(IntOrString value) {
            return value.getStrVal() != null ? value.getStrVal() : String.valueOf(value.getIntVal());
        }
    }

    @Schema(name = "Image")
    public record Image(String name, String displayName,
            @Schema(description = "Login of the cloud-init default user, for SSH") String defaultUser,
            @Schema(description = "False while the image is being imported") boolean ready) {

        public static Image of(DataSource ds) {
            Map<String, String> annotations = ds.getMetadata().getAnnotations() == null
                    ? Map.of() : ds.getMetadata().getAnnotations();
            boolean ready = ds.getStatus() != null && ds.getStatus().getConditions() != null
                    && ds.getStatus().getConditions().stream()
                            .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
            return new Image(ds.getMetadata().getName(),
                    annotations.getOrDefault(PolyOpenStack.ANNOTATION_DISPLAY_NAME, ds.getMetadata().getName()),
                    annotations.get(PolyOpenStack.ANNOTATION_DEFAULT_USER), ready);
        }
    }

    @Schema(name = "VirtualMachine")
    public record VmView(String name, String namespace,
            @Schema(description = "KubeVirt printableStatus: Provisioning, Starting, Running, Stopping, Stopped, "
                    + "ErrorUnschedulable…") String status,
            boolean ready,
            @Schema(description = "Always (started) or Halted (stopped)") String runStrategy,
            String flavor, String image,
            @Schema(description = "Import of the root disk, e.g. 45.0%, while provisioning") String diskProgress,
            String ip, String node,
            @Schema(description = "<node address>:<nodePort> of each exposure of the VM") List<String> externalAddresses,
            List<String> volumes, List<String> securityGroups,
            Problem problem, String createdAt) {
    }

    /** Everything a VM view is built from, each read once per request. */
    public record Context(List<VirtualMachineInstance> vmis, List<DataVolume> dataVolumes, List<Event> events,
            List<Service> services, String nodeAddress) {

        static Context empty() {
            return new Context(List.of(), List.of(), List.of(), List.of(), null);
        }
    }

    public static VmView view(VirtualMachine vm, Context ctx) {
        String name = vm.getMetadata().getName();
        String namespace = vm.getMetadata().getNamespace();
        var spec = vm.getSpec();
        var status = vm.getStatus();
        Optional<VirtualMachineInstance> vmi = ctx.vmis().stream()
                .filter(i -> name.equals(i.getMetadata().getName())).findFirst();
        var vmiStatus = vmi.map(VirtualMachineInstance::getStatus);
        String ip = vmiStatus.map(s -> s.getInterfaces()).filter(l -> !l.isEmpty())
                .map(l -> l.get(0)).map(Interfaces::getIpAddress).orElse(null);
        String node = vmiStatus.map(s -> s.getNodeName()).orElse(null);
        String printable = status == null ? null : status.getPrintableStatus();

        String image = null;
        if (spec != null && spec.getDataVolumeTemplates() != null) {
            image = spec.getDataVolumeTemplates().stream()
                    .filter(t -> t.getMetadata() != null && t.getMetadata().getAdditionalProperties() != null
                            && (name + ROOT_DISK_SUFFIX).equals(t.getMetadata().getAdditionalProperties().get("name")))
                    .map(DataVolumeTemplates::getSpec).filter(Objects::nonNull)
                    .map(s -> s.getSourceRef() == null ? null : s.getSourceRef().getName())
                    .filter(Objects::nonNull).findFirst().orElse(null);
        }
        String progress = ctx.dataVolumes().stream()
                .filter(dv -> (name + ROOT_DISK_SUFFIX).equals(dv.getMetadata().getName()))
                .map(DataVolume::getStatus).filter(Objects::nonNull)
                .filter(s -> !"Succeeded".equals(s.getPhase()))
                .map(s -> s.getProgress()).filter(Objects::nonNull).findFirst().orElse(null);

        List<String> volumes = new ArrayList<>();
        List<String> groups = new ArrayList<>();
        var template = spec == null ? null : spec.getTemplate();
        if (template != null && template.getSpec() != null && template.getSpec().getVolumes() != null) {
            template.getSpec().getVolumes().stream()
                    .filter(v -> v.getPersistentVolumeClaim() != null)
                    .forEach(v -> volumes.add(v.getPersistentVolumeClaim().getClaimName()));
        }
        templateLabels(vm).forEach((key, v) -> {
            if (key.startsWith(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX) && "true".equals(v)) {
                groups.add(key.substring(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX.length()));
            }
        });
        groups.sort(null);

        return new VmView(name, namespace, printable, status != null && Boolean.TRUE.equals(status.getReady()),
                spec == null ? null : spec.getRunStrategy(),
                spec == null || spec.getInstancetype() == null ? null : spec.getInstancetype().getName(),
                image, progress, ip, node, Exposed.addresses(name, ctx.services(), ctx.nodeAddress()), volumes, groups,
                problem(vm, printable, ctx), vm.getMetadata().getCreationTimestamp());
    }

    /**
     * Why the VM is not running as asked (docs/adr/0011): a failure condition of the VM (e.g. its
     * virt-launcher pod refused by the quota), an error state, or the latest relevant warning event
     * of this start ({@link #relevant}). Nothing once the VM is settled (Running or Stopped as asked)
     * or on its way down.
     */
    static Problem problem(VirtualMachine vm, String printable, Context ctx) {
        boolean settled = printable != null && SETTLED_STATES.contains(printable)
                && vm.getStatus() != null && !failure(vm).isPresent();
        if (settled) {
            return null;
        }
        Optional<Conditions> failure = failure(vm);
        if (failure.isPresent()) {
            return Problem.of(failure.get().getReason(), failure.get().getMessage());
        }
        Optional<Event> warning = ctx.events().stream()
                .filter(e -> relevant(e, vm, ctx))
                .max(Comparator.comparing(Problem::eventTime));
        if (warning.isPresent()) {
            return Problem.of(warning.get().getReason(), warning.get().getMessage());
        }
        if (printable != null && ERROR_STATES.contains(printable)) {
            return new Problem(printable, "La machine virtuelle est en erreur (" + printable + ").");
        }
        return null;
    }

    /**
     * A warning about the current start of this VM. Events outlive their object (about an hour), so
     * those older than the VM, or than its current VMI, belong to a deleted VM of the same name or
     * to a previous start. CDI also reports normal clone steps as warnings (NoPopulator,
     * UploadTargetInUse, "Clone Complete"): root disk events count only if they are errors, and
     * only until the disk is ready.
     */
    private static boolean relevant(Event e, VirtualMachine vm, Context ctx) {
        if (!"Warning".equals(e.getType()) || e.getInvolvedObject() == null) {
            return false;
        }
        String name = vm.getMetadata().getName();
        String kind = String.valueOf(e.getInvolvedObject().getKind());
        Instant created = Problem.instant(vm.getMetadata().getCreationTimestamp());
        if (VM_KINDS.contains(kind) && name.equals(e.getInvolvedObject().getName())) {
            Instant started = ctx.vmis().stream().filter(i -> name.equals(i.getMetadata().getName())).findFirst()
                    .map(i -> Problem.instant(i.getMetadata().getCreationTimestamp())).orElse(created);
            return !Problem.eventTime(e).isBefore(started.isAfter(created) ? started : created);
        }
        String disk = name + ROOT_DISK_SUFFIX;
        if (DISK_KINDS.contains(kind) && disk.equals(e.getInvolvedObject().getName())) {
            boolean cloned = ctx.dataVolumes().stream().anyMatch(dv -> disk.equals(dv.getMetadata().getName())
                    && dv.getStatus() != null && "Succeeded".equals(dv.getStatus().getPhase()));
            return !cloned && Problem.diskError(e) && !Problem.eventTime(e).isBefore(created);
        }
        return false;
    }

    private static Optional<Conditions> failure(VirtualMachine vm) {
        if (vm.getStatus() == null || vm.getStatus().getConditions() == null) {
            return Optional.empty();
        }
        return vm.getStatus().getConditions().stream()
                .filter(c -> "Failure".equals(c.getType()) && "True".equals(c.getStatus()))
                .findFirst();
    }

    /**
     * Whether a VM runs, given its instance or null. A finished instance outlives the stop for a
     * moment, while the VM is already Stopped.
     */
    public static boolean running(VirtualMachineInstance vmi) {
        return vmi != null && (vmi.getStatus() == null || !FINAL_PHASES.contains(String.valueOf(vmi.getStatus().getPhase())));
    }

    /** Labels the VM gives its pod. */
    public static Map<String, String> templateLabels(VirtualMachine vm) {
        var template = vm.getSpec() == null ? null : vm.getSpec().getTemplate();
        Map<String, String> result = new LinkedHashMap<>();
        if (template != null && template.getMetadata() != null && template.getMetadata().getAdditionalProperties() != null
                && template.getMetadata().getAdditionalProperties().get("labels") instanceof Map<?, ?> labels) {
            labels.forEach((k, v) -> result.put(String.valueOf(k), v == null ? null : v.toString()));
        }
        return result;
    }

    /** PVCs a VM uses, its DataVolumes included (a DataVolume and its PVC share their name). */
    public static List<String> claims(VirtualMachine vm) {
        var template = vm.getSpec() == null ? null : vm.getSpec().getTemplate();
        if (template == null || template.getSpec() == null || template.getSpec().getVolumes() == null) {
            return List.of();
        }
        List<String> claims = new ArrayList<>();
        template.getSpec().getVolumes().forEach(v -> {
            if (v.getPersistentVolumeClaim() != null) {
                claims.add(v.getPersistentVolumeClaim().getClaimName());
            }
            if (v.getDataVolume() != null) {
                claims.add(v.getDataVolume().getName());
            }
        });
        return claims;
    }
}
