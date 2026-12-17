package fr.polytech.polyopenstack.api.error;

import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusCause;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Translates a Kubernetes refusal into the API error format (docs/ARCHITECTURE.md section 11.2).
 * Details carry {@code source: kubernetes} and the Kubernetes message, so a refusal can be told
 * apart from one made by the API (test T3).
 */
public final class KubernetesErrors {

    public static final String SOURCE = "kubernetes";

    private KubernetesErrors() {
    }

    public static ApiException toApi(KubernetesClientException e) {
        Status status = e.getStatus();
        String k8sMessage = status != null && status.getMessage() != null ? status.getMessage() : e.getMessage();
        String reason = status != null ? status.getReason() : null;
        int code = e.getCode();

        if (code == 403) {
            Optional<List<QuotaErrors.Overrun>> overruns = QuotaErrors.parse(k8sMessage);
            if (overruns.isPresent()) {
                return QuotaErrors.exception(overruns.get(), SOURCE);
            }
            return new ApiException(403, "FORBIDDEN", "Action non autorisée.", details(k8sMessage, reason));
        }
        return switch (code) {
            case 404 -> new ApiException(404, "NOT_FOUND", "Ressource introuvable.", details(k8sMessage, reason));
            case 409 -> "AlreadyExists".equals(reason)
                    ? new ApiException(409, "ALREADY_EXISTS", "Une ressource porte déjà ce nom.", details(k8sMessage, reason))
                    : new ApiException(409, "CONFLICT",
                            "La ressource a été modifiée entre-temps, réessayez.", details(k8sMessage, reason));
            case 400, 422 -> invalid(k8sMessage, reason, status);
            case 0 -> new ApiException(503, "KUBERNETES_UNAVAILABLE",
                    "L'API Kubernetes est injoignable, réessayez dans un instant.", Map.of("source", SOURCE));
            default -> new ApiException(502, "KUBERNETES_ERROR",
                    "Erreur inattendue de Kubernetes.", details(k8sMessage, reason));
        };
    }

    private static ApiException invalid(String k8sMessage, String reason, Status status) {
        Map<String, Object> details = details(k8sMessage, reason);
        Map<String, String> fields = new LinkedHashMap<>();
        if (status != null && status.getDetails() != null && status.getDetails().getCauses() != null) {
            for (StatusCause cause : status.getDetails().getCauses()) {
                fields.merge(cause.getField() == null ? "" : cause.getField(), cause.getMessage(),
                        (a, b) -> a + "; " + b);
            }
        }
        if (!fields.isEmpty()) {
            details.put("fields", fields);
        }
        return new ApiException(400, "INVALID", "Requête invalide : " + k8sMessage, details);
    }

    private static Map<String, Object> details(String k8sMessage, String reason) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("source", SOURCE);
        if (reason != null) {
            details.put("reason", reason);
        }
        if (k8sMessage != null) {
            details.put("kubernetesMessage", k8sMessage);
        }
        return details;
    }
}
