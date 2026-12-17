package fr.polytech.polyopenstack.api.network;

import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.api.network.NetworkDtos.Rule;
import fr.polytech.polyopenstack.api.network.NetworkDtos.SecurityGroupView;
import fr.polytech.polyopenstack.api.network.NetworkDtos.Source;
import fr.polytech.polyopenstack.api.resources.Labels;
import fr.polytech.polyopenstack.api.resources.Names;
import fr.polytech.polyopenstack.api.resources.Target;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import io.cilium.v2.CiliumNetworkPolicy;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Security groups as {@code CiliumNetworkPolicy} objects named {@code sg-<name>} (docs/ARCHITECTURE.md
 * section 10.2, docs/adr/0023). A group selects the pods labelled {@code sg-<name>=true}, except one
 * created with an exposure, which selects the exposed workload. Every call reads Kubernetes as the user.
 */
public final class SecurityGroups {

    static final String PREFIX = "sg-";
    private static final ResourceDefinitionContext CONTEXT =
            ResourceDefinitionContext.fromResourceType(CiliumNetworkPolicy.class);
    private static final String ANY = "ANY";

    private SecurityGroups() {
    }

    /** What a policy says, as far as the console can show it. */
    record Parsed(Map<String, String> selector, List<Rule> rules, boolean custom) {
    }

    static NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList,
            Resource<GenericKubernetesResource>> policies(KubernetesClient kube, String ns) {
        return kube.genericKubernetesResources(CONTEXT).inNamespace(ns);
    }

    static List<GenericKubernetesResource> list(KubernetesClient kube, String ns) {
        return policies(kube, ns).list().getItems().stream()
                .filter(p -> p.getMetadata().getName().startsWith(PREFIX))
                .sorted(Comparator.comparing(p -> p.getMetadata().getName())).toList();
    }

    /** The group, or null. Only {@code sg-*} policies can be reached: never the baseline. */
    static GenericKubernetesResource find(KubernetesClient kube, String ns, String name) {
        return Names.validSecurityGroup(name) ? policies(kube, ns).withName(PREFIX + name).get() : null;
    }

    static GenericKubernetesResource require(KubernetesClient kube, String ns, String name) {
        GenericKubernetesResource policy = find(kube, ns, name);
        if (policy == null) {
            throw new ApiException(404, "NOT_FOUND", "Groupe de sécurité introuvable.");
        }
        return policy;
    }

    /** For a change. Kubernetes refuses it to users (ValidatingAdmissionPolicy), but not to admins. */
    static GenericKubernetesResource requireUnprotected(KubernetesClient kube, String ns, String name) {
        GenericKubernetesResource policy = require(kube, ns, name);
        Map<String, String> labels = policy.getMetadata().getLabels();
        if (labels != null && "true".equals(labels.get(PolyOpenStack.LABEL_PROTECTED))) {
            throw new ApiException(403, "FORBIDDEN", "Cette politique réseau est gérée par Poly-OpenStack.");
        }
        return policy;
    }

    /**
     * Checks the groups given to a new VM or workload. The label of a group that does not exist
     * would open nothing now, and would silently open ports if the group were created later.
     */
    public static void requireAttachable(KubernetesClient kube, String ns, List<String> names) {
        for (String name : names) {
            GenericKubernetesResource policy = find(kube, ns, name);
            if (policy == null) {
                throw ApiException.invalid("securityGroups", "Groupe de sécurité inconnu : " + name + ".");
            }
            if (!attachable(policy, name)) {
                throw ApiException.invalid("securityGroups", notAttachable(name));
            }
        }
    }

    static boolean attachable(GenericKubernetesResource policy, String name) {
        return parse(policy).selector().equals(Map.of(label(name), "true"));
    }

    static String notAttachable(String name) {
        return "Le groupe " + name + " ne peut pas être attaché : il est lié à une exposition ou sélectionne "
                + "lui-même ses cibles.";
    }

    static String label(String name) {
        return PolyOpenStack.LABEL_SECURITY_GROUP_PREFIX + name;
    }

    static GenericKubernetesResource policy(String ns, String name, Map<String, String> selector, List<Rule> rules,
            OwnerReference owner) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("endpointSelector", Map.of("matchLabels", selector));
        spec.put("ingress", ingress(rules));
        return new GenericKubernetesResourceBuilder()
                .withApiVersion(HasMetadata.getApiVersion(CiliumNetworkPolicy.class))
                .withKind(HasMetadata.getKind(CiliumNetworkPolicy.class))
                .withMetadata(new ObjectMetaBuilder().withName(PREFIX + name).withNamespace(ns).withLabels(Labels.of(ns))
                        .withOwnerReferences(owner == null ? List.of() : List.of(owner)).build())
                .addToAdditionalProperties("spec", spec)
                .build();
    }

    /** One ingress entry per rule. */
    static List<Object> ingress(List<Rule> rules) {
        List<Object> ingress = new ArrayList<>();
        for (Rule rule : rules) {
            Map<String, Object> entry = new LinkedHashMap<>();
            if (rule.source() == Source.namespace) {
                // An empty selector in a namespaced policy means its own namespace.
                entry.put("fromEndpoints", List.of(Map.of()));
            } else {
                entry.put("fromEntities", List.of("world"));
            }
            entry.put("toPorts", List.of(Map.of("ports", List.of(
                    Map.of("port", String.valueOf(rule.port()), "protocol", rule.protocol())))));
            ingress.add(entry);
        }
        return ingress;
    }

    static Parsed parse(GenericKubernetesResource policy) {
        Map<?, ?> spec = policy.get("spec") instanceof Map<?, ?> m ? m : Map.of();
        boolean custom = !Set.of("endpointSelector", "ingress").equals(spec.keySet())
                || policy.getAdditionalProperties().containsKey("specs");

        Map<String, String> selector = new LinkedHashMap<>();
        if (spec.get("endpointSelector") instanceof Map<?, ?> s) {
            custom |= !Set.of("matchLabels").containsAll(s.keySet());
            if (s.get("matchLabels") instanceof Map<?, ?> labels) {
                labels.forEach((k, v) -> selector.put(String.valueOf(k).replaceFirst("^(k8s|any):", ""), String.valueOf(v)));
            }
        }

        List<Rule> rules = new ArrayList<>();
        for (Object entry : items(spec.get("ingress"))) {
            custom |= !(entry instanceof Map<?, ?> e) || !rules(e, rules);
        }
        return new Parsed(selector, rules, custom);
    }

    /** Adds the rules of an ingress entry; false if it says something else as well. */
    private static boolean rules(Map<?, ?> entry, List<Rule> rules) {
        Source source;
        if (Set.of("fromEntities", "toPorts").equals(entry.keySet())
                && List.of("world").equals(entry.get("fromEntities"))) {
            source = Source.world;
        } else if (Set.of("fromEndpoints", "toPorts").equals(entry.keySet())
                && List.of(Map.of()).equals(entry.get("fromEndpoints"))) {
            source = Source.namespace;
        } else {
            return false;
        }
        boolean complete = true;
        for (Object toPort : items(entry.get("toPorts"))) {
            if (!(toPort instanceof Map<?, ?> t) || !Set.of("ports").equals(t.keySet())) {
                complete = false; // e.g. HTTP rules: the port is only partly open
                continue;
            }
            for (Object p : items(t.get("ports"))) {
                Integer number = p instanceof Map<?, ?> port && Set.of("port", "protocol").containsAll(port.keySet())
                        ? port(port.get("port")) : null;
                if (number == null) {
                    complete = false; // a named port or a range
                    continue;
                }
                Object protocol = ((Map<?, ?>) p).get("protocol");
                rules.add(new Rule(number, protocol == null ? ANY : protocol.toString(), source));
            }
        }
        return complete;
    }

    private static Integer port(Object value) {
        try {
            int port = Integer.parseInt(String.valueOf(value));
            return port >= 1 && port <= 65535 ? port : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static List<?> items(Object value) {
        return value instanceof List<?> l ? l : List.of();
    }

    static SecurityGroupView view(GenericKubernetesResource policy, Members members) {
        Parsed parsed = parse(policy);
        return new SecurityGroupView(policy.getMetadata().getName().substring(PREFIX.length()),
                policy.getMetadata().getNamespace(), parsed.rules(),
                members.matching(parsed.selector()).stream().map(Members.Member::target).toList(),
                exposureOf(policy), parsed.custom(), policy.getMetadata().getCreationTimestamp());
    }

    /** Name of the exposure a group was created with, or null. */
    static String exposureOf(GenericKubernetesResource policy) {
        List<OwnerReference> owners = policy.getMetadata().getOwnerReferences();
        return owners == null ? null : owners.stream().filter(o -> "Service".equals(o.getKind()))
                .map(OwnerReference::getName).findFirst().orElse(null);
    }

    /** Whether one of the groups opens a port of pods with these labels to the outside. */
    static boolean open(List<Parsed> groups, Map<String, String> podLabels, int port, String protocol) {
        return groups.stream().filter(g -> podLabels.entrySet().containsAll(g.selector().entrySet()))
                .flatMap(g -> g.rules().stream())
                .anyMatch(r -> r.source() == Source.world && r.port() == port
                        && (ANY.equals(r.protocol()) || protocol.equals(r.protocol())));
    }
}
