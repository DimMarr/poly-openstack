package fr.polytech.polyopenstack.api.resources;

import fr.polytech.polyopenstack.api.error.QuotaErrors;
import io.fabric8.kubernetes.api.model.Event;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

@Schema(name = "Problem", description = "Why a VM, workload, pod or volume is not as asked, e.g. a quota refusal of its pod")
public record Problem(
        @Schema(description = "QUOTA_EXCEEDED, or the Kubernetes reason") String code,
        @Schema(description = "Shown to the user; in French for a quota refusal") String message) {

    /** From a Kubernetes condition or event; a quota refusal becomes the French quota message. */
    public static Problem of(String reason, String message) {
        var overruns = QuotaErrors.parse(message);
        if (overruns.isPresent()) {
            return new Problem(QuotaErrors.CODE, QuotaErrors.exception(overruns.get(), "kubernetes").getMessage());
        }
        return new Problem(reason == null ? "Error" : reason, message);
    }

    public static Instant eventTime(Event e) {
        return instant(e.getLastTimestamp() != null ? e.getLastTimestamp()
                : e.getEventTime() != null ? e.getEventTime().getTime() : e.getMetadata().getCreationTimestamp());
    }

    public static Instant instant(String timestamp) {
        return timestamp == null ? Instant.EPOCH : OffsetDateTime.parse(timestamp).toInstant();
    }

    /** CDI reports its normal steps as warnings (e.g. "Clone Complete"): only these are errors. */
    public static boolean diskError(Event e) {
        String reason = String.valueOf(e.getReason());
        return reason.startsWith("Err") || reason.endsWith("Failed") || QuotaErrors.parse(e.getMessage()).isPresent();
    }
}
