package fr.polytech.polyopenstack.api.auth;

import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec.Role;

/**
 * An account whose session and {@code PolyUser} were checked for the current request by
 * {@link SessionAugmentor}. The only source of the identity the API impersonates.
 *
 * @param account the PolyUser read from Kubernetes during this request
 */
public record AuthenticatedUser(String name, Role role, PolyUser account, java.util.UUID sessionId) {

    /** Attribute of the SecurityIdentity carrying this record. */
    public static final String ATTRIBUTE = "polyopenstack.user";

    public boolean admin() {
        return role == Role.admin;
    }

    /** The tenant namespace; null for an admin. */
    public String namespace() {
        return admin() ? null : PolyOpenStack.userNamespace(name);
    }
}
