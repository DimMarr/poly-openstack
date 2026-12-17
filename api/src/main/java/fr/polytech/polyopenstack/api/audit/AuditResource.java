package fr.polytech.polyopenstack.api.audit;

import fr.polytech.polyopenstack.api.audit.AuditStore.Entry;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Audit log, newest first. Technical data held by the API, not by Kubernetes: the admin role
 * checked here is the one read from the PolyUser for this request.
 */
@Path("/admin/audit")
@RolesAllowed("admin")
@Tag(name = "Admin: audit")
public class AuditResource {

    @Schema(name = "AuditPage")
    public record Page(List<Entry> entries,
            @Schema(description = "Pass as ?before= for the next page; null on the last page") Long next) {
    }

    @Inject
    AuditStore store;

    @GET
    @Operation(summary = "Read the audit log")
    public Page list(@QueryParam("before") @Parameter(description = "Entries with a lower id") Long before,
            @QueryParam("username") String username,
            @QueryParam("limit") @DefaultValue("50") int limit) {
        int size = Math.max(1, Math.min(limit, 200));
        List<Entry> entries = store.page(before, username, size);
        Long next = entries.size() == size ? entries.get(entries.size() - 1).id() : null;
        return new Page(entries, next);
    }
}
