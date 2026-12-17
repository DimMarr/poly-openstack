package fr.polytech.polyopenstack.api.resources;

import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.resources.Dtos.PodView;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import java.util.Comparator;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

@Path("/pods")
@Authenticated
@Tag(name = "Containers")
public class PodsResource {

    @Inject
    CurrentUser current;

    @GET
    @Operation(summary = "Pods with state, address and node",
            description = "Read from Kubernetes on every call, as the user (R15). Includes the virt-launcher pods of "
                    + "the VMs.")
    public List<PodView> list(@QueryParam("namespace")
            @Parameter(description = "Defaults to the user's namespace; required for an admin") String namespace) {
        return current.kube().pods().inNamespace(current.namespace(namespace)).list().getItems().stream()
                .map(PodView::of)
                .sorted(Comparator.comparing(PodView::name))
                .toList();
    }
}
