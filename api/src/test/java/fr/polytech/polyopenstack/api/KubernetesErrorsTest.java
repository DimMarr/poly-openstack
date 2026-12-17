package fr.polytech.polyopenstack.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.error.KubernetesErrors;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Error mapping of docs/ARCHITECTURE.md section 11.2, from real Kubernetes messages. */
class KubernetesErrorsTest {

    static ApiException map(int code, String reason, String message) {
        Status status = new StatusBuilder().withCode(code).withReason(reason).withMessage(message).build();
        return KubernetesErrors.toApi(new KubernetesClientException(status));
    }

    @Test
    void vmCountOverrunIsAClearQuotaError() {
        ApiException e = map(403, "Forbidden", "virtualmachines.kubevirt.io \"vm3\" is forbidden: exceeded quota: "
                + "polyopenstack-quota, requested: count/virtualmachines.kubevirt.io=1, "
                + "used: count/virtualmachines.kubevirt.io=2, limited: count/virtualmachines.kubevirt.io=2");
        assertEquals(409, e.status());
        assertEquals("QUOTA_EXCEEDED", e.code());
        assertEquals("Quota dépassé : machines virtuelles demandé 1, utilisé 2, limite 2", e.getMessage());
        assertEquals("kubernetes", e.details().get("source"));
    }

    @Test
    void onlyTheExceededResourcesAreReported() {
        ApiException e = map(403, "Forbidden", "pods \"web\" is forbidden: exceeded quota: polyopenstack-quota, "
                + "requested: pods=1,requests.memory=600Mi, used: pods=3,requests.memory=1600Mi, "
                + "limited: pods=10,requests.memory=2Gi");
        assertEquals("Quota dépassé : mémoire demandé 600Mi, utilisé 1600Mi, limite 2Gi", e.getMessage());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> resources = (List<Map<String, Object>>) e.details().get("resources");
        assertEquals(1, resources.size());
        assertEquals("requests.memory", resources.get(0).get("resource"));
    }

    @Test
    void rbacRefusalKeepsTheKubernetesMessage() {
        String msg = "pods is forbidden: User \"polyopenstack:alice\" cannot list resource \"pods\" in API group \"\" "
                + "in the namespace \"user-bob\"";
        ApiException e = map(403, "Forbidden", msg);
        assertEquals(403, e.status());
        assertEquals("FORBIDDEN", e.code());
        assertEquals("kubernetes", e.details().get("source"));
        assertEquals(msg, e.details().get("kubernetesMessage"));
    }

    @Test
    void otherStatuses() {
        assertEquals("NOT_FOUND", map(404, "NotFound", "not found").code());
        assertEquals("ALREADY_EXISTS", map(409, "AlreadyExists", "exists").code());
        assertEquals("CONFLICT", map(409, "Conflict", "the object has been modified").code());
        assertEquals(503, map(0, null, null).status());
    }

    @Test
    void invalidCarriesTheFields() {
        Status status = new StatusBuilder().withCode(422).withReason("Invalid")
                .withMessage("PolyUser.polyopenstack.polytech.fr \"x\" is invalid")
                .withNewDetails().addNewCause().withField("spec.quota.cpu").withMessage("should match pattern")
                .endCause().endDetails().build();
        ApiException e = KubernetesErrors.toApi(new KubernetesClientException(status));
        assertEquals(400, e.status());
        assertEquals("INVALID", e.code());
        assertTrue(((Map<?, ?>) e.details().get("fields")).containsKey("spec.quota.cpu"));
    }
}
