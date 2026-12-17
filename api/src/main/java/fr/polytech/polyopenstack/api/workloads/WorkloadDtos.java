package fr.polytech.polyopenstack.api.workloads;

import fr.polytech.polyopenstack.api.resources.Dtos.PodView;
import fr.polytech.polyopenstack.api.resources.Exposed;
import fr.polytech.polyopenstack.api.resources.Problem;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/** Views of workloads returned to the console (never the raw objects, spec 11.1). */
public final class WorkloadDtos {

    private WorkloadDtos() {
    }

    public enum Kind { Pod, Deployment }

    @Schema(name = "WorkloadPort")
    public record Port(@Schema(minimum = "1", maximum = "65535") Integer port,
            @Schema(description = "TCP (default) or UDP") String protocol) {
    }

    @Schema(name = "WorkloadVolume")
    public record Mount(@Schema(description = "Volume name, from GET /volumes") String name,
            @Schema(description = "Directory in the container, /mnt/<volume> by default") String mountPath) {
    }

    @Schema(name = "Workload")
    public record WorkloadView(String name, String namespace, Kind kind,
            @Schema(description = "Deployment: Running, Starting, Updating or Stopped (0 replicas). Pod: its phase.")
            String status,
            String image,
            @Schema(description = "Asked; 1 for a pod") int replicas, int readyReplicas,
            @Schema(description = "Plain values only: not those read from a Secret or ConfigMap") Map<String, String> env,
            List<Port> ports,
            @Schema(description = "CPU request of each replica") String cpu,
            @Schema(description = "Memory request of each replica") String memory,
            List<Mount> volumes, List<String> securityGroups, List<PodView> pods,
            @Schema(description = "<node address>:<nodePort> of each exposure of the workload") List<String> externalAddresses,
            Problem problem, String createdAt) {
    }

    static WorkloadView view(Deployment d, List<Pod> pods, List<Service> services, String nodeAddress) {
        String name = d.getMetadata().getName();
        List<PodView> own = pods.stream().filter(p -> name.equals(Workloads.deploymentOf(p))).map(PodView::of)
                .sorted(Comparator.comparing(PodView::name)).toList();
        var template = d.getSpec().getTemplate();
        int replicas = d.getSpec().getReplicas() == null ? 1 : d.getSpec().getReplicas();
        int ready = d.getStatus() == null ? 0 : number(d.getStatus().getReadyReplicas());
        return view(d.getMetadata(), Kind.Deployment, status(d, replicas, ready), template.getMetadata(), template.getSpec(),
                replicas, ready, own, services, nodeAddress, problem(d, own));
    }

    static WorkloadView view(Pod pod, List<Service> services, String nodeAddress) {
        PodView view = PodView.of(pod);
        boolean ready = pod.getStatus() != null && pod.getStatus().getConditions() != null
                && pod.getStatus().getConditions().stream()
                        .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
        return view(pod.getMetadata(), Kind.Pod, view.phase(), pod.getMetadata(), pod.getSpec(), 1, ready ? 1 : 0,
                List.of(view), services, nodeAddress, view.problem());
    }

    private static WorkloadView view(ObjectMeta meta, Kind kind, String status, ObjectMeta podMeta, PodSpec spec, int replicas,
            int ready, List<PodView> pods, List<Service> services, String nodeAddress, Problem problem) {
        Container container = spec.getContainers().get(0);
        Map<String, String> env = new LinkedHashMap<>();
        if (container.getEnv() != null) {
            container.getEnv().stream().filter(e -> e.getValueFrom() == null)
                    .forEach(e -> env.put(e.getName(), e.getValue() == null ? "" : e.getValue()));
        }
        List<Port> ports = container.getPorts() == null ? List.of() : container.getPorts().stream()
                .map(p -> new Port(p.getContainerPort(), p.getProtocol() == null ? "TCP" : p.getProtocol())).toList();
        Map<String, Quantity> requests = container.getResources() == null || container.getResources().getRequests() == null
                ? Map.of() : container.getResources().getRequests();
        List<Mount> volumes = new ArrayList<>();
        if (spec.getVolumes() != null && container.getVolumeMounts() != null) {
            spec.getVolumes().stream().filter(v -> v.getPersistentVolumeClaim() != null)
                    .forEach(v -> container.getVolumeMounts().stream().filter(m -> v.getName().equals(m.getName()))
                            .forEach(m -> volumes.add(new Mount(v.getPersistentVolumeClaim().getClaimName(), m.getMountPath()))));
        }
        Map<String, String> labels = podMeta == null || podMeta.getLabels() == null ? Map.of() : podMeta.getLabels();
        List<String> groups = labels.entrySet().stream()
                .filter(e -> e.getKey().startsWith(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX) && "true".equals(e.getValue()))
                .map(e -> e.getKey().substring(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX.length())).sorted().toList();
        return new WorkloadView(meta.getName(), meta.getNamespace(), kind, status, container.getImage(), replicas, ready, env,
                ports, Objects.toString(requests.get("cpu"), null), Objects.toString(requests.get("memory"), null), volumes,
                groups, pods, Exposed.addresses(meta.getName(), services, nodeAddress), problem, meta.getCreationTimestamp());
    }

    private static String status(Deployment d, int replicas, int ready) {
        var s = d.getStatus();
        if (replicas == 0) {
            return "Stopped";
        }
        if (s == null || ready == 0) {
            return "Starting";
        }
        boolean observed = s.getObservedGeneration() != null && d.getMetadata().getGeneration() != null
                && s.getObservedGeneration() >= d.getMetadata().getGeneration();
        int updated = number(s.getUpdatedReplicas());
        if (!observed || updated < Math.min(replicas, number(s.getReplicas())) || number(s.getReplicas()) > updated) {
            return "Updating";
        }
        return ready < replicas ? "Starting" : "Running";
    }

    /** Pods refused, by the quota for instance (docs/adr/0011), otherwise the first pod in trouble. */
    private static Problem problem(Deployment d, List<PodView> pods) {
        if (d.getStatus() != null && d.getStatus().getConditions() != null) {
            for (var c : d.getStatus().getConditions()) {
                if ("ReplicaFailure".equals(c.getType()) && "True".equals(c.getStatus())) {
                    return Problem.of(c.getReason(), c.getMessage());
                }
            }
        }
        return pods.stream().map(PodView::problem).filter(Objects::nonNull).findFirst().orElse(null);
    }

    private static int number(Integer value) {
        return value == null ? 0 : value;
    }
}
