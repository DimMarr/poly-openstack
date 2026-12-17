package fr.polytech.polyopenstack.api.vms;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.api.audit.Audit;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.kube.QuotaPreflight;
import fr.polytech.polyopenstack.api.vms.VmDtos.Context;
import fr.polytech.polyopenstack.api.vms.VmDtos.VmView;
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
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    /** DNS label short enough for the root disk name {@code <vm>-root}. */
    static final Pattern NAME = Pattern.compile("^[a-z]([-a-z0-9]{0,38}[a-z0-9])?$");
    static final Pattern REFERENCE = Pattern.compile("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$");
    /** Any Kubernetes object name: a DNS subdomain (e.g. u1.medium, or a VM made with kubectl). */
    static final Pattern OBJECT_NAME = Pattern.compile("^[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?$");
    static final Pattern SSH_KEY = Pattern.compile("^(ssh-ed25519|ssh-rsa|ecdsa-sha2-nistp(256|384|521)"
            + "|sk-ssh-ed25519@openssh\\.com|sk-ecdsa-sha2-nistp256@openssh\\.com) [A-Za-z0-9+/]+={0,3}( [\\x20-\\x7E]*)?$");
    static final String SUBRESOURCES = "/apis/subresources.kubevirt.io/v1/namespaces/%s/virtualmachines/%s/%s";
    static final Set<String> FINISHED = Set.of("Succeeded", "Failed");
    static final String CLUSTER_INSTANCETYPE = "VirtualMachineClusterInstancetype";

    @Schema(name = "CreateVmRequest")
    public record CreateVm(
            @Schema(description = "DNS label, at most 40 characters") String name,
            @Schema(description = "Image name, from GET /images") String image,
            @Schema(description = "Flavor name, from GET /flavors") String flavor,
            @Schema(description = "OpenSSH public key, added to the image's default user") String sshPublicKey,
            @Schema(description = "Existing volumes (PVC) to attach as extra disks") List<String> volumes,
            @Schema(description = "Security groups to attach (label sg-<name>)") List<String> securityGroups) {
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
    @APIResponse(responseCode = "409", description = "QUOTA_EXCEEDED, ALREADY_EXISTS, IMAGE_NOT_READY or VOLUME_IN_USE")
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
        requireFreeVolumes(kube, ns, volumes(body));

        QuotaPreflight.check(kube, ns, request(VmDtos.Flavor.of(flavor)));
        VirtualMachine created = kube.resources(VirtualMachine.class).inNamespace(ns)
                .resource(VmSpecs.virtualMachine(kube, ns, body, volumes(body), groups(body), config.vms()))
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
            description = "Attached volumes are kept.")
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

    static VirtualMachine require(KubernetesClient kube, String ns, String name) {
        if (!OBJECT_NAME.matcher(name).matches()) {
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

    /**
     * The volumes exist and nothing uses them: ReadWriteOnce does not stop two pods of the same
     * node from writing to one disk. Stopped VMs count, pods cover running VMs and containers.
     */
    static void requireFreeVolumes(KubernetesClient kube, String ns, List<String> volumes) {
        if (volumes.isEmpty()) {
            return;
        }
        for (String volume : volumes) {
            if (kube.persistentVolumeClaims().inNamespace(ns).withName(volume).get() == null) {
                throw ApiException.invalid("volumes", "Volume introuvable : " + volume + ".");
            }
        }
        Set<String> used = new HashSet<>();
        kube.resources(VirtualMachine.class).inNamespace(ns).list().getItems()
                .forEach(vm -> used.addAll(VmDtos.claims(vm)));
        kube.pods().inNamespace(ns).list().getItems().stream()
                .filter(p -> p.getStatus() == null || !FINISHED.contains(String.valueOf(p.getStatus().getPhase())))
                .filter(p -> p.getSpec() != null && p.getSpec().getVolumes() != null)
                .flatMap(p -> p.getSpec().getVolumes().stream())
                .filter(v -> v.getPersistentVolumeClaim() != null)
                .forEach(v -> used.add(v.getPersistentVolumeClaim().getClaimName()));
        for (String volume : volumes) {
            if (used.contains(volume)) {
                throw new ApiException(409, "VOLUME_IN_USE", "Le volume " + volume
                        + " est déjà utilisé par une autre machine virtuelle ou un conteneur.");
            }
        }
    }

    Context context(KubernetesClient kube, String ns) {
        return new Context(
                kube.resources(VirtualMachineInstance.class).inNamespace(ns).list().getItems(),
                kube.resources(DataVolume.class).inNamespace(ns).list().getItems(),
                kube.v1().events().inNamespace(ns).list().getItems(),
                kube.services().inNamespace(ns).list().getItems(),
                nodeAddress());
    }

    /** Address shown for an exposure: the host of the public API URL (single node, docs/adr/0010). */
    String nodeAddress() {
        try {
            return URI.create(config.kube().publicUrl()).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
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
        request.put("requests.cpu", VmDtos.millicores(cpu));
        request.put("requests.memory", new Quantity(VmDtos.mebibytes(memory)));
        // The namespace label auto-memory-limits-ratio=1 makes the compute container's limit equal
        // its request; only the console log sidecar has a higher limit (docs/adr/0021).
        request.put("limits.memory", new Quantity(VmDtos.mebibytes(memoryLimit)));
        request.put("requests.storage", new Quantity(VmDtos.mebibytes(disk)));
        request.put("persistentvolumeclaims", new Quantity("1"));
        return request;
    }

    static void validate(CreateVm body) {
        if (body == null) {
            throw ApiException.invalid("Corps de requête manquant.");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        if (body.name() == null || !NAME.matcher(body.name()).matches()) {
            fields.put("name", "Nom invalide : minuscules, chiffres et tirets, 40 caractères au plus, "
                    + "commençant par une lettre.");
        }
        if (body.image() == null || !REFERENCE.matcher(body.image()).matches()) {
            fields.put("image", "Image manquante ou invalide.");
        }
        if (body.flavor() == null || !OBJECT_NAME.matcher(body.flavor()).matches()) {
            fields.put("flavor", "Gabarit manquant ou invalide.");
        }
        String key = body.sshPublicKey() == null ? "" : body.sshPublicKey().strip();
        if (key.length() > 16384 || !SSH_KEY.matcher(key).matches()) {
            fields.put("sshPublicKey", "Clé SSH publique invalide (format OpenSSH attendu, ex. « ssh-ed25519 AAAA… »).");
        }
        for (String v : body.volumes() == null ? List.<String>of() : body.volumes()) {
            if (v == null || !REFERENCE.matcher(v).matches() || v.length() > 58) {
                fields.put("volumes", "Nom de volume invalide : " + v + ".");
            }
        }
        for (String g : body.securityGroups() == null ? List.<String>of() : body.securityGroups()) {
            if (g == null || !REFERENCE.matcher(g).matches() || g.length() > 30) {
                fields.put("securityGroups", "Nom de groupe de sécurité invalide : " + g + ".");
            }
        }
        if (!fields.isEmpty()) {
            throw new ApiException(400, "INVALID", "Requête invalide : " + String.join(", ", fields.keySet()) + ".",
                    Map.of("fields", fields));
        }
    }

    static List<String> volumes(CreateVm body) {
        return body.volumes() == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(body.volumes()));
    }

    static List<String> groups(CreateVm body) {
        return body.securityGroups() == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(body.securityGroups()));
    }
}
