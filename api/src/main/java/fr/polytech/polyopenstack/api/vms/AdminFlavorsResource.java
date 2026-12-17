package fr.polytech.polyopenstack.api.vms;

import fr.polytech.polyopenstack.api.audit.Audit;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.error.QuotaErrors;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.resources.Names;
import fr.polytech.polyopenstack.api.vms.VmDtos.Flavor;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.kubevirt.instancetype.v1beta1.VirtualMachineClusterInstancetype;
import io.kubevirt.instancetype.v1beta1.VirtualMachineClusterInstancetypeSpec;
import io.kubevirt.instancetype.v1beta1.virtualmachineclusterinstancetypespec.Cpu;
import io.kubevirt.instancetype.v1beta1.virtualmachineclusterinstancetypespec.Memory;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Flavor management (R8, docs/adr/0012): the admin creates and deletes the labelled cluster
 * instancetypes, through their impersonated client (ClusterRole polyopenstack-admin). Instancetypes
 * not labelled as flavors (the common ones KubeVirt ships) are neither listed nor deletable here.
 */
@Path("/admin/flavors")
@RolesAllowed("admin")
@Tag(name = "Admin: flavors")
public class AdminFlavorsResource {

    static final Pattern MEMORY = Pattern.compile("^[1-9][0-9]*(Mi|Gi)$");
    static final BigDecimal MIN_MEMORY = BigDecimal.valueOf(128L * 1024 * 1024);
    static final int MAX_CPU = 64;

    @Schema(name = "CreateFlavorRequest")
    public record CreateFlavor(
            @Schema(description = "DNS label") String name,
            String displayName,
            @Schema(description = "Guest vCPUs, 1 to 64") Integer cpu,
            @Schema(description = "Guest memory in Mi or Gi, at least 128Mi") String memory) {
    }

    @Inject
    CurrentUser current;

    @GET
    @Operation(summary = "List flavors")
    public List<Flavor> list() {
        return FlavorsResource.list(current);
    }

    @POST
    @Audit("flavor.create")
    @Operation(summary = "Create a flavor")
    @APIResponse(responseCode = "201", description = "Created", content = @Content(schema = @Schema(implementation = Flavor.class)))
    @APIResponse(responseCode = "409", description = "ALREADY_EXISTS")
    public Response create(CreateFlavor body) {
        validate(body);
        Cpu cpu = new Cpu();
        cpu.setGuest(body.cpu());
        Memory memory = new Memory();
        memory.setGuest(new IntOrString(body.memory()));
        VirtualMachineClusterInstancetypeSpec spec = new VirtualMachineClusterInstancetypeSpec();
        spec.setCpu(cpu);
        spec.setMemory(memory);
        VirtualMachineClusterInstancetype flavor = new VirtualMachineClusterInstancetype();
        ObjectMetaBuilder meta = new ObjectMetaBuilder().withName(body.name())
                .addToLabels(PolyOpenStack.LABEL_MANAGED_BY, PolyOpenStack.MANAGED_BY_VALUE)
                .addToLabels(PolyOpenStack.LABEL_FLAVOR, "true");
        if (body.displayName() != null && !body.displayName().isBlank()) {
            meta.addToAnnotations(PolyOpenStack.ANNOTATION_DISPLAY_NAME, body.displayName().strip());
        }
        flavor.setMetadata(meta.build());
        flavor.setSpec(spec);
        VirtualMachineClusterInstancetype created = current.kube().resource(flavor).create();
        return Response.status(201).entity(Flavor.of(created)).build();
    }

    @DELETE
    @Path("/{name}")
    @Audit("flavor.delete")
    @Operation(summary = "Delete a flavor", description = "VMs already created keep their size.")
    @APIResponse(responseCode = "204", description = "Deleted")
    public Response delete(@PathParam("name") String name) {
        KubernetesClient kube = current.kube();
        VirtualMachineClusterInstancetype flavor = Names.OBJECT_NAME.matcher(name).matches()
                ? kube.resources(VirtualMachineClusterInstancetype.class).withName(name).get() : null;
        if (flavor == null || flavor.getMetadata().getLabels() == null
                || !"true".equals(flavor.getMetadata().getLabels().get(PolyOpenStack.LABEL_FLAVOR))) {
            throw new ApiException(404, "NOT_FOUND", "Gabarit introuvable.");
        }
        kube.resource(flavor).delete();
        return Response.noContent().build();
    }

    static void validate(CreateFlavor body) {
        if (body == null) {
            throw ApiException.invalid("Corps de requête manquant.");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        if (body.name() == null || !Names.REFERENCE.matcher(body.name()).matches()) {
            fields.put("name", "Nom invalide : minuscules, chiffres et tirets.");
        }
        if (body.cpu() == null || body.cpu() < 1 || body.cpu() > MAX_CPU) {
            fields.put("cpu", "Nombre de vCPU entre 1 et " + MAX_CPU + ".");
        }
        if (body.memory() == null || !MEMORY.matcher(body.memory()).matches()
                || QuotaErrors.amount(body.memory()).compareTo(MIN_MEMORY) < 0) {
            fields.put("memory", "Mémoire invalide : en Mi ou Gi, 128Mi au moins (ex. 512Mi, 2Gi).");
        }
        if (!fields.isEmpty()) {
            throw new ApiException(400, "INVALID", "Requête invalide : " + String.join(", ", fields.keySet()) + ".",
                    Map.of("fields", fields));
        }
    }
}
