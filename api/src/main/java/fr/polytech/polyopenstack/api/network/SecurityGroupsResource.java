package fr.polytech.polyopenstack.api.network;

import fr.polytech.polyopenstack.api.audit.Audit;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.network.NetworkDtos.GroupAttachmentView;
import fr.polytech.polyopenstack.api.network.NetworkDtos.Rule;
import fr.polytech.polyopenstack.api.network.NetworkDtos.SecurityGroupView;
import fr.polytech.polyopenstack.api.network.NetworkDtos.Source;
import fr.polytech.polyopenstack.api.resources.Labels.Effect;
import fr.polytech.polyopenstack.api.resources.Names;
import fr.polytech.polyopenstack.api.resources.Target;
import fr.polytech.polyopenstack.api.vms.VmLabels;
import fr.polytech.polyopenstack.api.workloads.WorkloadLabels;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Security groups (R5, R12; docs/ARCHITECTURE.md section 10.2, docs/adr/0023): everything is closed
 * by default, users open their own ports. Every call goes through the impersonated client.
 */
@Path("/security-groups")
@Authenticated
@Tag(name = "Network")
public class SecurityGroupsResource {

    static final int MAX_RULES = 40;

    @Schema(name = "CreateSecurityGroupRequest")
    public record CreateGroup(
            @Schema(description = "DNS label, at most 60 characters") String name, List<Rule> rules) {
    }

    @Schema(name = "UpdateSecurityGroupRequest", description = "Replaces all the rules")
    public record UpdateGroup(List<Rule> rules) {
    }

    @Schema(name = "SecurityGroupTargetRequest")
    public record Attach(Target target) {
    }

    @Inject
    CurrentUser current;

    @GET
    @Operation(summary = "List security groups with their rules and targets",
            description = "Read from Kubernetes on every call, as the user (R15).")
    public List<SecurityGroupView> list(@QueryParam("namespace")
            @Parameter(description = "Defaults to the user's namespace; required for an admin") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        List<GenericKubernetesResource> groups = SecurityGroups.list(kube, ns);
        if (groups.isEmpty()) {
            return List.of();
        }
        Members members = Members.of(kube, ns);
        return groups.stream().map(g -> SecurityGroups.view(g, members)).toList();
    }

    @GET
    @Path("/{name}")
    @Operation(summary = "Security group details")
    public SecurityGroupView get(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        return SecurityGroups.view(SecurityGroups.require(kube, ns, name), Members.of(kube, ns));
    }

    @POST
    @Audit("security-group.create")
    @Operation(summary = "Create a security group", description = "It opens nothing until it is attached.")
    @APIResponse(responseCode = "201", description = "Created",
            content = @Content(schema = @Schema(implementation = SecurityGroupView.class)))
    @APIResponse(responseCode = "409", description = "ALREADY_EXISTS")
    public Response create(CreateGroup body, @QueryParam("namespace") String namespace) {
        if (body == null) {
            throw ApiException.invalid("Corps de requête manquant.");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        if (!Names.validSecurityGroup(body.name())) {
            fields.put("name", "Nom invalide : minuscules, chiffres et tirets, 60 caractères au plus.");
        }
        List<Rule> rules = rules(body.rules(), fields);
        Names.throwIfInvalid(fields);
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        GenericKubernetesResource created = SecurityGroups.policies(kube, ns).resource(SecurityGroups.policy(ns, body.name(),
                Map.of(SecurityGroups.label(body.name()), "true"), rules, null)).create();
        return Response.status(201).entity(SecurityGroups.view(created, Members.of(kube, ns))).build();
    }

    @PUT
    @Path("/{name}")
    @Audit("security-group.update")
    @Operation(summary = "Replace the rules of a security group", description = "Applied at once, without any restart.")
    @APIResponse(responseCode = "409", description = "INVALID_STATE: written with kubectl, with rules the API cannot show")
    public SecurityGroupView update(@PathParam("name") String name, UpdateGroup body,
            @QueryParam("namespace") String namespace) {
        Map<String, Object> fields = new LinkedHashMap<>();
        List<Rule> rules = rules(body == null ? null : body.rules(), fields);
        Names.throwIfInvalid(fields);
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        GenericKubernetesResource policy = SecurityGroups.requireUnprotected(kube, ns, name);
        if (SecurityGroups.parse(policy).custom()) {
            throw new ApiException(409, "INVALID_STATE", "Ce groupe a été écrit avec kubectl et contient des règles que "
                    + "la console ne sait pas afficher : modifiez-le avec kubectl.");
        }
        Map<String, Object> spec = new LinkedHashMap<>(policy.<Map<String, Object>>get("spec"));
        spec.put("ingress", SecurityGroups.ingress(rules));
        policy.setAdditionalProperty("spec", spec);
        // Carries the resourceVersion just read: a concurrent change is a 409 CONFLICT.
        return SecurityGroups.view(SecurityGroups.policies(kube, ns).resource(policy).update(), Members.of(kube, ns));
    }

    @DELETE
    @Path("/{name}")
    @Audit("security-group.delete")
    @Operation(summary = "Delete a security group")
    @APIResponse(responseCode = "204", description = "Deleted")
    @APIResponse(responseCode = "409", description = "SECURITY_GROUP_IN_USE: detach it, or delete its exposure, first")
    public Response delete(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        GenericKubernetesResource policy = SecurityGroups.requireUnprotected(kube, ns, name);
        String exposure = SecurityGroups.exposureOf(policy);
        if (exposure != null) {
            throw new ApiException(409, "SECURITY_GROUP_IN_USE",
                    "Le groupe " + name + " appartient à l'exposition " + exposure + " : supprimez-la pour fermer le port.");
        }
        // A label left on a target would open its ports again if a group of that name were created.
        List<Target> targets = SecurityGroups.attachable(policy, name)
                ? SecurityGroups.view(policy, Members.of(kube, ns)).attachedTo() : List.of();
        if (!targets.isEmpty()) {
            throw new ApiException(409, "SECURITY_GROUP_IN_USE", "Le groupe " + name + " est attaché à "
                    + targets.stream().map(Target::label).collect(Collectors.joining(", ")) + " : détachez-le d'abord.",
                    Map.of("attachedTo", targets));
        }
        SecurityGroups.policies(kube, ns).resource(policy).delete();
        return Response.noContent().build();
    }

    @POST
    @Path("/{name}/attach")
    @Audit("security-group.attach")
    @Operation(summary = "Attach a security group to a VM or a workload",
            description = "Opens its ports at once on a VM or a single pod, without any restart. A Deployment replaces its pods.")
    @APIResponse(responseCode = "409", description = "ALREADY_ATTACHED, INVALID_STATE or QUOTA_EXCEEDED")
    public GroupAttachmentView attach(@PathParam("name") String name, Attach body, @QueryParam("namespace") String namespace) {
        return change(name, body, namespace, true);
    }

    @POST
    @Path("/{name}/detach")
    @Audit("security-group.detach")
    @Operation(summary = "Detach a security group from a VM or a workload", description = "Same effects as attaching.")
    @APIResponse(responseCode = "409", description = "NOT_ATTACHED, INVALID_STATE or QUOTA_EXCEEDED")
    public GroupAttachmentView detach(@PathParam("name") String name, Attach body, @QueryParam("namespace") String namespace) {
        return change(name, body, namespace, false);
    }

    private GroupAttachmentView change(String name, Attach body, String namespace, boolean attach) {
        Target target = Target.require(body == null ? null : body.target());
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        if (!SecurityGroups.attachable(SecurityGroups.requireUnprotected(kube, ns, name), name)) {
            throw new ApiException(409, "INVALID_STATE", SecurityGroups.notAttachable(name));
        }
        Members.Member member = Members.of(kube, ns).all().stream().filter(m -> m.target().equals(target)).findFirst()
                .orElseThrow(() -> new ApiException(404, "NOT_FOUND",
                        target.isVm() ? "Machine virtuelle introuvable." : "Conteneur introuvable."));
        String label = SecurityGroups.label(name);
        boolean attached = "true".equals(member.labels().get(label));
        if (attached == attach) {
            throw new ApiException(409, attach ? "ALREADY_ATTACHED" : "NOT_ATTACHED", "Le groupe " + name
                    + (attach ? " est déjà attaché à " : " n'est pas attaché à ") + target.label() + ".");
        }
        String value = attach ? "true" : null;
        Effect effect = target.isVm() ? VmLabels.set(kube, ns, target.name(), label, value)
                : WorkloadLabels.set(kube, ns, target.name(), label, value);
        return new GroupAttachmentView(name, target, effect,
                (attach ? "Le groupe est attaché. " : "Le groupe est détaché. ") + switch (effect) {
                    case LIVE -> "L'effet est immédiat, sans redémarrage.";
                    case NEXT_START -> "L'effet aura lieu au prochain démarrage.";
                    case ROLLOUT -> "Les pods du déploiement sont remplacés.";
                });
    }

    /** The rules with their defaults; adds an error to {@code fields} if one is invalid. */
    private static List<Rule> rules(List<Rule> rules, Map<String, Object> fields) {
        if (rules == null || rules.isEmpty() || rules.size() > MAX_RULES) {
            fields.put("rules", "Entre 1 et " + MAX_RULES + " règles attendues.");
            return List.of();
        }
        for (Rule r : rules) {
            if (r == null || !validPort(r.port()) || !validProtocol(r.protocol())) {
                fields.put("rules", "Règle invalide : port de 1 à 65535, protocole TCP ou UDP.");
                return List.of();
            }
        }
        return rules.stream().map(r -> new Rule(r.port(), r.protocol() == null ? "TCP" : r.protocol(),
                r.source() == null ? Source.world : r.source())).distinct().toList();
    }

    static boolean validPort(Integer port) {
        return port != null && port >= 1 && port <= 65535;
    }

    static boolean validProtocol(String protocol) {
        return protocol == null || Set.of("TCP", "UDP").contains(protocol);
    }
}
