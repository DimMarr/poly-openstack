package fr.polytech.polyopenstack.api.error;

import java.util.Map;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

@Schema(name = "Error", description = "Error returned by every endpoint (docs/adr/0020).")
public record ErrorBody(
        @Schema(description = "Stable machine-readable code, e.g. QUOTA_EXCEEDED, FORBIDDEN, NOT_FOUND")
        String code,
        @Schema(description = "Message to show to the user, in French")
        String message,
        @Schema(description = "Structured details; source=kubernetes when Kubernetes refused the request")
        Map<String, Object> details) {
}
