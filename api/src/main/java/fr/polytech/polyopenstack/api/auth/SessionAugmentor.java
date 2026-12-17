package fr.polytech.polyopenstack.api.auth;

import fr.polytech.polyopenstack.api.kube.PolyUsers;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec.Role;
import io.quarkus.security.AuthenticationFailedException;
import io.quarkus.security.identity.AuthenticationRequestContext;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.identity.SecurityIdentityAugmentor;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.smallrye.mutiny.Uni;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.UUID;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * Turns a valid JWT into an {@link AuthenticatedUser}, on every request and without cache
 * (docs/adr/0003, 0004): the session ({@code jti}) must be active, and the {@code PolyUser} named
 * by {@code sub} must exist, not be suspended or being deleted, and still have the role of the
 * token. Otherwise the request is unauthenticated. The role comes from Kubernetes, not the token.
 */
@ApplicationScoped
public class SessionAugmentor implements SecurityIdentityAugmentor {

    public static final String ROLE_CLAIM = "role";

    @Inject
    SessionStore sessions;

    @Inject
    PolyUsers polyUsers;

    @Override
    public Uni<SecurityIdentity> augment(SecurityIdentity identity, AuthenticationRequestContext context) {
        if (identity.isAnonymous() || !(identity.getPrincipal() instanceof JsonWebToken)) {
            return Uni.createFrom().item(identity);
        }
        return context.runBlocking(() -> verify(identity));
    }

    SecurityIdentity verify(SecurityIdentity identity) {
        JsonWebToken jwt = (JsonWebToken) identity.getPrincipal();
        String name = jwt.getSubject();
        String role = jwt.getClaim(ROLE_CLAIM);
        UUID jti;
        try {
            jti = UUID.fromString(jwt.getTokenID());
        } catch (RuntimeException e) {
            throw new AuthenticationFailedException("Malformed session id");
        }
        if (name == null || !name.matches(PolyOpenStack.USERNAME_PATTERN) || role == null) {
            throw new AuthenticationFailedException("Malformed token");
        }
        if (!sessions.isActive(jti, name)) {
            throw new AuthenticationFailedException("Session revoked or expired");
        }
        PolyUser account = polyUsers.get(name);
        if (account == null || account.getSpec() == null
                || account.getMetadata().getDeletionTimestamp() != null
                || account.getSpec().suspended
                || !account.getSpec().role.name().equals(role)) {
            throw new AuthenticationFailedException("Account missing, suspended or changed");
        }
        Role accountRole = account.getSpec().role;
        return QuarkusSecurityIdentity.builder(identity)
                .addRole(accountRole.name())
                .addAttribute(AuthenticatedUser.ATTRIBUTE, new AuthenticatedUser(name, accountRole, account, jti))
                .build();
    }
}
