package fr.polytech.polyopenstack.api.kube;

import fr.polytech.polyopenstack.api.auth.AuthenticatedUser;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.RequestConfig;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import java.util.Map;

/**
 * Builds the client that acts for a user (docs/adr/0004): {@code Impersonate-User:
 * polyopenstack:<name>} and {@code Impersonate-Group} of the account's role. The identity comes
 * only from an {@link AuthenticatedUser}, i.e. the JWT subject whose PolyUser was checked in this
 * request: never from a value sent by the client.
 */
public final class Impersonation {

    private Impersonation() {
    }

    public static RequestConfig requestConfig(KubernetesClient base, AuthenticatedUser user) {
        return new RequestConfigBuilder(base.getConfiguration().getRequestConfig())
                .withImpersonateUsername(PolyOpenStack.kubernetesUser(user.name()))
                .withImpersonateGroups(PolyOpenStack.kubernetesGroup(user.role()))
                .withImpersonateExtras(Map.of())
                .build();
    }

    /**
     * A client sharing the HTTP connections of {@code base}. Not to be closed: closing it would
     * close the shared HTTP client.
     */
    public static KubernetesClient clientFor(KubernetesClient base, AuthenticatedUser user) {
        return base.newClient(requestConfig(base, user)).adapt(KubernetesClient.class);
    }
}
