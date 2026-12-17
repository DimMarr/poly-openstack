package fr.polytech.polyopenstack.api.resources;

import fr.polytech.polyopenstack.api.auth.AuthenticatedUser;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.resources.Dtos.Me;
import fr.polytech.polyopenstack.api.resources.Dtos.Quota;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.Secret;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

@Path("/me")
@Authenticated
@Tag(name = "Account")
public class MeResource {

    @Inject
    CurrentUser current;

    @GET
    @Operation(summary = "Profile of the logged-in account")
    public Me me() {
        return Me.of(current.user().account());
    }

    @GET
    @Path("/quota")
    @Operation(summary = "Quota limits and consumption",
            description = "ResourceQuota.status of the namespace, read as the user. An admin may name a tenant "
                    + "namespace; anyone else naming another namespace is refused by Kubernetes.")
    @APIResponse(responseCode = "404", description = "NO_QUOTA: admins have no namespace nor quota")
    public Quota quota(@QueryParam("namespace") @Parameter(description = "Admins only") String namespace) {
        if (namespace == null && current.user().admin()) {
            throw new ApiException(404, "NO_QUOTA", "Un compte admin n'a pas de quota.");
        }
        ResourceQuota quota = current.kube().resourceQuotas()
                .inNamespace(current.namespace(namespace)).withName(PolyOpenStack.QUOTA_NAME).get();
        if (quota == null) {
            throw new ApiException(404, "NO_QUOTA", "Aucun quota pour ce namespace (compte en cours de création ?).");
        }
        return Quota.of(quota);
    }

    @GET
    @Path("/kubeconfig")
    @Produces("application/yaml")
    @Operation(summary = "Download the kubeconfig",
            description = "Certificate in the user's name, with exactly the console's rights (R2). Read through "
                    + "impersonation from the Secret written by the controller.")
    @APIResponse(responseCode = "200", description = "The kubeconfig file")
    @APIResponse(responseCode = "404", description = "KUBECONFIG_NOT_READY")
    public Response kubeconfig() {
        AuthenticatedUser user = current.user();
        String namespace = user.admin() ? PolyOpenStack.SYSTEM_NAMESPACE : PolyOpenStack.userNamespace(user.name());
        String name = user.admin() ? PolyOpenStack.adminKubeconfigSecret(user.name()) : PolyOpenStack.KUBECONFIG_SECRET;
        Secret secret = current.kube().secrets().inNamespace(namespace).withName(name).get();
        String encoded = secret == null || secret.getData() == null ? null : secret.getData().get(PolyOpenStack.KUBECONFIG_KEY);
        if (encoded == null) {
            throw new ApiException(404, "KUBECONFIG_NOT_READY",
                    "Le kubeconfig n'est pas encore prêt, réessayez dans quelques secondes.");
        }
        return Response.ok(new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8))
                .header("Content-Disposition", "attachment; filename=\"" + user.name() + ".kubeconfig\"")
                .header("Cache-Control", "no-store")
                .build();
    }
}
