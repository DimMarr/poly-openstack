package fr.polytech.polyopenstack.api.workloads;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.api.audit.Audit;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.error.QuotaErrors;
import fr.polytech.polyopenstack.api.kube.CurrentUser;
import fr.polytech.polyopenstack.api.kube.QuotaPreflight;
import fr.polytech.polyopenstack.api.network.Exposures;
import fr.polytech.polyopenstack.api.network.SecurityGroups;
import fr.polytech.polyopenstack.api.resources.Amounts;
import fr.polytech.polyopenstack.api.resources.Exposed;
import fr.polytech.polyopenstack.api.resources.Labels;
import fr.polytech.polyopenstack.api.resources.Names;
import fr.polytech.polyopenstack.api.volumes.Volumes;
import fr.polytech.polyopenstack.api.workloads.WorkloadDtos.Kind;
import fr.polytech.polyopenstack.api.workloads.WorkloadDtos.Mount;
import fr.polytech.polyopenstack.api.workloads.WorkloadDtos.Port;
import fr.polytech.polyopenstack.api.workloads.WorkloadDtos.WorkloadView;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.api.model.ResourceRequirementsBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Containers (R9, R10, R14; docs/ARCHITECTURE.md section 11.5): a Deployment or a single pod, with
 * one container. Every call goes through the impersonated client. A Deployment's pods are refused
 * asynchronously, so the API checks that they fit the quota first (docs/adr/0011).
 */
@Path("/workloads")
@Authenticated
@Tag(name = "Containers")
public class WorkloadsResource {

    static final Pattern IMAGE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/:@-]{0,511}$");
    static final Pattern ENV_NAME = Pattern.compile("^[A-Za-z_.-][A-Za-z0-9_.-]{0,252}$");
    static final Pattern CPU = Pattern.compile("^([0-9]{1,6}m|[0-9]{1,3}(\\.[0-9]{1,3})?)$");
    static final Pattern MEMORY = Pattern.compile("^[1-9][0-9]{0,6}(Mi|Gi)$");
    static final BigDecimal MIN_MEMORY = QuotaErrors.amount("8Mi");
    static final int MAX_REPLICAS = 100;
    static final String DEFAULT_CPU = "100m";
    static final String DEFAULT_MEMORY = "128Mi";
    /**
     * CPU is only limited so that the namespace's LimitRange does not set a limit below the request,
     * which Kubernetes refuses. A container may burst to this value, or to its request if higher.
     */
    static final Quantity CPU_BURST = new Quantity("500m");

    @Schema(name = "CreateWorkloadRequest")
    public record CreateWorkload(
            @Schema(description = "DNS label, at most 40 characters; not the name of a VM") String name,
            Kind kind,
            @Schema(description = "Container image", examples = "docker.io/library/nginx:1.29-alpine") String image,
            @Schema(description = "Deployment only, 1 by default") Integer replicas,
            Map<String, String> env, List<Port> ports,
            @Schema(description = "CPU request of each replica, 100m by default", examples = "250m") String cpu,
            @Schema(description = "Memory of each replica (request and limit), 128Mi by default") String memory,
            List<Mount> volumes,
            @Schema(description = "Existing security groups to attach") List<String> securityGroups) {
    }

    @Schema(name = "UpdateWorkloadRequest", description = "Missing fields do not change; env replaces all the variables")
    public record UpdateWorkload(String image, Map<String, String> env, String cpu, String memory) {
    }

    @Schema(name = "ScaleRequest")
    public record Scale(Integer replicas) {
    }

    @Inject
    CurrentUser current;

    @Inject
    ApiConfig config;

    @GET
    @Operation(summary = "List workloads with their pods, addresses and nodes",
            description = "Read from Kubernetes on every call, as the user (R15).")
    public List<WorkloadView> list(@QueryParam("namespace")
            @Parameter(description = "Defaults to the user's namespace; required for an admin") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        List<Deployment> deployments = kube.apps().deployments().inNamespace(ns).list().getItems();
        List<Pod> pods = kube.pods().inNamespace(ns).list().getItems();
        List<Service> services = kube.services().inNamespace(ns).list().getItems();
        String node = Exposed.nodeAddress(config);
        List<WorkloadView> result = new ArrayList<>();
        deployments.forEach(d -> result.add(WorkloadDtos.view(d, pods, services, node)));
        pods.stream().filter(Workloads::single).forEach(p -> result.add(WorkloadDtos.view(p, services, node)));
        result.sort(Comparator.comparing(WorkloadView::name));
        return result;
    }

    @GET
    @Path("/{name}")
    @Operation(summary = "Workload details: state, pods, external addresses, problem")
    public WorkloadView get(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        return view(kube, ns, Workloads.require(kube, ns, name));
    }

    @POST
    @Audit("workload.create")
    @Operation(summary = "Run a container, as a Deployment or a single pod",
            description = "The quota is checked first, for all the replicas: QUOTA_EXCEEDED creates nothing.")
    @APIResponse(responseCode = "201", description = "Created",
            content = @Content(schema = @Schema(implementation = WorkloadView.class)))
    @APIResponse(responseCode = "409", description = "QUOTA_EXCEEDED, ALREADY_EXISTS, VOLUME_NOT_READY or VOLUME_IN_USE")
    public Response create(CreateWorkload body, @QueryParam("namespace") String namespace) {
        validate(body);
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        Workloads.requireFreeNameForContainer(kube, ns, body.name());
        SecurityGroups.requireAttachable(kube, ns, Names.distinct(body.securityGroups()));
        List<Mount> mounts = body.volumes() == null ? List.of() : body.volumes();
        Map<String, PersistentVolumeClaim> claims = Volumes.requireFree(kube, ns, mounts.stream().map(Mount::name).toList());

        PodSpec spec = new PodSpecBuilder()
                .withAutomountServiceAccountToken(false)
                .withContainers(new ContainerBuilder()
                        .withName(body.name())
                        .withImage(body.image())
                        .withEnv(env(body.env()))
                        .withPorts(body.ports() == null ? List.of() : body.ports().stream()
                                .map(p -> new io.fabric8.kubernetes.api.model.ContainerPortBuilder()
                                        .withContainerPort(p.port()).withProtocol(protocol(p)).build()).toList())
                        .withResources(resources(body.cpu() == null ? DEFAULT_CPU : body.cpu(),
                                body.memory() == null ? DEFAULT_MEMORY : body.memory()))
                        .build())
                .build();
        mounts.forEach(m -> WorkloadVolumes.mount(spec, claims.get(m.name()), mountPath(m)));

        int replicas = body.kind() == Kind.Pod || body.replicas() == null ? 1 : body.replicas();
        checkQuota(kube, ns, replicas, times(Workloads.perPod(spec), replicas));

        Map<String, String> labels = Labels.of(ns);
        labels.put(PolyOpenStack.LABEL_WORKLOAD, body.name());
        Map<String, String> podLabels = new LinkedHashMap<>(labels);
        Names.distinct(body.securityGroups()).forEach(g -> podLabels.put(PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX + g, "true"));

        Workloads.Found created = body.kind() == Kind.Pod
                ? new Workloads.Found(null, kube.resource(new PodBuilder()
                        .withNewMetadata().withName(body.name()).withNamespace(ns).withLabels(podLabels).endMetadata()
                        .withSpec(spec).build()).create())
                : new Workloads.Found(kube.resource(new DeploymentBuilder()
                        .withNewMetadata().withName(body.name()).withNamespace(ns).withLabels(labels).endMetadata()
                        .withNewSpec()
                        .withReplicas(replicas)
                        .withStrategy(WorkloadVolumes.strategy(spec))
                        .withNewSelector().addToMatchLabels(PolyOpenStack.LABEL_WORKLOAD, body.name()).endSelector()
                        .withNewTemplate().withNewMetadata().withLabels(podLabels).endMetadata().withSpec(spec).endTemplate()
                        .endSpec().build()).create(), null);
        return Response.status(201).entity(view(kube, ns, created)).build();
    }

    @PATCH
    @Path("/{name}")
    @Audit("workload.update")
    @Operation(summary = "Change the image, environment or resources",
            description = "A Deployment replaces its pods. A single pod is immutable: it is deleted and created again.")
    @APIResponse(responseCode = "409", description = "QUOTA_EXCEEDED: nothing changed")
    public WorkloadView update(@PathParam("name") String name, UpdateWorkload body, @QueryParam("namespace") String namespace) {
        validate(body);
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        Workloads.Found found = Workloads.require(kube, ns, name);
        PodSpec changed = new PodSpecBuilder(found.spec()).build();
        apply(changed, body);
        Map<String, BigDecimal> before = Workloads.perPod(found.spec());
        Map<String, BigDecimal> after = Workloads.perPod(changed);

        if (found.pod() != null) {
            checkQuota(kube, ns, 0, minus(after, before));
            return view(kube, ns, new Workloads.Found(null, Workloads.recreate(kube, ns, found.pod(), changed)));
        }
        int replicas = found.deployment().getSpec().getReplicas() == null ? 1 : found.deployment().getSpec().getReplicas();
        if (replicas > 0) {
            Map<String, BigDecimal> growth = times(minus(after, before), replicas);
            if ("Recreate".equals(WorkloadVolumes.strategy(changed).getType())) {
                checkQuota(kube, ns, 0, growth);
            } else {
                // Rolling update: one new pod first, and one old pod last.
                Map<String, BigDecimal> peak = new HashMap<>(after);
                growth.forEach((k, v) -> peak.merge(k, v.add(before.getOrDefault(k, BigDecimal.ZERO)), BigDecimal::max));
                checkQuota(kube, ns, 1, peak);
            }
        }
        Deployment updated = kube.apps().deployments().inNamespace(ns).withName(name).edit(d -> {
            Deployment edited = new DeploymentBuilder(d).build();
            apply(edited.getSpec().getTemplate().getSpec(), body);
            return edited;
        });
        return view(kube, ns, new Workloads.Found(updated, null));
    }

    @POST
    @Path("/{name}/scale")
    @Audit("workload.scale")
    @Operation(summary = "Change the number of replicas of a Deployment", description = "0 stops it.")
    @APIResponse(responseCode = "409", description = "QUOTA_EXCEEDED, or INVALID_STATE for a single pod")
    public WorkloadView scale(@PathParam("name") String name, Scale body, @QueryParam("namespace") String namespace) {
        if (body == null || !validReplicas(body.replicas())) {
            throw ApiException.invalid("replicas", "Nombre de réplicas entre 0 et " + MAX_REPLICAS + ".");
        }
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        Workloads.Found found = Workloads.require(kube, ns, name);
        if (found.deployment() == null) {
            throw new ApiException(409, "INVALID_STATE", "Un pod seul n'a pas de réplicas : créez un Deployment.");
        }
        int replicas = found.deployment().getSpec().getReplicas() == null ? 1 : found.deployment().getSpec().getReplicas();
        int added = body.replicas() - replicas;
        if (added > 0) {
            checkQuota(kube, ns, added, times(Workloads.perPod(found.spec()), added));
        }
        Deployment scaled = kube.apps().deployments().inNamespace(ns).withName(name)
                .edit(d -> new DeploymentBuilder(d).editSpec().withReplicas(body.replicas()).endSpec().build());
        return view(kube, ns, new Workloads.Found(scaled, null));
    }

    @DELETE
    @Path("/{name}")
    @Audit("workload.delete")
    @Operation(summary = "Delete a workload and its pods", description = "Its exposures go with it. Attached volumes are kept.")
    @APIResponse(responseCode = "204", description = "Deleted")
    public Response delete(@PathParam("name") String name, @QueryParam("namespace") String namespace) {
        String ns = current.namespace(namespace);
        KubernetesClient kube = current.kube();
        Workloads.Found found = Workloads.require(kube, ns, name);
        if (found.deployment() != null) {
            kube.resource(found.deployment()).delete();
        } else {
            kube.resource(found.pod()).delete();
            // Nothing owns them, unlike those of a Deployment: changing a single pod recreates it.
            Exposures.deleteOf(kube, ns, name);
        }
        return Response.noContent().build();
    }

    private WorkloadView view(KubernetesClient kube, String ns, Workloads.Found found) {
        List<Service> services = kube.services().inNamespace(ns).list().getItems();
        String node = Exposed.nodeAddress(config);
        return found.deployment() != null
                ? WorkloadDtos.view(found.deployment(), kube.pods().inNamespace(ns).list().getItems(), services, node)
                : WorkloadDtos.view(found.pod(), services, node);
    }

    private static void apply(PodSpec spec, UpdateWorkload body) {
        Container container = spec.getContainers().get(0);
        if (body.image() != null) {
            container.setImage(body.image());
        }
        if (body.env() != null) {
            // The variables read from a Secret or ConfigMap are not shown: do not drop them silently.
            List<EnvVar> env = new ArrayList<>(container.getEnv() == null ? List.of() : container.getEnv());
            env.removeIf(e -> e.getValueFrom() == null || body.env().containsKey(e.getName()));
            env.addAll(env(body.env()));
            container.setEnv(env);
        }
        if (body.cpu() != null || body.memory() != null) {
            Map<String, Quantity> requests = container.getResources() == null || container.getResources().getRequests() == null
                    ? Map.of() : container.getResources().getRequests();
            container.setResources(resources(
                    body.cpu() != null ? body.cpu() : requests.getOrDefault("cpu", new Quantity(DEFAULT_CPU)).toString(),
                    body.memory() != null ? body.memory()
                            : requests.getOrDefault("memory", new Quantity(DEFAULT_MEMORY)).toString()));
        }
    }

    private static ResourceRequirements resources(String cpu, String memory) {
        Quantity request = new Quantity(cpu);
        boolean aboveBurst = Quantity.getAmountInBytes(request).compareTo(Quantity.getAmountInBytes(CPU_BURST)) > 0;
        return new ResourceRequirementsBuilder()
                .addToRequests("cpu", request).addToRequests("memory", new Quantity(memory))
                .addToLimits("cpu", aboveBurst ? request : CPU_BURST).addToLimits("memory", new Quantity(memory))
                .build();
    }

    private static List<EnvVar> env(Map<String, String> env) {
        return env == null ? List.of() : env.entrySet().stream()
                .map(e -> new EnvVarBuilder().withName(e.getKey()).withValue(e.getValue()).build()).toList();
    }

    private static Map<String, BigDecimal> times(Map<String, BigDecimal> amounts, int factor) {
        Map<String, BigDecimal> result = new LinkedHashMap<>();
        amounts.forEach((k, v) -> result.put(k, v.multiply(BigDecimal.valueOf(factor))));
        return result;
    }

    private static Map<String, BigDecimal> minus(Map<String, BigDecimal> a, Map<String, BigDecimal> b) {
        Map<String, BigDecimal> result = new LinkedHashMap<>();
        a.forEach((k, v) -> result.put(k, v.subtract(b.getOrDefault(k, BigDecimal.ZERO))));
        return result;
    }

    /** Only what increases is checked: using less is always allowed, even over the quota. */
    static void checkQuota(KubernetesClient kube, String ns, int pods, Map<String, BigDecimal> amounts) {
        Map<String, Quantity> request = new LinkedHashMap<>();
        if (pods > 0) {
            request.put("pods", new Quantity(String.valueOf(pods)));
        }
        for (String key : List.of("requests.cpu", "requests.memory", "limits.memory")) {
            BigDecimal amount = amounts.getOrDefault(key, BigDecimal.ZERO);
            if (amount.signum() > 0) {
                request.put(key, "requests.cpu".equals(key) ? Amounts.millicores(amount)
                        : new Quantity(Amounts.mebibytes(amount)));
            }
        }
        QuotaPreflight.check(kube, ns, request);
    }

    private static String mountPath(Mount m) {
        return m.mountPath() == null ? WorkloadVolumes.defaultMountPath(m.name()) : m.mountPath();
    }

    private static String protocol(Port p) {
        return p.protocol() == null ? "TCP" : p.protocol();
    }

    private static boolean validReplicas(Integer replicas) {
        return replicas != null && replicas >= 0 && replicas <= MAX_REPLICAS;
    }

    private static void validate(CreateWorkload body) {
        if (body == null) {
            throw ApiException.invalid("Corps de requête manquant.");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        if (body.name() == null || !Names.NAME.matcher(body.name()).matches()) {
            fields.put("name", Names.NAME_MESSAGE);
        }
        if (body.kind() == null) {
            fields.put("kind", "Type attendu : Pod ou Deployment.");
        }
        if (body.image() == null) {
            fields.put("image", "Image manquante.");
        }
        if (body.kind() == Kind.Pod && body.replicas() != null && body.replicas() != 1) {
            fields.put("replicas", "Un pod seul n'a pas de réplicas : choisissez un Deployment.");
        } else if (body.replicas() != null && !validReplicas(body.replicas())) {
            fields.put("replicas", "Nombre de réplicas entre 0 et " + MAX_REPLICAS + ".");
        }
        checkCommon(body.image(), body.env(), body.cpu(), body.memory(), fields);
        Set<String> ports = new HashSet<>();
        for (Port p : body.ports() == null ? List.<Port>of() : body.ports()) {
            if (p == null || p.port() == null || p.port() < 1 || p.port() > 65535
                    || !Set.of("TCP", "UDP").contains(protocol(p)) || !ports.add(p.port() + protocol(p))) {
                fields.put("ports", "Port invalide ou en double : de 1 à 65535, TCP ou UDP.");
            }
        }
        Set<String> names = new HashSet<>();
        Set<String> paths = new HashSet<>();
        for (Mount m : body.volumes() == null ? List.<Mount>of() : body.volumes()) {
            if (m == null || !Names.validVolume(m.name()) || !names.add(m.name())) {
                fields.put("volumes", "Nom de volume invalide ou en double.");
            } else if (!WorkloadVolumes.validMountPath(mountPath(m)) || !paths.add(mountPath(m))) {
                fields.put("volumes", WorkloadVolumes.MOUNT_PATH_MESSAGE);
            }
        }
        Names.checkSecurityGroups(body.securityGroups(), fields);
        Names.throwIfInvalid(fields);
    }

    private static void validate(UpdateWorkload body) {
        if (body == null || body.image() == null && body.env() == null && body.cpu() == null && body.memory() == null) {
            throw ApiException.invalid("Rien à modifier : image, env, cpu ou memory attendu.");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        checkCommon(body.image(), body.env(), body.cpu(), body.memory(), fields);
        Names.throwIfInvalid(fields);
    }

    private static void checkCommon(String image, Map<String, String> env, String cpu, String memory,
            Map<String, Object> fields) {
        if (image != null && !IMAGE.matcher(image).matches()) {
            fields.put("image", "Image invalide (ex. docker.io/library/nginx:1.29-alpine).");
        }
        if (env != null) {
            env.forEach((k, v) -> {
                if (k == null || v == null || !ENV_NAME.matcher(k).matches()) {
                    fields.put("env", "Variable d'environnement invalide : " + k + ".");
                }
            });
        }
        if (cpu != null && (!CPU.matcher(cpu).matches() || QuotaErrors.amount(cpu).signum() <= 0)) {
            fields.put("cpu", "CPU invalide (ex. 250m, 1 ou 0.5).");
        }
        if (memory != null && (!MEMORY.matcher(memory).matches()
                || QuotaErrors.amount(memory).compareTo(MIN_MEMORY) < 0)) {
            fields.put("memory", "Mémoire invalide : en Mi ou Gi, 8Mi au moins (ex. 256Mi).");
        }
    }
}
