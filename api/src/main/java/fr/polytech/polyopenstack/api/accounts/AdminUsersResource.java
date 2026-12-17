package fr.polytech.polyopenstack.api.accounts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.polytech.polyopenstack.api.audit.Audit;
import fr.polytech.polyopenstack.api.auth.CredentialStore;
import fr.polytech.polyopenstack.api.auth.PasswordHasher;
import fr.polytech.polyopenstack.api.auth.SessionStore;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.resources.Dtos.QuotaSpec;
import fr.polytech.polyopenstack.api.resources.Dtos.UserView;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

/**
 * Account management (R1). Every PolyUser read and write goes through the admin's impersonated
 * client: Kubernetes checks that the caller is an admin (ClusterRole polyopenstack-admin) and
 * validates the spec (CRD schema). The database only receives the password hash.
 */
@Path("/admin/users")
@RolesAllowed("admin")
@Tag(name = "Admin: accounts")
public class AdminUsersResource {

    private static final Logger LOG = Logger.getLogger(AdminUsersResource.class);
    private static final Set<String> PATCHABLE = Set.of("displayName", "role", "suspended", "quota", "password");

    @Schema(name = "CreateUserRequest")
    public record CreateUser(String name, String displayName,
            @Schema(defaultValue = "user") PolyUserSpec.Role role, String password, QuotaSpec quota) {
    }

    @Schema(name = "UpdateUserRequest", description = "JSON merge patch: only the fields present change; "
            + "a quota field set to null goes back to the installation default.")
    public record UpdateUser(String displayName, PolyUserSpec.Role role, Boolean suspended, QuotaSpec quota,
            @Schema(description = "New password; ends every session of the account") String password) {
    }

    @Inject
    CurrentUser current;

    @Inject
    AccountNames names;

    @Inject
    CredentialStore credentials;

    @Inject
    SessionStore sessions;

    @Inject
    PasswordHasher hasher;

    @Inject
    ObjectMapper json;

    @GET
    @Operation(summary = "List accounts")
    public List<UserView> list() {
        Set<String> withPassword = credentials.liveUsernames();
        return current.kube().resources(PolyUser.class).list().getItems().stream()
                .map(u -> UserView.of(u, withPassword.contains(u.getMetadata().getName())))
                .sorted(Comparator.comparing(UserView::name))
                .toList();
    }

    @GET
    @Path("/{name}")
    @Operation(summary = "Get an account")
    public UserView get(@PathParam("name") String name) {
        return view(require(name));
    }

    @POST
    @Audit("user.create")
    @Operation(summary = "Create an account",
            description = "Creates the PolyUser (the controller then creates namespace, quota, rights, network policies "
                    + "and kubeconfig) and stores the password hash. A name deleted less than 90 days ago is refused.")
    @APIResponse(responseCode = "201", description = "Created",
            content = @Content(schema = @Schema(implementation = UserView.class)))
    @APIResponse(responseCode = "409", description = "ALREADY_EXISTS or NAME_RECENTLY_DELETED")
    public Response create(CreateUser body) {
        if (body == null) {
            throw ApiException.invalid("Corps de requête manquant.");
        }
        names.requireValidName(body.name());
        names.requireValidPassword(body.password());
        KubernetesClient kube = current.kube();
        if (kube.resources(PolyUser.class).withName(body.name()).get() != null) {
            throw new ApiException(409, "ALREADY_EXISTS", "Un compte porte déjà ce nom.");
        }
        names.requireReusable(body.name());

        PolyUserSpec spec = new PolyUserSpec();
        spec.displayName = body.displayName();
        spec.role = body.role() == null ? PolyUserSpec.Role.user : body.role();
        spec.quota = body.quota() == null ? null : body.quota().toModel();
        PolyUser user = new PolyUser();
        user.setMetadata(new ObjectMetaBuilder().withName(body.name())
                .addToLabels(PolyOpenStack.LABEL_MANAGED_BY, PolyOpenStack.MANAGED_BY_VALUE).build());
        user.setSpec(spec);
        PolyUser created = kube.resource(user).create();
        try {
            credentials.create(body.name(), hasher.hash(body.password()));
        } catch (RuntimeException e) {
            LOG.errorf(e, "Password of %s not stored: deleting the new account", body.name());
            kube.resource(created).delete();
            throw e;
        }
        return Response.status(201).entity(UserView.of(created, true)).build();
    }

    @PATCH
    @Path("/{name}")
    @Audit("user.update")
    @Operation(summary = "Change quota, role, suspension, display name or password")
    @RequestBody(content = @Content(schema = @Schema(implementation = UpdateUser.class)))
    public UserView update(@PathParam("name") String name, JsonNode body) {
        if (!(body instanceof ObjectNode patch)) {
            throw ApiException.invalid("Le corps doit être un objet JSON.");
        }
        patch.fieldNames().forEachRemaining(f -> {
            if (!PATCHABLE.contains(f)) {
                throw ApiException.invalid(f, "Champ inconnu ou non modifiable : " + f);
            }
        });
        String password = null;
        if (patch.has("password")) {
            password = patch.get("password").isTextual() ? patch.get("password").asText() : null;
            names.requireValidPassword(password);
            patch.remove("password");
        }
        boolean demoted = patch.has("role") && !"admin".equals(patch.get("role").asText());
        boolean suspended = patch.path("suspended").asBoolean(false);
        if (name.equals(current.user().name()) && (demoted || suspended)) {
            throw selfLockout();
        }

        KubernetesClient kube = current.kube();
        PolyUser before = require(name);
        PolyUser after = before;
        if (!patch.isEmpty()) {
            ObjectNode merge = json.createObjectNode();
            merge.set("spec", patch);
            after = kube.resources(PolyUser.class).withName(name)
                    .patch(PatchContext.of(PatchType.JSON_MERGE), merge.toString());
        }
        if (password != null && !credentials.setPassword(name, hasher.hash(password))) {
            throw names.recentlyDeleted(name);
        }
        boolean roleChanged = before.getSpec().role != after.getSpec().role;
        if (password != null || after.getSpec().suspended || roleChanged) {
            sessions.revokeAll(name);
        }
        return view(after);
    }

    @DELETE
    @Path("/{name}")
    @Audit("user.delete")
    @Operation(summary = "Delete an account",
            description = "Deletes the PolyUser and everything it owns. The name stays reserved for 90 days.")
    @APIResponse(responseCode = "204", description = "Deleted")
    public Response delete(@PathParam("name") String name) {
        if (name.equals(current.user().name())) {
            throw selfLockout();
        }
        PolyUser user = require(name);
        current.kube().resource(user).delete();
        credentials.tombstone(name);
        sessions.revokeAll(name);
        return Response.noContent().build();
    }

    private PolyUser require(String name) {
        names.requireValidName(name);
        PolyUser user = current.kube().resources(PolyUser.class).withName(name).get();
        if (user == null) {
            throw new ApiException(404, "NOT_FOUND", "Compte introuvable : " + name, Map.of("name", name));
        }
        return user;
    }

    private UserView view(PolyUser user) {
        return UserView.of(user, credentials.find(user.getMetadata().getName())
                .filter(CredentialStore.Credential::live).isPresent());
    }

    private static ApiException selfLockout() {
        return new ApiException(409, "SELF_LOCKOUT",
                "Vous ne pouvez ni supprimer ni suspendre votre propre compte, ni vous retirer le rôle admin.");
    }
}
