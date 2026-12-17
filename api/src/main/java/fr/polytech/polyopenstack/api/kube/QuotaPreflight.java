package fr.polytech.polyopenstack.api.kube;

import fr.polytech.polyopenstack.api.error.QuotaErrors;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Quota pre-flight (docs/adr/0011): before creating something whose pods are admitted
 * asynchronously (VM launcher, Deployment replicas), compare the request with
 * {@code ResourceQuota.status} read as the user, and refuse with 409 QUOTA_EXCEEDED without
 * creating anything. Advisory only: Kubernetes stays the enforcer.
 */
public final class QuotaPreflight {

    public static final String SOURCE = "preflight";

    private QuotaPreflight() {
    }

    /**
     * @param kube    the impersonated client
     * @param request quota key (e.g. {@code requests.memory}) to the amount the creation adds
     * @throws fr.polytech.polyopenstack.api.error.ApiException 409 QUOTA_EXCEEDED if it does not fit
     */
    public static void check(KubernetesClient kube, String namespace, Map<String, Quantity> request) {
        ResourceQuota quota = kube.resourceQuotas().inNamespace(namespace).withName(PolyOpenStack.QUOTA_NAME).get();
        if (quota == null || quota.getStatus() == null || quota.getStatus().getHard() == null) {
            return;
        }
        Map<String, Quantity> hard = quota.getStatus().getHard();
        Map<String, Quantity> used = quota.getStatus().getUsed() == null ? Map.of() : quota.getStatus().getUsed();
        List<QuotaErrors.Overrun> overruns = new ArrayList<>();
        request.forEach((key, amount) -> {
            Quantity limit = hard.get(key);
            if (limit == null) {
                return;
            }
            Quantity inUse = used.getOrDefault(key, new Quantity("0"));
            BigDecimal total = Quantity.getAmountInBytes(amount).add(Quantity.getAmountInBytes(inUse));
            if (total.compareTo(Quantity.getAmountInBytes(limit)) > 0) {
                overruns.add(new QuotaErrors.Overrun(key, amount.toString(), inUse.toString(), limit.toString()));
            }
        });
        if (!overruns.isEmpty()) {
            throw QuotaErrors.exception(overruns, SOURCE);
        }
    }
}
