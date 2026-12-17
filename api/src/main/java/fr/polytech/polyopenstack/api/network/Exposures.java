package fr.polytech.polyopenstack.api.network;

import fr.polytech.polyopenstack.api.network.NetworkDtos.ExposureView;
import fr.polytech.polyopenstack.api.network.NetworkDtos.PortView;
import fr.polytech.polyopenstack.api.resources.Target;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Exposures as NodePort Services (docs/adr/0010, docs/adr/0023). */
public final class Exposures {

    private Exposures() {
    }

    static boolean exposure(Service service) {
        return service.getSpec() != null && "NodePort".equals(service.getSpec().getType());
    }

    static List<Service> list(KubernetesClient kube, String ns) {
        return kube.services().inNamespace(ns).list().getItems().stream().filter(Exposures::exposure).toList();
    }

    /**
     * Deletes an exposure and the group that opened its port. Kubernetes would collect the group by
     * its owner reference, but a moment later: the port closes first.
     */
    static void delete(KubernetesClient kube, Service service) {
        String ns = service.getMetadata().getNamespace();
        GenericKubernetesResource group = group(service, SecurityGroups.list(kube, ns));
        if (group != null) {
            SecurityGroups.policies(kube, ns).resource(group).delete();
        }
        kube.resource(service).delete();
    }

    /** Deletes the exposures the API created for a workload. */
    public static void deleteOf(KubernetesClient kube, String ns, String workload) {
        list(kube, ns).stream()
                .filter(s -> Map.of(PolyOpenStack.LABEL_WORKLOAD, workload).equals(s.getSpec().getSelector()))
                .filter(s -> s.getMetadata().getLabels() != null && PolyOpenStack.MANAGED_BY_VALUE
                        .equals(s.getMetadata().getLabels().get(PolyOpenStack.LABEL_MANAGED_BY)))
                .forEach(s -> delete(kube, s));
    }

    static ExposureView view(Service service, Members members, List<GenericKubernetesResource> groups, String nodeAddress) {
        Map<String, String> selector = service.getSpec().getSelector();
        Members.Member member = selector == null || selector.isEmpty() ? null
                : members.matching(selector).stream().findFirst().orElse(null);
        Target target = member == null ? null : member.target();
        List<SecurityGroups.Parsed> parsed = groups.stream().map(SecurityGroups::parse).toList();
        List<PortView> ports = new ArrayList<>();
        for (ServicePort p : service.getSpec().getPorts()) {
            Integer port = p.getTargetPort() == null ? p.getPort() : p.getTargetPort().getIntVal();
            String protocol = p.getProtocol() == null ? "TCP" : p.getProtocol();
            ports.add(new PortView(port, protocol, p.getNodePort(),
                    p.getNodePort() == null ? null : (nodeAddress == null ? "" : nodeAddress) + ":" + p.getNodePort(),
                    member == null || port == null ? null : SecurityGroups.open(parsed, member.labels(), port, protocol)));
        }
        GenericKubernetesResource group = group(service, groups);
        return new ExposureView(service.getMetadata().getName(), service.getMetadata().getNamespace(), target, ports,
                group == null ? null : group.getMetadata().getName().substring(SecurityGroups.PREFIX.length()),
                service.getMetadata().getCreationTimestamp());
    }

    private static GenericKubernetesResource group(Service service, List<GenericKubernetesResource> groups) {
        return groups.stream().filter(g -> service.getMetadata().getName().equals(SecurityGroups.exposureOf(g)))
                .findFirst().orElse(null);
    }
}
