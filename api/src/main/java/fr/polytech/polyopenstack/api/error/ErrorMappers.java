package fr.polytech.polyopenstack.api.error;

import io.fabric8.kubernetes.client.KubernetesClientException;
import io.quarkus.security.AuthenticationFailedException;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.UnauthorizedException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

/** Every error leaves the API as {@code {code, message, details}} (docs/adr/0020). */
public class ErrorMappers {

    private static final Logger LOG = Logger.getLogger(ErrorMappers.class);

    @ServerExceptionMapper
    public Response api(ApiException e) {
        return respond(e);
    }

    @ServerExceptionMapper
    public Response kubernetes(KubernetesClientException e) {
        ApiException api = KubernetesErrors.toApi(e);
        if (api.status() >= 500) {
            LOG.warnf(e, "Kubernetes call failed: %s", e.getMessage());
        }
        return respond(api);
    }

    @ServerExceptionMapper({UnauthorizedException.class, AuthenticationFailedException.class})
    public Response unauthenticated(RuntimeException e) {
        return respond(new ApiException(401, "UNAUTHENTICATED", "Session absente ou expirée, reconnectez-vous."));
    }

    @ServerExceptionMapper
    public Response forbidden(ForbiddenException e) {
        return respond(new ApiException(403, "FORBIDDEN", "Action réservée aux administrateurs.",
                Map.of("source", "api")));
    }

    @ServerExceptionMapper
    public Response web(WebApplicationException e) {
        int status = e.getResponse().getStatus();
        String code = switch (status) {
            case 404 -> "NOT_FOUND";
            case 405 -> "METHOD_NOT_ALLOWED";
            case 415, 406 -> "UNSUPPORTED_MEDIA_TYPE";
            default -> status < 500 ? "INVALID" : "INTERNAL_ERROR";
        };
        String message = status == 404 ? "Ressource introuvable." : "Requête invalide.";
        return respond(new ApiException(status, code, message));
    }

    static Response respond(ApiException e) {
        return Response.status(e.status()).type(MediaType.APPLICATION_JSON).entity(e.body()).build();
    }
}
