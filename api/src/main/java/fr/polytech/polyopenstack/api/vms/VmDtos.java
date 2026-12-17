package fr.polytech.polyopenstack.api.vms;

import fr.polytech.polyopenstack.api.error.QuotaErrors;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.kubevirt.cdi.v1beta1.DataSource;
import io.kubevirt.cdi.v1beta1.DataVolume;
import io.kubevirt.instancetype.v1beta1.VirtualMachineClusterInstancetype;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;
import io.kubevirt.v1.virtualmachineinstancestatus.Interfaces;
import io.kubevirt.v1.virtualmachinespec.DataVolumeTemplates;
import io.kubevirt.v1.virtualmachinestatus.Conditions;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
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
    private static final Set<String> SETTLED_STATES = Set.of("Running", "Stopped");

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

    @Schema(name = "Problem", description = "Why a VM or workload is not running, e.g. a quota refusal of its pod")
    public record Problem(
            @Schema(description = "QUOTA_EXCEEDED, or the Kubernetes reason") String code,
            @Schema(description = "Shown to the user; in French for a quota refusal") String message) {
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
        if (template != null && template.getMetadata() != null
                && template.getMetadata().getAdditionalProperties() != null
                && template.getMetadata().getAdditionalProperties().get("labels") instanceof Map<?, ?> labels) {
            labels.forEach((k, v) -> {
                if (k instanceof String key && key.startsWith(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX)
                        && "true".equals(v)) {
                    groups.add(key.substring(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX.length()));
                }
            });
        }
        groups.sort(null);

        return new VmView(name, namespace, printable, status != null && Boolean.TRUE.equals(status.getReady()),
                spec == null ? null : spec.getRunStrategy(),
                spec == null || spec.getInstancetype() == null ? null : spec.getInstancetype().getName(),
                image, progress, ip, node, externalAddresses(name, ctx), volumes, groups,
                problem(vm, printable, ctx), vm.getMetadata().getCreationTimestamp());
    }

    static List<String> externalAddresses(String workload, Context ctx) {
        List<String> result = new ArrayList<>();
        for (Service svc : ctx.services()) {
            if (svc.getSpec() == null || !"NodePort".equals(svc.getSpec().getType())
                    || svc.getSpec().getSelector() == null
                    || !workload.equals(svc.getSpec().getSelector().get(PolyOpenStack.LABEL_WORKLOAD))) {
                continue;
            }
            for (ServicePort port : svc.getSpec().getPorts()) {
                if (port.getNodePort() != null) {
                    result.add((ctx.nodeAddress() == null ? "" : ctx.nodeAddress()) + ":" + port.getNodePort());
                }
            }
        }
        result.sort(null);
        return result;
    }

    /**
     * Why the VM is not running as asked (docs/adr/0011): a failure condition of the VM (e.g. its
     * virt-launcher pod refused by the quota), an error state, or the latest warning event of the
     * VM, its VMI or its root disk. Nothing once the VM is settled (Running or Stopped as asked).
     */
    static Problem problem(VirtualMachine vm, String printable, Context ctx) {
        String name = vm.getMetadata().getName();
        boolean settled = printable != null && SETTLED_STATES.contains(printable)
                && vm.getStatus() != null && !failure(vm).isPresent();
        if (settled) {
            return null;
        }
        Optional<Conditions> failure = failure(vm);
        if (failure.isPresent()) {
            return fromMessage(failure.get().getReason(), failure.get().getMessage());
        }
        Optional<Event> warning = ctx.events().stream()
                .filter(e -> "Warning".equals(e.getType()) && e.getInvolvedObject() != null
                        && (name.equals(e.getInvolvedObject().getName())
                                || (name + ROOT_DISK_SUFFIX).equals(e.getInvolvedObject().getName())))
                .max(Comparator.comparing(VmDtos::eventTime));
        if (warning.isPresent()) {
            return fromMessage(warning.get().getReason(), warning.get().getMessage());
        }
        if (printable != null && ERROR_STATES.contains(printable)) {
            return new Problem(printable, "La machine virtuelle est en erreur (" + printable + ").");
        }
        return null;
    }

    private static Optional<Conditions> failure(VirtualMachine vm) {
        if (vm.getStatus() == null || vm.getStatus().getConditions() == null) {
            return Optional.empty();
        }
        return vm.getStatus().getConditions().stream()
                .filter(c -> "Failure".equals(c.getType()) && "True".equals(c.getStatus()))
                .findFirst();
    }

    static Problem fromMessage(String reason, String message) {
        var overruns = QuotaErrors.parse(message);
        if (overruns.isPresent()) {
            return new Problem(QuotaErrors.CODE,
                    QuotaErrors.exception(overruns.get(), "kubernetes").getMessage());
        }
        return new Problem(reason == null ? "Error" : reason, message);
    }

    private static String eventTime(Event e) {
        String t = e.getLastTimestamp() != null ? e.getLastTimestamp()
                : e.getEventTime() != null ? e.getEventTime().getTime() : e.getMetadata().getCreationTimestamp();
        return t == null ? "" : t;
    }

    /** {@code 813694976} bytes as {@code 776Mi}, rounded up: for messages. */
    public static String mebibytes(BigDecimal bytes) {
        BigDecimal mi = bytes.divide(BigDecimal.valueOf(1024L * 1024L), 0, java.math.RoundingMode.CEILING);
        return mi.toPlainString() + "Mi";
    }

    public static Quantity millicores(BigDecimal cores) {
        return new Quantity(cores.multiply(BigDecimal.valueOf(1000)).setScale(0, java.math.RoundingMode.CEILING)
                .toPlainString() + "m");
    }
}
