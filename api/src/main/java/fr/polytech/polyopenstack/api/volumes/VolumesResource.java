package fr.polytech.polyopenstack.api.volumes;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.api.audit.Audit;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.error.QuotaErrors;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.kube.QuotaPreflight;
import fr.polytech.polyopenstack.api.resources.Names;
import fr.polytech.polyopenstack.api.volumes.VolumeDtos.AttachmentView;
import fr.polytech.polyopenstack.api.volumes.VolumeDtos.VolumeView;
import fr.polytech.polyopenstack.api.volumes.Volumes.Consumer;
import fr.polytech.polyopenstack.api.workloads.WorkloadVolumes;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.kubevirt.cdi.v1beta1.DataVolume;
import io.kubevirt.v1.VirtualMachine;
import io.kubevirt.v1.VirtualMachineInstance;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Volumes (R11; docs/adr/0022): a PVC filled by a blank CDI DataVolume of the same name, so that it
 * holds the disk image KubeVirt needs to hotplug it. PVCs made with kubectl are listed too.
 */
@Path("/volumes")
@Authenticated
@Tag(name = "Volumes")
public class VolumesResource {

    static final Pattern SIZE = Pattern.compile("^[1-9][0-9]{0,8}(Mi|Gi|Ti)$");
    static final BigDecimal MIN_SIZE = QuotaErrors.amount("10Mi");
    static final String BIND_IMMEDIATELY = "cdi.kubevirt.io/storage.bind.immediate.requested";

    @Schema(name = "CreateVolumeRequest")
    public record CreateVolume(
            @Schema(description = "DNS label, at most 40 characters") String name,
            @Schema(description = "In Mi, Gi or Ti, at least 10Mi", examples = "1Gi") String size) {
    }

    @Schema(name = "VolumeTarget")
    public record Target(
            @Schema(description = "vm or workload", enumeration = {Volumes.VM, Volumes.WORKLOAD}) String kind, String name) {
    }

    @Schema(name = "AttachVolumeRequest")
    public record Attach(Target target,
            @Schema(description = "Workloads only: directory in the containers, /mnt/<volume> by default") String mountPath) {
    }

    @Schema(name = "DetachVolumeRequest")
    public record Detach(Target target) {
    }

    @Inject
    CurrentUser current;

    @Inject
    ApiConfig config;

    @GET
    @Operation(summary = "List volumes with their binding state and consumers",
            description = "Read from Kubernetes on every call, as the user (R15). Includes the root disks of the VMs.")
    public List<VolumeView> list(@QueryParam("namespace")
            @Parameter(description = "Defaults to the user's namespace; required for an admin") String namespace) {
        return views(current.kube(), current.namespace(namespace));
    }

    @GET
    @Path("/{name}")
    @Operation(summary = "Volume details")
    public VolumeView get(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        return views(current.kube(), current.namespace(namespace)).stream().filter(v -> v.name().equals(name))
                .findFirst().orElseThrow(VolumesResource::notFound);
    }

    @POST
    @Audit("volume.create")
    @Operation(summary = "Create an empty volume",
            description = "Preparing for a few seconds, while a small pod writes an empty disk in it. The quota is checked "
                    + "first, this pod included: QUOTA_EXCEEDED creates nothing.")
    @APIResponse(responseCode = "201", description = "Created, Preparing",
            content = @Content(schema = @Schema(implementation = VolumeView.class)))
    @APIResponse(responseCode = "409", description = "QUOTA_EXCEEDED or ALREADY_EXISTS")
    public Response create(CreateVolume body, @QueryParam("namespace") String namespace) {
        validate(body);
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        // CDI would adopt an existing PVC of that name instead of failing.
        if (kube.persistentVolumeClaims().inNamespace(ns).withName(body.name()).get() != null) {
            throw new ApiException(409, "ALREADY_EXISTS", "Le volume " + body.name() + " existe déjà.");
        }
        ApiConfig.Volumes volumes = config.volumes();
        Map<String, Quantity> request = new LinkedHashMap<>();
        request.put("persistentvolumeclaims", new Quantity("1"));
        request.put("requests.storage", new Quantity(body.size()));
        request.put("pods", new Quantity("1"));
        request.put("requests.cpu", new Quantity(volumes.importerCpu()));
        request.put("requests.memory", new Quantity(volumes.importerMemory()));
        request.put("limits.memory", new Quantity(volumes.importerMemoryLimit()));
        QuotaPreflight.check(kube, ns, request);

        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(PolyOpenStack.LABEL_MANAGED_BY, PolyOpenStack.MANAGED_BY_VALUE);
        String owner = PolyOpenStack.namespaceOwner(ns);
        if (owner != null) {
            labels.put(PolyOpenStack.LABEL_OWNER, owner);
        }
        // "pvc" rather than "storage": CDI does not enlarge the PVC, the quota counts the size asked.
        DataVolume volume = kube.getKubernetesSerialization().convertValue(Map.of(
                "apiVersion", "cdi.kubevirt.io/v1beta1",
                "kind", "DataVolume",
                "metadata", Map.of("name", body.name(), "namespace", ns, "labels", labels,
                        "annotations", Map.of(BIND_IMMEDIATELY, "true")),
                "spec", Map.of(
                        "source", Map.of("blank", Map.of()),
                        "pvc", Map.of(
                                "storageClassName", volumes.storageClass(),
                                "accessModes", List.of("ReadWriteOnce"),
                                "volumeMode", "Filesystem",
                                "resources", Map.of("requests", Map.of("storage", body.size()))))), DataVolume.class);
        DataVolume created = kube.resource(volume).create();
        return Response.status(201)
                .entity(VolumeDtos.view(null, created, Set.of(), List.of(), List.of(), List.of())).build();
    }

    @DELETE
    @Path("/{name}")
    @Audit("volume.delete")
    @Operation(summary = "Delete a volume and its data")
    @APIResponse(responseCode = "204", description = "Deleted")
    @APIResponse(responseCode = "409", description = "VOLUME_IN_USE: detach it first")
    public Response delete(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        requireName(name);
        PersistentVolumeClaim pvc = kube.persistentVolumeClaims().inNamespace(ns).withName(name).get();
        DataVolume dv = kube.resources(DataVolume.class).inNamespace(ns).withName(name).get();
        if (pvc == null && dv == null) {
            throw notFound();
        }
        Set<Consumer> used = Volumes.consumers(kube, ns).get(name);
        if (used != null) {
            throw Volumes.inUse(name, used);
        }
        // The DataVolume owns its PVC, and would create it again.
        if (dv != null) {
            kube.resource(dv).delete();
        } else {
            kube.resource(pvc).delete();
        }
        return Response.noContent().build();
    }

    @POST
    @Path("/{name}/attach")
    @Audit("volume.attach")
    @Operation(summary = "Attach a volume to a VM or a workload",
            description = "VM: hotplugged without restart if it runs. Deployment: its pods are replaced. Single pod: deleted "
                    + "and created again, since its volumes are immutable. The response says which.")
    @APIResponse(responseCode = "409", description = "VOLUME_IN_USE, VOLUME_NOT_READY, INVALID_STATE or QUOTA_EXCEEDED")
    public AttachmentView attach(@PathParam("name") String name, Attach body, @QueryParam("namespace") String namespace) {
        Target target = requireTarget(body == null ? null : body.target());
        String mountPath = body.mountPath() == null ? WorkloadVolumes.defaultMountPath(name) : body.mountPath();
        if (Volumes.WORKLOAD.equals(target.kind()) && !WorkloadVolumes.validMountPath(mountPath)) {
            throw ApiException.invalid("mountPath", WorkloadVolumes.MOUNT_PATH_MESSAGE);
        }
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        requireExisting(kube, ns, name);
        if (!Names.validVolume(name)) {
            throw ApiException.invalid("name", "Ce nom de volume est trop long pour être attaché.");
        }
        PersistentVolumeClaim pvc = Volumes.requireFree(kube, ns, List.of(name)).get(name);
        return Volumes.VM.equals(target.kind())
                ? VmDisks.attach(kube, ns, target.name(), pvc, config.volumes())
                : WorkloadVolumes.attach(kube, ns, target.name(), pvc, mountPath);
    }

    @POST
    @Path("/{name}/detach")
    @Audit("volume.detach")
    @Operation(summary = "Detach a volume; its data is kept",
            description = "Same effects as attaching. A disk given when the VM was created can only be detached while the VM "
                    + "is stopped.")
    @APIResponse(responseCode = "409", description = "NOT_ATTACHED or INVALID_STATE")
    public AttachmentView detach(@PathParam("name") String name, Detach body, @QueryParam("namespace") String namespace) {
        Target target = requireTarget(body == null ? null : body.target());
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        requireExisting(kube, ns, name);
        return Volumes.VM.equals(target.kind())
                ? VmDisks.detach(kube, ns, target.name(), name)
                : WorkloadVolumes.detach(kube, ns, target.name(), name);
    }

    private static List<VolumeView> views(KubernetesClient kube, String ns) {
        Map<String, PersistentVolumeClaim> claims = new LinkedHashMap<>();
        kube.persistentVolumeClaims().inNamespace(ns).list().getItems().forEach(p -> claims.put(p.getMetadata().getName(), p));
        Map<String, DataVolume> dataVolumes = new LinkedHashMap<>();
        kube.resources(DataVolume.class).inNamespace(ns).list().getItems()
                .forEach(d -> dataVolumes.put(d.getMetadata().getName(), d));
        Set<String> names = new TreeSet<>(claims.keySet());
        names.addAll(dataVolumes.keySet());
        if (names.isEmpty()) {
            return List.of();
        }
        List<VirtualMachine> vms = kube.resources(VirtualMachine.class).inNamespace(ns).list().getItems();
        List<Deployment> deployments = kube.apps().deployments().inNamespace(ns).list().getItems();
        List<Pod> pods = kube.pods().inNamespace(ns).list().getItems();
        List<VirtualMachineInstance> vmis = kube.resources(VirtualMachineInstance.class).inNamespace(ns).list().getItems();
        List<Event> events = kube.v1().events().inNamespace(ns).list().getItems();
        Map<String, Set<Consumer>> consumers = Volumes.consumers(vms, deployments, pods);
        return names.stream().map(n -> VolumeDtos.view(claims.get(n), dataVolumes.get(n),
                consumers.getOrDefault(n, Set.of()), vms, vmis, events)).toList();
    }

    private static void validate(CreateVolume body) {
        if (body == null) {
            throw ApiException.invalid("Corps de requête manquant.");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        if (body.name() == null || !Names.NAME.matcher(body.name()).matches()) {
            fields.put("name", Names.NAME_MESSAGE);
        }
        if (body.size() == null || !SIZE.matcher(body.size()).matches()
                || QuotaErrors.amount(body.size()).compareTo(MIN_SIZE) < 0) {
            fields.put("size", "Taille invalide : en Mi, Gi ou Ti, 10Mi au moins (ex. 1Gi).");
        }
        Names.throwIfInvalid(fields);
    }

    private static Target requireTarget(Target target) {
        if (target == null || target.name() == null
                || !Volumes.VM.equals(target.kind()) && !Volumes.WORKLOAD.equals(target.kind())) {
            throw ApiException.invalid("target", "Cible invalide : {kind: vm ou workload, name}.");
        }
        return target;
    }

    private static void requireName(String name) {
        if (!Names.OBJECT_NAME.matcher(name).matches()) {
            throw notFound();
        }
    }

    private static void requireExisting(KubernetesClient kube, String ns, String name) {
        requireName(name);
        if (kube.persistentVolumeClaims().inNamespace(ns).withName(name).get() == null
                && kube.resources(DataVolume.class).inNamespace(ns).withName(name).get() == null) {
            throw notFound();
        }
    }

    static ApiException notFound() {
        return new ApiException(404, "NOT_FOUND", "Volume introuvable.");
    }

    public static ApiException notAttached(String volume) {
        return new ApiException(409, "NOT_ATTACHED", "Le volume " + volume + " n'est pas attaché à cette cible.");
    }
}
