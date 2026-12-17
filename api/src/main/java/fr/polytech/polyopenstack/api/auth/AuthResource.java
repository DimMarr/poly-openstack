package fr.polytech.polyopenstack.api.auth;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.api.audit.Audit;
import fr.polytech.polyopenstack.api.audit.AuditFilter;
import fr.polytech.polyopenstack.api.audit.AuditStore;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.kube.PolyUsers;
import fr.polytech.polyopenstack.api.resources.Dtos.Me;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import io.quarkus.security.Authenticated;
import io.smallrye.jwt.build.Jwt;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/** Console sessions (docs/ARCHITECTURE.md section 9.4). */
@Path("/auth")
@Tag(name = "Session")
public class AuthResource {

    public static final String LOGIN_ACTION = "auth.login";
    public static final String INVALID_CREDENTIALS = "INVALID_CREDENTIALS";

    @Schema(name = "LoginRequest")
    public record LoginRequest(String username, String password) {
    }

    @Inject
    ApiConfig config;

    @Inject
    PasswordHasher hasher;

    @Inject
    CredentialStore credentials;

    @Inject
    SessionStore sessions;

    @Inject
    AuditStore audit;

    @Inject
    PolyUsers polyUsers;

    @Inject
    CurrentUser currentUser;

    @POST
    @Path("/login")
    @PermitAll
    @Audit(LOGIN_ACTION)
    @Operation(summary = "Log in", description = "Checks the password and that the PolyUser exists and is not "
            + "suspended, then sets the session cookie (JWT, HttpOnly, Secure, SameSite=Strict, 8 h).")
    @APIResponse(responseCode = "200", description = "Logged in; session cookie set",
            content = @Content(schema = @Schema(implementation = Me.class)))
    @APIResponse(responseCode = "401", description = "INVALID_CREDENTIALS")
    @APIResponse(responseCode = "403", description = "ACCOUNT_SUSPENDED")
    @APIResponse(responseCode = "429", description = "TOO_MANY_ATTEMPTS")
    public Response login(LoginRequest body, @Context ContainerRequestContext request) {
        String name = body == null ? null : body.username();
        String password = body == null ? null : body.password();
        if (name == null || !name.matches(PolyOpenStack.USERNAME_PATTERN) || password == null) {
            hasher.verifyDummy(password);
            throw invalidCredentials();
        }
        request.setProperty(AuditFilter.USERNAME_PROPERTY, name);

        Instant windowStart = Instant.now().minus(config.auth().failedLoginWindow());
        if (audit.count(name, LOGIN_ACTION, INVALID_CREDENTIALS, windowStart) >= config.auth().maxFailedLogins()) {
            throw new ApiException(429, "TOO_MANY_ATTEMPTS",
                    "Trop de tentatives de connexion échouées, réessayez dans quelques minutes.");
        }

        boolean valid = credentials.find(name)
                .filter(CredentialStore.Credential::live)
                .map(c -> hasher.verify(c.passwordHash(), password))
                .orElseGet(() -> hasher.verifyDummy(password));
        if (!valid) {
            throw invalidCredentials();
        }

        // Kubernetes is the source of truth (docs/adr/0003): no PolyUser, no login.
        PolyUser account = polyUsers.get(name);
        if (account == null || account.getMetadata().getDeletionTimestamp() != null) {
            credentials.tombstone(name);
            sessions.revokeAll(name);
            throw invalidCredentials();
        }
        if (account.getSpec().suspended) {
            throw new ApiException(403, "ACCOUNT_SUSPENDED", "Ce compte est suspendu.");
        }

        UUID jti = UUID.randomUUID();
        Instant expiresAt = Instant.now().plus(config.auth().sessionDuration());
        sessions.create(jti, name, expiresAt);
        String token = Jwt.subject(name)
                .upn(name)
                .claim(SessionAugmentor.ROLE_CLAIM, account.getSpec().role.name())
                .claim("jti", jti.toString())
                .issuedAt(Instant.now())
                .expiresAt(expiresAt)
                .sign();
        return Response.ok(Me.of(account))
                .cookie(cookie(token, (int) config.auth().sessionDuration().toSeconds()))
                .build();
    }

    @POST
    @Path("/logout")
    @Authenticated
    @Audit("auth.logout")
    @Operation(summary = "Log out", description = "Revokes the session and clears the cookie.")
    @APIResponse(responseCode = "204", description = "Logged out")
    public Response logout() {
        sessions.revoke(currentUser.user().sessionId());
        return Response.noContent().cookie(cookie("", 0)).build();
    }

    private NewCookie cookie(String value, int maxAge) {
        return new NewCookie.Builder(config.auth().cookieName())
                .value(value)
                .path("/")
                .httpOnly(true)
                .secure(config.auth().cookieSecure())
                .sameSite(NewCookie.SameSite.STRICT)
                .maxAge(maxAge)
                .build();
    }

    private static ApiException invalidCredentials() {
        return new ApiException(401, INVALID_CREDENTIALS, "Identifiant ou mot de passe incorrect.");
    }
}
