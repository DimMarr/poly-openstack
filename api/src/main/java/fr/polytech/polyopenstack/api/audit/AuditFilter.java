package fr.polytech.polyopenstack.api.audit;

import fr.polytech.polyopenstack.api.error.ErrorBody;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import java.security.Principal;
import java.util.Set;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.ServerResponseFilter;
import org.jboss.resteasy.reactive.server.SimpleResourceInfo;

/**
 * Writes one {@code audit_log} row per write request (POST, PUT, PATCH, DELETE), successful or
 * not: who, which action ({@link Audit}), on what (path and namespace), and the outcome ("ok" or
 * the error code).
 */
public class AuditFilter {

    /** Request property: the account a request acts as when it is not authenticated yet (login). */
    public static final String USERNAME_PROPERTY = "polyopenstack.audit.username";

    private static final Logger LOG = Logger.getLogger(AuditFilter.class);
    private static final Set<String> WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");

    @Inject
    AuditStore store;

    @ServerResponseFilter
    public void audit(ContainerRequestContext request, ContainerResponseContext response, SimpleResourceInfo resource) {
        if (!WRITES.contains(request.getMethod())) {
            return;
        }
        String username = (String) request.getProperty(USERNAME_PROPERTY);
        if (username == null) {
            username = principal(request);
        }
        if (username == null) {
            // Unauthenticated write refused before reaching any action: nothing to attribute.
            return;
        }
        String action = action(request, resource);
        String target = "/" + request.getUriInfo().getPath().replaceFirst("^/", "");
        String namespace = request.getUriInfo().getQueryParameters().getFirst("namespace");
        if (namespace != null) {
            target += "?namespace=" + namespace;
        }
        String result = AuditStore.OK;
        if (response.getStatus() >= 400) {
            result = response.getEntity() instanceof ErrorBody body ? body.code() : "HTTP_" + response.getStatus();
        }
        try {
            store.record(username, action, target, result);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Could not write audit entry %s %s %s %s", username, action, target, result);
        }
    }

    private static String action(ContainerRequestContext request, SimpleResourceInfo resource) {
        if (resource != null && resource.getResourceClass() != null) {
            try {
                Audit audit = resource.getResourceClass()
                        .getMethod(resource.getMethodName(), resource.parameterTypes())
                        .getAnnotation(Audit.class);
                if (audit != null) {
                    return audit.value();
                }
            } catch (NoSuchMethodException e) {
                // fall through
            }
        }
        return request.getMethod() + " " + request.getUriInfo().getPath();
    }

    private static String principal(ContainerRequestContext request) {
        try {
            Principal p = request.getSecurityContext().getUserPrincipal();
            return p == null || p.getName() == null || p.getName().isEmpty() ? null : p.getName();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
