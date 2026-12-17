package fr.polytech.polyopenstack.api.vms;

import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.vms.VmDtos.Flavor;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.kubevirt.instancetype.v1beta1.VirtualMachineClusterInstancetype;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * VM sizes (R8, docs/adr/0012): only the cluster instancetypes labelled
 * {@code polyopenstack.polytech.fr/flavor=true}, not the common ones KubeVirt ships. Read as the
 * user (ClusterRole polyopenstack-flavor-reader).
 */
@Path("/flavors")
@Authenticated
@Tag(name = "Virtual machines")
public class FlavorsResource {

    @Inject
    CurrentUser current;

    @GET
    @Operation(summary = "Flavors defined by the admin")
    public List<Flavor> list() {
        return list(current);
    }

    static List<Flavor> list(CurrentUser current) {
        return current.kube().resources(VirtualMachineClusterInstancetype.class)
                .withLabel(PolyOpenStack.LABEL_FLAVOR, "true").list().getItems().stream()
                .map(Flavor::of)
                .sorted(Flavor.ORDER)
                .toList();
    }
}
