package fr.polytech.polyopenstack.api.error;

import io.fabric8.kubernetes.api.model.Quantity;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clear quota messages (R3, docs/adr/0011): "Quota dépassé : mémoire demandé 2Gi, utilisé 1Gi,
 * limite 2Gi". Built from a Kubernetes refusal or from the API's own pre-flight check.
 */
public final class QuotaErrors {

    public static final String CODE = "QUOTA_EXCEEDED";

    /**
     * Kubernetes ResourceQuota admission message, for instance
     * {@code exceeded quota: polyopenstack-quota, requested: pods=1,requests.memory=600Mi,
     * used: pods=3,requests.memory=1600Mi, limited: pods=10,requests.memory=2Gi}.
     */
    private static final Pattern EXCEEDED = Pattern.compile(
            "exceeded quota: ([^,\\s]+), requested: (\\S+), used: (\\S+), limited: (\\S+)");

    /** Names shown to the user for the quota keys written by the controller (spec 8.2). */
    private static final Map<String, String> LABELS = Map.of(
            "count/virtualmachines.kubevirt.io", "machines virtuelles",
            "pods", "pods",
            "requests.cpu", "CPU",
            "requests.memory", "mémoire",
            "limits.memory", "mémoire (limite)",
            "requests.storage", "stockage",
            "persistentvolumeclaims", "volumes",
            "services.nodeports", "ports NodePort",
            "services.loadbalancers", "services LoadBalancer");

    public record Overrun(String resource, String requested, String used, String limit) {

        String sentence() {
            return label(resource) + " demandé " + requested + ", utilisé " + used + ", limite " + limit;
        }

        Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("resource", resource);
            m.put("label", label(resource));
            m.put("requested", requested);
            m.put("used", used);
            m.put("limit", limit);
            return m;
        }
    }

    private QuotaErrors() {
    }

    public static String label(String resource) {
        return LABELS.getOrDefault(resource, resource);
    }

    /** The resources over their limit in a Kubernetes "exceeded quota" message, if it is one. */
    public static Optional<List<Overrun>> parse(String message) {
        if (message == null) {
            return Optional.empty();
        }
        Matcher m = EXCEEDED.matcher(message);
        if (!m.find()) {
            return Optional.empty();
        }
        Map<String, String> requested = pairs(m.group(2));
        Map<String, String> used = pairs(m.group(3));
        Map<String, String> limited = pairs(m.group(4));
        List<Overrun> all = new ArrayList<>();
        List<Overrun> over = new ArrayList<>();
        for (Map.Entry<String, String> e : requested.entrySet()) {
            String key = e.getKey();
            Overrun o = new Overrun(key, e.getValue(), used.getOrDefault(key, "0"),
                    limited.getOrDefault(key, "?"));
            all.add(o);
            if (limited.containsKey(key) && exceeds(e.getValue(), o.used(), o.limit())) {
                over.add(o);
            }
        }
        // Kubernetes lists only the exceeded resources; keep them all if the arithmetic disagrees.
        return Optional.of(over.isEmpty() ? all : over);
    }

    public static ApiException exception(List<Overrun> overruns, String source) {
        StringBuilder message = new StringBuilder("Quota dépassé : ");
        List<Map<String, Object>> resources = new ArrayList<>();
        for (int i = 0; i < overruns.size(); i++) {
            message.append(i == 0 ? "" : " ; ").append(overruns.get(i).sentence());
            resources.add(overruns.get(i).asMap());
        }
        return new ApiException(409, CODE, message.toString(),
                Map.of("source", source, "resources", resources));
    }

    static boolean exceeds(String requested, String used, String limit) {
        try {
            BigDecimal total = amount(requested).add(amount(used));
            return total.compareTo(amount(limit)) > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static BigDecimal amount(String quantity) {
        return Quantity.getAmountInBytes(new Quantity(quantity));
    }

    private static Map<String, String> pairs(String list) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String pair : list.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                result.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        return result;
    }
}
