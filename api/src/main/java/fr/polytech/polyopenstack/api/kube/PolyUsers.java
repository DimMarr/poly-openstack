package fr.polytech.polyopenstack.api.kube;

import fr.polytech.polyopenstack.model.PolyUser;
import io.fabric8.kubernetes.client.KubernetesClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;

/**
 * Reads of {@code PolyUser} with the API's own ServiceAccount, for the only purposes it is
 * allowed (docs/adr/0004): checking that an account exists before logging it in or impersonating
 * it, and bootstrapping the initial admin. Never cached: every call reads Kubernetes.
 */
@ApplicationScoped
public class PolyUsers {

    @Inject
    KubernetesClient serviceAccount;

    /** The account, or null if it does not exist. */
    public PolyUser get(String name) {
        return serviceAccount.resources(PolyUser.class).withName(name).get();
    }

    public List<PolyUser> list() {
        return serviceAccount.resources(PolyUser.class).list().getItems();
    }
}
