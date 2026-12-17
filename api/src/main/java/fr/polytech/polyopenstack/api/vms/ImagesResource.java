package fr.polytech.polyopenstack.api.vms;

import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.vms.VmDtos.Image;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.kubevirt.cdi.v1beta1.DataSource;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import java.util.Comparator;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Images a VM can be launched from (R8, docs/adr/0012): the DataSources of
 * {@code polyopenstack-images} labelled {@code polyopenstack.polytech.fr/image=true}, read as the
 * user (Role polyopenstack-image-reader).
 */
@Path("/images")
@Authenticated
@Tag(name = "Virtual machines")
public class ImagesResource {

    @Inject
    CurrentUser current;

    @GET
    @Operation(summary = "Images of the catalog",
            description = "ready is false while the image is being imported: a VM cannot be launched from it yet.")
    public List<Image> list() {
        return current.kube().resources(DataSource.class).inNamespace(PolyOpenStack.IMAGES_NAMESPACE)
                .withLabel(PolyOpenStack.LABEL_IMAGE, "true").list().getItems().stream()
                .map(Image::of)
                .sorted(Comparator.comparing(Image::displayName).thenComparing(Image::name))
                .toList();
    }
}
