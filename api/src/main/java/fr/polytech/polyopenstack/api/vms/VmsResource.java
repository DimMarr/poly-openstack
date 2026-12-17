package fr.polytech.polyopenstack.api.vms;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.api.audit.Audit;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.kube.QuotaPreflight;
import fr.polytech.polyopenstack.api.network.SecurityGroups;
import fr.polytech.polyopenstack.api.resources.Amounts;
import fr.polytech.polyopenstack.api.resources.Exposed;
import fr.polytech.polyopenstack.api.resources.Names;
import fr.polytech.polyopenstack.api.vms.VmDtos.Context;
import fr.polytech.polyopenstack.api.vms.VmDtos.VmView;
import fr.polytech.polyopenstack.api.volumes.Volumes;
import fr.polytech.polyopenstack.api.workloads.Workloads;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.kubevirt.cdi.v1beta1.DataSource;
import io.kubevirt.cdi.v1beta1.DataVolume;
import io.kubevirt.instancetype.v1beta1.VirtualMachineClusterInstancetype;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Virtual machines (R8, R10, R14; docs/ARCHITECTURE.md section 11.5). Every call goes through the
 * impersonated client: Kubernetes checks the rights and counts the VM in the quota. Before
 * creating, the API checks that the virt-launcher pod and the root disk fit the quota, since
 * their refusal would be asynchronous (docs/adr/0011).
 */
@Path("/vms")
@Authenticated
@Tag(name = "Virtual machines")
public class VmsResource {

    static final Pattern SSH_KEY = Pattern.compile("^(ssh-ed25519|ssh-rsa|ecdsa-sha2-nistp(256|384|521)"
            + "|sk-ssh-ed25519@openssh\\.com|sk-ecdsa-sha2-nistp256@openssh\\.com) [A-Za-z0-9+/]+={0,3}( [\\x20-\\x7E]*)?$");
    static final String SUBRESOURCES = "/apis/subresources.kubevirt.io/v1/namespaces/%s/virtualmachines/%s/%s";
    static final String CLUSTER_INSTANCETYPE = "VirtualMachineClusterInstancetype";

    @Schema(name = "CreateVmRequest")
    public record CreateVm(
            @Schema(description = "DNS label, at most 40 characters") String name,
            @Schema(description = "Image name, from GET /images") String image,
            @Schema(description = "Flavor name, from GET /flavors") String flavor,
            @Schema(description = "OpenSSH public key, added to the image's default user") String sshPublicKey,
            @Schema(description = "Existing volumes (PVC) to attach as extra disks") List<String> volumes,
            @Schema(description = "Existing security groups to attach") List<String> securityGroups) {
    }

    @Inject
    CurrentUser current;

    @Inject
    ApiConfig config;

    @GET
    @Operation(summary = "List VMs with state, address and node",
            description = "Read from Kubernetes on every call, as the user (R15).")
    public List<VmView> list(@QueryParam("namespace")
            @Parameter(description = "Defaults to the user's namespace; required for an admin") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        List<VirtualMachine> vms = kube.resources(VirtualMachine.class).inNamespace(ns).list().getItems();
        Context ctx = vms.isEmpty() ? Context.empty() : context(kube, ns);
        return vms.stream().map(vm -> VmDtos.view(vm, ctx)).sorted(Comparator.comparing(VmView::name)).toList();
    }

    @GET
    @Path("/{name}")
    @Operation(summary = "VM details: state, IP, node, external addresses, problem")
    public VmView get(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        return VmDtos.view(require(kube, ns, name), context(kube, ns));
    }

    @POST
    @Audit("vm.create")
    @Operation(summary = "Launch a VM from an image, a flavor and an SSH key",
            description = "Clones the image into a root disk, then boots. The quota is checked first, launcher overhead "
                    + "included: QUOTA_EXCEEDED creates nothing.")
    @APIResponse(responseCode = "201", description = "Created; the VM is Provisioning while its disk is cloned",
            content = @Content(schema = @Schema(implementation = VmView.class)))
    @APIResponse(responseCode = "409", description = "QUOTA_EXCEEDED, ALREADY_EXISTS, IMAGE_NOT_READY, VOLUME_NOT_READY or VOLUME_IN_USE")
    public Response create(CreateVm body, @QueryParam("namespace") String namespace) {
        validate(body);
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();

        VirtualMachineClusterInstancetype flavor = kube.resources(VirtualMachineClusterInstancetype.class)
                .withName(body.flavor()).get();
        if (flavor == null || flavor.getMetadata().getLabels() == null
                || !"true".equals(flavor.getMetadata().getLabels().get(PolyOpenStack.LABEL_FLAVOR))) {
            throw ApiException.invalid("flavor", "Gabarit inconnu : " + body.flavor() + ".");
        }
        DataSource image = kube.resources(DataSource.class).inNamespace(PolyOpenStack.IMAGES_NAMESPACE)
                .withName(body.image()).get();
        if (image == null || image.getMetadata().getLabels() == null
                || !"true".equals(image.getMetadata().getLabels().get(PolyOpenStack.LABEL_IMAGE))) {
            throw ApiException.invalid("image", "Image inconnue : " + body.image() + ".");
        }
        if (!VmDtos.Image.of(image).ready()) {
            throw new ApiException(409, "IMAGE_NOT_READY",
                    "L'image " + body.image() + " est encore en cours d'import, réessayez plus tard.");
        }
        requireFreeRootDisk(kube, ns, body.name());
        Volumes.requireFree(kube, ns, Names.distinct(body.volumes()));
        Workloads.requireFreeName(kube, ns, body.name());
        SecurityGroups.requireAttachable(kube, ns, Names.distinct(body.securityGroups()));

        QuotaPreflight.check(kube, ns, request(VmDtos.Flavor.of(flavor)));
        VirtualMachine created = kube.resources(VirtualMachine.class).inNamespace(ns)
                .resource(VmSpecs.virtualMachine(kube, ns, body, Names.distinct(body.volumes()),
                        Names.distinct(body.securityGroups()), config.vms()))
                .create();
        return Response.status(201).entity(VmDtos.view(created, Context.empty())).build();
    }

    @POST
    @Path("/{name}/start")
    @Audit("vm.start")
    @Operation(summary = "Start a stopped VM")
    @APIResponse(responseCode = "204", description = "Requested")
    @APIResponse(responseCode = "409", description = "INVALID_STATE: already running")
    public Response start(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        return action(name, namespace, "start");
    }

    @POST
    @Path("/{name}/stop")
    @Audit("vm.stop")
    @Operation(summary = "Stop a VM (runStrategy Halted)")
    @APIResponse(responseCode = "204", description = "Requested")
    @APIResponse(responseCode = "409", description = "INVALID_STATE: already stopped")
    public Response stop(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        return action(name, namespace, "stop");
    }

    @POST
    @Path("/{name}/restart")
    @Audit("vm.restart")
    @Operation(summary = "Restart a running VM")
    @APIResponse(responseCode = "204", description = "Requested")
    @APIResponse(responseCode = "409", description = "INVALID_STATE: not running")
    public Response restart(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        return action(name, namespace, "restart");
    }

    @DELETE
    @Path("/{name}")
    @Audit("vm.delete")
    @Operation(summary = "Delete a VM and its root disk",
            description = "Its exposures go with it. Attached volumes are kept.")
    @APIResponse(responseCode = "204", description = "Deleted")
    public Response delete(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        kube.resource(require(kube, ns, name)).delete();
        return Response.noContent().build();
    }

    /** KubeVirt subresource {@code start|stop|restart}, called as the user. */
    Response action(String name, String namespace, String verb) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        require(kube, ns, name);
        try {
            kube.raw(String.format(SUBRESOURCES, ns, name, verb), "PUT", Map.of());
        } catch (KubernetesClientException e) {
            if (e.getCode() == 409) {
                throw new ApiException(409, "INVALID_STATE", switch (verb) {
                    case "start" -> "La machine virtuelle est déjà démarrée.";
                    case "stop" -> "La machine virtuelle est déjà arrêtée.";
                    default -> "La machine virtuelle n'est pas démarrée.";
                }, Map.of("source", "kubernetes", "kubernetesMessage", String.valueOf(e.getStatus() == null
                        ? e.getMessage() : e.getStatus().getMessage())));
            }
            throw e;
        }
        return Response.noContent().build();
    }

    public static VirtualMachine require(KubernetesClient kube, String ns, String name) {
        if (!Names.OBJECT_NAME.matcher(name).matches()) {
            throw new ApiException(404, "NOT_FOUND", "Machine virtuelle introuvable.");
        }
        VirtualMachine vm = kube.resources(VirtualMachine.class).inNamespace(ns).withName(name).get();
        if (vm == null) {
            throw new ApiException(404, "NOT_FOUND", "Machine virtuelle introuvable.");
        }
        return vm;
    }

    /**
     * CDI adopts an existing PVC named like the root disk: the VM would boot from that volume
     * instead of the image. If the VM itself exists, Kubernetes answers ALREADY_EXISTS.
     */
    static void requireFreeRootDisk(KubernetesClient kube, String ns, String name) {
        String disk = name + VmDtos.ROOT_DISK_SUFFIX;
        boolean taken = kube.persistentVolumeClaims().inNamespace(ns).withName(disk).get() != null
                || kube.resources(DataVolume.class).inNamespace(ns).withName(disk).get() != null;
        if (taken && kube.resources(VirtualMachine.class).inNamespace(ns).withName(name).get() == null) {
            throw new ApiException(409, "ALREADY_EXISTS", "Le volume " + disk + " existe déjà : il porte le nom du "
                    + "disque racine de la machine virtuelle. Supprimez-le ou choisissez un autre nom.");
        }
    }

    Context context(KubernetesClient kube, String ns) {
        return new Context(
                kube.resources(VirtualMachineInstance.class).inNamespace(ns).list().getItems(),
                kube.resources(DataVolume.class).inNamespace(ns).list().getItems(),
                kube.v1().events().inNamespace(ns).list().getItems(),
                kube.services().inNamespace(ns).list().getItems(),
                Exposed.nodeAddress(config));
    }

    /**
     * What the VM adds to the quota once its disk is cloned and its launcher pod created. The VM
     * count itself is left to Kubernetes, which refuses it synchronously (test T5).
     */
    Map<String, Quantity> request(VmDtos.Flavor flavor) {
        ApiConfig.Vms vms = config.vms();
        BigDecimal vcpus = BigDecimal.valueOf(flavor.cpu());
        BigDecimal guest = Quantity.getAmountInBytes(new Quantity(flavor.memory()))
                .add(Quantity.getAmountInBytes(new Quantity(vms.launcherMemoryPerVcpu())).multiply(vcpus));
        BigDecimal memory = guest.add(Quantity.getAmountInBytes(new Quantity(vms.launcherMemoryOverhead())));
        BigDecimal memoryLimit = guest.add(
                Quantity.getAmountInBytes(new Quantity(vms.launcherMemoryLimitOverhead())));
        // CDI enlarges a Filesystem PVC by its filesystem overhead.
        BigDecimal disk = Quantity.getAmountInBytes(new Quantity(vms.rootDiskSize()))
                .multiply(BigDecimal.ONE.add(vms.filesystemOverhead()));
        BigDecimal cpu = Quantity.getAmountInBytes(new Quantity(vms.launcherCpuPerVcpu()))
                .multiply(vcpus).add(Quantity.getAmountInBytes(new Quantity(vms.launcherCpuOverhead())));
        Map<String, Quantity> request = new LinkedHashMap<>();
        request.put("pods", new Quantity("1"));
        request.put("requests.cpu", Amounts.millicores(cpu));
        request.put("requests.memory", new Quantity(Amounts.mebibytes(memory)));
        // The namespace label auto-memory-limits-ratio=1 makes the compute container's limit equal
        // its request; only the console log sidecar has a higher limit (docs/adr/0021).
        request.put("limits.memory", new Quantity(Amounts.mebibytes(memoryLimit)));
        request.put("requests.storage", new Quantity(Amounts.mebibytes(disk)));
        request.put("persistentvolumeclaims", new Quantity("1"));
        return request;
    }

    static void validate(CreateVm body) {
        if (body == null) {
            throw ApiException.invalid("Corps de requête manquant.");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        if (body.name() == null || !Names.NAME.matcher(body.name()).matches()) {
            fields.put("name", Names.NAME_MESSAGE);
        }
        if (body.image() == null || !Names.REFERENCE.matcher(body.image()).matches()) {
            fields.put("image", "Image manquante ou invalide.");
        }
        if (body.flavor() == null || !Names.OBJECT_NAME.matcher(body.flavor()).matches()) {
            fields.put("flavor", "Gabarit manquant ou invalide.");
        }
        String key = body.sshPublicKey() == null ? "" : body.sshPublicKey().strip();
        if (key.length() > 16384 || !SSH_KEY.matcher(key).matches()) {
            fields.put("sshPublicKey", "Clé SSH publique invalide (format OpenSSH attendu, ex. « ssh-ed25519 AAAA… »).");
        }
        for (String v : body.volumes() == null ? List.<String>of() : body.volumes()) {
            if (!Names.validVolume(v)) {
                fields.put("volumes", "Nom de volume invalide : " + v + ".");
            }
        }
        Names.checkSecurityGroups(body.securityGroups(), fields);
        Names.throwIfInvalid(fields);
    }
}
