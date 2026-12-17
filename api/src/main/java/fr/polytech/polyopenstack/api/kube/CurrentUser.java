package fr.polytech.polyopenstack.api.kube;

import fr.polytech.polyopenstack.api.auth.AuthenticatedUser;
import fr.polytech.polyopenstack.api.error.ApiException;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.security.UnauthorizedException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import java.util.regex.Pattern;

/**
 * The logged-in account of the current request and its impersonated Kubernetes client. Resources
 * call Kubernetes through {@link #kube()} only: rights and quotas are enforced by Kubernetes.
 */
@RequestScoped
public class CurrentUser {

    private static final Pattern NAMESPACE = Pattern.compile("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$");

    @Inject
    SecurityIdentity identity;

    @Inject
    KubernetesClient serviceAccount;

    private KubernetesClient kube;

    public AuthenticatedUser user() {
        AuthenticatedUser user = identity.getAttribute(AuthenticatedUser.ATTRIBUTE);
        if (user == null) {
            throw new UnauthorizedException();
        }
        return user;
    }

    /** Client impersonating the logged-in account. */
    public KubernetesClient kube() {
        if (kube == null) {
            kube = Impersonation.clientFor(serviceAccount, user());
        }
        return kube;
    }

    /**
     * Namespace of a namespaced request: {@code ?namespace=} when given, else the user's own.
     * The API does not check that the user may use the namespace: Kubernetes refuses with 403
     * (test T3). An admin has no namespace of their own and must name one.
     */
    public String namespace(String requested) {
        if (requested != null && !requested.isEmpty()) {
            if (!NAMESPACE.matcher(requested).matches()) {
                throw ApiException.invalid("namespace", "Nom de namespace invalide.");
            }
            return requested;
        }
        String own = user().namespace();
        if (own == null) {
            throw new ApiException(400, "NAMESPACE_REQUIRED",
                    "Un compte admin n'a pas de namespace : précisez ?namespace=.");
        }
        return own;
    }
}
