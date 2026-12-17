package fr.polytech.polyopenstack.api.resources;

import fr.polytech.polyopenstack.api.error.QuotaErrors;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec;
import fr.polytech.polyopenstack.model.PolyUserStatus;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/**
 * Simplified views returned to the console: never the raw Kubernetes object (spec 11.1).
 */
public final class Dtos {

    private Dtos() {
    }

    @Schema(name = "Me")
    public record Me(String name, String displayName, PolyUserSpec.Role role,
            @Schema(description = "Tenant namespace; null for an admin") String namespace) {

        public static Me of(PolyUser account) {
            String name = account.getMetadata().getName();
            PolyUserSpec spec = account.getSpec();
            return new Me(name, spec.displayName, spec.role,
                    spec.role == PolyUserSpec.Role.admin ? null : PolyOpenStack.userNamespace(name));
        }
    }

    @Schema(name = "QuotaResource")
    public record QuotaLine(
            @Schema(description = "ResourceQuota key, e.g. requests.memory") String resource,
            @Schema(description = "Name shown to the user") String label,
            String used, String limit) {
    }

    @Schema(name = "Quota")
    public record Quota(String namespace, List<QuotaLine> resources) {

        public static Quota of(ResourceQuota quota) {
            Map<String, Quantity> hard = quota.getStatus() != null && quota.getStatus().getHard() != null
                    ? quota.getStatus().getHard() : quota.getSpec().getHard();
            Map<String, Quantity> used = quota.getStatus() != null && quota.getStatus().getUsed() != null
                    ? quota.getStatus().getUsed() : Map.of();
            List<QuotaLine> lines = new ArrayList<>();
            hard.keySet().stream().sorted().forEach(key -> lines.add(new QuotaLine(key, QuotaErrors.label(key),
                    used.containsKey(key) ? used.get(key).toString() : "0", hard.get(key).toString())));
            return new Quota(quota.getMetadata().getNamespace(), lines);
        }
    }

    @Schema(name = "Pod")
    public record PodView(String name, String namespace, String phase, String ready, int restarts,
            String ip, String node,
            @Schema(description = "VM or Deployment the pod belongs to (label workload)") String workload,
            String createdAt) {

        public static PodView of(Pod pod) {
            List<ContainerStatus> statuses = pod.getStatus() != null && pod.getStatus().getContainerStatuses() != null
                    ? pod.getStatus().getContainerStatuses() : List.of();
            int containers = pod.getSpec() != null && pod.getSpec().getContainers() != null
                    ? pod.getSpec().getContainers().size() : statuses.size();
            long ready = statuses.stream().filter(s -> Boolean.TRUE.equals(s.getReady())).count();
            int restarts = statuses.stream().mapToInt(s -> s.getRestartCount() == null ? 0 : s.getRestartCount()).sum();
            Map<String, String> labels = pod.getMetadata().getLabels() == null ? Map.of() : pod.getMetadata().getLabels();
            return new PodView(pod.getMetadata().getName(), pod.getMetadata().getNamespace(),
                    pod.getStatus() == null ? null : pod.getStatus().getPhase(),
                    ready + "/" + containers, restarts,
                    pod.getStatus() == null ? null : pod.getStatus().getPodIP(),
                    pod.getSpec() == null ? null : pod.getSpec().getNodeName(),
                    labels.get(PolyOpenStack.LABEL_WORKLOAD),
                    pod.getMetadata().getCreationTimestamp());
        }
    }

    @Schema(name = "QuotaSpec", description = "Missing fields take the installation defaults (chart value defaultQuota)")
    public record QuotaSpec(Integer vms, Integer pods, String cpu, String memory, String storage, Integer volumes,
            Integer nodePorts) {

        public static QuotaSpec of(PolyUserSpec.Quota q) {
            return q == null ? null : new QuotaSpec(q.vms, q.pods, q.cpu, q.memory, q.storage, q.volumes, q.nodePorts);
        }

        public PolyUserSpec.Quota toModel() {
            PolyUserSpec.Quota q = new PolyUserSpec.Quota();
            q.vms = vms;
            q.pods = pods;
            q.cpu = cpu;
            q.memory = memory;
            q.storage = storage;
            q.volumes = volumes;
            q.nodePorts = nodePorts;
            return q;
        }
    }

    @Schema(name = "User")
    public record UserView(String name, String displayName, PolyUserSpec.Role role, boolean suspended,
            QuotaSpec quota,
            @Schema(description = "Pending, Ready or Error, written by the controller") String phase,
            String message, String namespace,
            @Schema(description = "False for an account created with kubectl until the admin sets a password")
            boolean passwordSet) {

        public static UserView of(PolyUser u, boolean passwordSet) {
            PolyUserSpec spec = u.getSpec();
            PolyUserStatus status = u.getStatus();
            return new UserView(u.getMetadata().getName(), spec.displayName, spec.role, spec.suspended,
                    QuotaSpec.of(spec.quota),
                    status == null || status.phase == null ? PolyUserStatus.Phase.Pending.name() : status.phase.name(),
                    status == null ? null : status.message,
                    status == null ? null : status.namespace, passwordSet);
        }
    }
}
