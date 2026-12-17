package fr.polytech.polyopenstack.api.network;

import fr.polytech.polyopenstack.api.resources.Labels.Effect;
import fr.polytech.polyopenstack.api.resources.Target;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/** Views of security groups and exposures returned to the console (never the raw objects, spec 11.1). */
public final class NetworkDtos {

    private NetworkDtos() {
    }

    /** Who may connect. Other tenants never can, whatever the rules (docs/adr/0009). */
    public enum Source { world, namespace }

    @Schema(name = "SecurityGroupRule")
    public record Rule(
            @Schema(description = "Port the VM or container listens on", minimum = "1", maximum = "65535") Integer port,
            @Schema(description = "TCP (default) or UDP; ANY can be read from a group written with kubectl") String protocol,
            @Schema(description = "world (default): outside the cluster. namespace: the user's own VMs and pods, which the "
                    + "baseline already allows.") Source source) {
    }

    @Schema(name = "SecurityGroup")
    public record SecurityGroupView(String name, String namespace, List<Rule> rules,
            @Schema(description = "VMs and workloads whose ports the group opens") List<Target> attachedTo,
            @Schema(description = "Exposure the group was created with and is deleted with, or null") String exposure,
            @Schema(description = "True if it was written with kubectl and says more than rules can show: the API does not "
                    + "change it") boolean custom,
            String createdAt) {
    }

    @Schema(name = "SecurityGroupAttachment")
    public record GroupAttachmentView(String securityGroup, Target target,
            @Schema(description = "LIVE: applied to the running VM or pod. NEXT_START: stopped, applied when it starts. "
                    + "ROLLOUT: the Deployment's pods are replaced.") Effect effect,
            @Schema(description = "Says the same to the user, in French") String message) {
    }

    @Schema(name = "ExposedPort")
    public record PortView(
            @Schema(description = "Port the VM or container listens on; null if the Service names it") Integer port,
            String protocol, Integer nodePort,
            @Schema(description = "<node address>:<nodePort>, to connect from outside") String address,
            @Schema(description = "Whether an attached security group opens the port to world. If not, connections are "
                    + "dropped. Null if unknown.") Boolean open) {
    }

    @Schema(name = "Exposure")
    public record ExposureView(String name, String namespace,
            @Schema(description = "Null if the Service, written with kubectl, selects no VM nor workload") Target target,
            List<PortView> ports,
            @Schema(description = "Security group created with the exposure, or null") String securityGroup,
            String createdAt) {
    }
}
