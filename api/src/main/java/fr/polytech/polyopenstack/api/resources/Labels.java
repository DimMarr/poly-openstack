package fr.polytech.polyopenstack.api.resources;

import fr.polytech.polyopenstack.model.PolyOpenStack;
import java.util.LinkedHashMap;
import java.util.Map;

/** Labels of the objects the API creates, and changes to the labels of existing ones. */
public final class Labels {

    /** What changing the labels of a VM or workload does to it. */
    public enum Effect { LIVE, NEXT_START, ROLLOUT }

    private Labels() {
    }

    /** Common labels of an object created in {@code namespace} (spec 7.2). */
    public static Map<String, String> of(String namespace) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(PolyOpenStack.LABEL_MANAGED_BY, PolyOpenStack.MANAGED_BY_VALUE);
        String owner = PolyOpenStack.namespaceOwner(namespace);
        if (owner != null) {
            labels.put(PolyOpenStack.LABEL_OWNER, owner);
        }
        return labels;
    }

    /** JSON merge patch that sets one label of an object, or removes it if {@code value} is null. */
    public static String patch(String key, String value) {
        return "{\"metadata\":{\"labels\":{\"" + key + "\":" + (value == null ? "null" : "\"" + value + "\"") + "}}}";
    }

    /** The same on the pod template of a VM or Deployment. */
    public static String templatePatch(String key, String value) {
        return "{\"spec\":{\"template\":" + patch(key, value) + "}}";
    }
}
