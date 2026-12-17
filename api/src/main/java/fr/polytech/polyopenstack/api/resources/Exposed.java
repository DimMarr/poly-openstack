package fr.polytech.polyopenstack.api.resources;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/** External addresses of a VM or workload: {@code <node>:<nodePort>} of its NodePort Services. */
public final class Exposed {

    private Exposed() {
    }

    /** Address shown for an exposure: the host of the public API URL (single node, docs/adr/0010). */
    public static String nodeAddress(ApiConfig config) {
        try {
            return URI.create(config.kube().publicUrl()).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static List<String> addresses(String workload, List<Service> services, String nodeAddress) {
        List<String> result = new ArrayList<>();
        for (Service svc : services) {
            if (svc.getSpec() == null || !"NodePort".equals(svc.getSpec().getType())
                    || svc.getSpec().getSelector() == null
                    || !workload.equals(svc.getSpec().getSelector().get(PolyOpenStack.LABEL_WORKLOAD))) {
                continue;
            }
            for (ServicePort port : svc.getSpec().getPorts()) {
                if (port.getNodePort() != null) {
                    result.add((nodeAddress == null ? "" : nodeAddress) + ":" + port.getNodePort());
                }
            }
        }
        result.sort(null);
        return result;
    }
}
