package fr.polytech.polyopenstack.api.network;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.api.audit.Audit;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.network.NetworkDtos.ExposureView;
import fr.polytech.polyopenstack.api.network.NetworkDtos.Rule;
import fr.polytech.polyopenstack.api.network.NetworkDtos.Source;
import fr.polytech.polyopenstack.api.resources.Exposed;
import fr.polytech.polyopenstack.api.resources.Labels;
import fr.polytech.polyopenstack.api.resources.Names;
import fr.polytech.polyopenstack.api.resources.Target;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.kubevirt.v1.VirtualMachine;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

/**
 * Exposures, the equivalent of a floating IP (R12; docs/adr/0010, docs/adr/0023): a NodePort Service
 * on the label {@code workload=<name>}, counted by the quota {@code services.nodeports}. Every call
 * goes through the impersonated client.
 */
@Path("/exposures")
@Authenticated
@Tag(name = "Network")
public class ExposuresResource {

    private static final Logger LOG = Logger.getLogger(ExposuresResource.class);
    /** A Service name that also fits the label {@code sg-<name>}. */
    static final Pattern NAME = Pattern.compile("^[a-z]([-a-z0-9]{0,58}[a-z0-9])?$");
    private static final int MAX_LABEL_VALUE = 63;

    @Schema(name = "CreateExposureRequest")
    public record CreateExposure(
            @Schema(description = "DNS label, at most 60 characters; <target>-<port> by default") String name,
            Target target,
            @Schema(description = "Port the VM or container listens on", minimum = "1", maximum = "65535") Integer port,
            @Schema(description = "TCP (default) or UDP") String protocol,
            @Schema(description = "Also create the security group, named like the exposure, that opens this port of the "
                    + "target to world. False by default: the port stays closed until a group opens it.") Boolean openPort) {
    }

    @Inject
    CurrentUser current;

    @Inject
    ApiConfig config;

    @GET
    @Operation(summary = "List exposures with their external address",
            description = "Read from Kubernetes on every call, as the user (R15).")
    public List<ExposureView> list(@QueryParam("namespace")
            @Parameter(description = "Defaults to the user's namespace; required for an admin") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        List<Service> services = Exposures.list(kube, ns);
        if (services.isEmpty()) {
            return List.of();
        }
        Members members = Members.of(kube, ns);
        List<GenericKubernetesResource> groups = SecurityGroups.list(kube, ns);
        String node = Exposed.nodeAddress(config);
        return services.stream().map(s -> Exposures.view(s, members, groups, node))
                .sorted(Comparator.comparing(ExposureView::name)).toList();
    }

    @GET
    @Path("/{name}")
    @Operation(summary = "Exposure details")
    public ExposureView get(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        return view(kube, ns, require(kube, ns, name));
    }

    @POST
    @Audit("exposure.create")
    @Operation(summary = "Make a port of a VM or workload reachable from outside the cluster",
            description = "Kubernetes picks the external port. With openPort, the port is opened too, without restarting "
                    + "the target. The exposure is deleted with its target.")
    @APIResponse(responseCode = "201", description = "Created; reachable after a few seconds",
            content = @Content(schema = @Schema(implementation = ExposureView.class)))
    @APIResponse(responseCode = "409", description = "QUOTA_EXCEEDED, ALREADY_EXISTS or INVALID_STATE")
    public Response create(CreateExposure body, @QueryParam("namespace") String namespace) {
        if (body == null) {
            throw ApiException.invalid("Corps de requête manquant.");
        }
        Target target = Target.require(body.target());
        String protocol = body.protocol() == null ? "TCP" : body.protocol();
        String name = body.name() != null ? body.name()
                : target.name() + "-" + body.port() + ("UDP".equals(protocol) ? "-udp" : "");
        Map<String, Object> fields = new LinkedHashMap<>();
        if (!SecurityGroupsResource.validPort(body.port())) {
            fields.put("port", "Port invalide : de 1 à 65535.");
        } else if (!NAME.matcher(name).matches()) {
            fields.put("name", "Nom invalide : minuscules, chiffres et tirets, 60 caractères au plus, commençant par "
                    + "une lettre.");
        }
        if (!SecurityGroupsResource.validProtocol(protocol)) {
            fields.put("protocol", "Protocole attendu : TCP ou UDP.");
        }
        Names.throwIfInvalid(fields);

        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        Map<String, String> selector = Map.of(PolyOpenStack.LABEL_WORKLOAD, target.name());
        requireSelectable(Members.of(kube, ns), target, selector);
        boolean open = Boolean.TRUE.equals(body.openPort());
        if (open && SecurityGroups.find(kube, ns, name) != null) {
            throw new ApiException(409, "ALREADY_EXISTS", "Un groupe de sécurité nommé " + name
                    + " existe déjà : choisissez un autre nom, ou attachez ce groupe.");
        }

        Map<String, String> labels = Labels.of(ns);
        labels.putAll(selector);
        Service service = kube.resource(new ServiceBuilder()
                .withNewMetadata().withName(name).withNamespace(ns).withLabels(labels)
                .withOwnerReferences(owner(kube, ns, target)).endMetadata()
                .withNewSpec().withType("NodePort").withSelector(selector)
                .addNewPort().withPort(body.port()).withNewTargetPort(body.port()).withProtocol(protocol).endPort()
                .endSpec().build()).create();
        if (open) {
            try {
                SecurityGroups.policies(kube, ns).resource(SecurityGroups.policy(ns, name, selector,
                        List.of(new Rule(body.port(), protocol, Source.world)), reference(service))).create();
            } catch (RuntimeException e) {
                // All or nothing: do not leave an exposure the user believes failed.
                try {
                    kube.resource(service).delete();
                } catch (RuntimeException cleanup) {
                    LOG.errorf(cleanup, "Could not delete Service %s/%s after a failed exposure", ns, name);
                }
                throw e;
            }
        }
        return Response.status(201).entity(view(kube, ns, service)).build();
    }

    @DELETE
    @Path("/{name}")
    @Audit("exposure.delete")
    @Operation(summary = "Delete an exposure", description = "The security group created with it is deleted too.")
    @APIResponse(responseCode = "204", description = "Deleted")
    public Response delete(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        Exposures.delete(kube, require(kube, ns, name));
        return Response.noContent().build();
    }

    private ExposureView view(KubernetesClient kube, String ns, Service service) {
        return Exposures.view(service, Members.of(kube, ns), SecurityGroups.list(kube, ns), Exposed.nodeAddress(config));
    }

    private static Service require(KubernetesClient kube, String ns, String name) {
        Service service = Names.REFERENCE.matcher(name).matches()
                ? kube.services().inNamespace(ns).withName(name).get() : null;
        if (service == null || !Exposures.exposure(service)) {
            throw new ApiException(404, "NOT_FOUND", "Exposition introuvable.");
        }
        return service;
    }

    /** The target exists and its pods carry the label the Service selects: not always with kubectl. */
    private static void requireSelectable(Members members, Target target, Map<String, String> selector) {
        Members.Member member = members.all().stream().filter(m -> m.target().equals(target)).findFirst()
                .orElseThrow(() -> ApiException.invalid("target", target.isVm()
                        ? "Machine virtuelle inconnue : " + target.name() + "."
                        : "Conteneur inconnu : " + target.name() + "."));
        if (target.name().length() > MAX_LABEL_VALUE || !member.labels().entrySet().containsAll(selector.entrySet())) {
            throw new ApiException(409, "INVALID_STATE", "Les pods de cette cible, créée avec kubectl, n'ont pas le label "
                    + PolyOpenStack.LABEL_WORKLOAD + "=" + target.name() + " : ajoutez-le pour l'exposer.");
        }
    }

    /**
     * Deletes the exposure with its target: kept, it would expose the next VM of that name. None for a
     * single pod, which is recreated when it changes: {@code DELETE /workloads} handles it.
     */
    private static List<OwnerReference> owner(KubernetesClient kube, String ns, Target target) {
        HasMetadata owner = target.isVm()
                ? kube.resources(VirtualMachine.class).inNamespace(ns).withName(target.name()).get()
                : kube.apps().deployments().inNamespace(ns).withName(target.name()).get();
        return owner == null ? List.of() : List.of(reference(owner));
    }

    private static OwnerReference reference(HasMetadata owner) {
        return new OwnerReferenceBuilder().withApiVersion(owner.getApiVersion()).withKind(owner.getKind())
                .withName(owner.getMetadata().getName()).withUid(owner.getMetadata().getUid()).build();
    }
}
