package fr.polytech.polyopenstack.operator;

import static fr.polytech.polyopenstack.model.PolyOpenStack.*;

import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec;
import fr.polytech.polyopenstack.model.PolyUserStatus;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.rbac.ClusterRoleBinding;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.javaoperatorsdk.operator.api.reconciler.Cleaner;
import io.javaoperatorsdk.operator.api.reconciler.Context;
import io.javaoperatorsdk.operator.api.reconciler.ControllerConfiguration;
import io.javaoperatorsdk.operator.api.reconciler.DeleteControl;
import io.javaoperatorsdk.operator.api.reconciler.Reconciler;
import io.javaoperatorsdk.operator.api.reconciler.UpdateControl;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * Materialises a {@link PolyUser}: namespace, quota, limit range, RBAC, network policies and
 * kubeconfig (docs/ARCHITECTURE.md, section 8.3). Every step is a server-side apply of the full
 * desired object, so a reconciliation can run any number of times. The finalizer removes what
 * garbage collection does not cover.
 */
@ControllerConfiguration(finalizerName = FINALIZER_CLEANUP, fieldManager = PolyUserReconciler.FIELD_MANAGER)
public class PolyUserReconciler implements Reconciler<PolyUser>, Cleaner<PolyUser> {

    private static final Logger LOG = Logger.getLogger(PolyUserReconciler.class);

    static final String FIELD_MANAGER = "polyopenstack-operator";
    static final Duration RETRY_AFTER_ERROR = Duration.ofSeconds(30);

    static final String ANNOTATION_NOT_AFTER = GROUP + "/certificate-not-after";
    static final String ANNOTATION_KUBE_GROUP = GROUP + "/kubernetes-group";
    static final String ANNOTATION_SERVER = GROUP + "/server";

    static final ResourceDefinitionContext CNP = new ResourceDefinitionContext.Builder()
            .withGroup("cilium.io").withVersion("v2").withKind("CiliumNetworkPolicy")
            .withPlural("ciliumnetworkpolicies").withNamespaced(true).build();
    static final ResourceDefinitionContext CCNP = new ResourceDefinitionContext.Builder()
            .withGroup("cilium.io").withVersion("v2").withKind("CiliumClusterwideNetworkPolicy")
            .withPlural("ciliumclusterwidenetworkpolicies").withNamespaced(false).build();

    final KubernetesClient client;
    final OperatorConfig config;
    final TenantObjects objects;
    final CredentialsIssuer issuer;

    public PolyUserReconciler(KubernetesClient client, OperatorConfig config, CredentialsIssuer issuer) {
        this.client = client;
        this.config = config;
        this.objects = new TenantObjects(config);
        this.issuer = issuer;
    }

    @FunctionalInterface
    interface Step {
        /** @return reason and message of the condition when the step succeeds */
        String[] run() throws Exception;
    }

    @Override
    public UpdateControl<PolyUser> reconcile(PolyUser user, Context<PolyUser> context) {
        String name = user.getMetadata().getName();
        if (user.getSpec() == null) {
            user.setSpec(new PolyUserSpec());
        }
        boolean admin = user.getSpec().role == PolyUserSpec.Role.admin;
        LOG.debugf("Reconciling PolyUser %s (%s, generation %d)", name, user.getSpec().role,
                user.getMetadata().getGeneration());

        Map<String, Step> steps = new LinkedHashMap<>();
        if (admin) {
            steps.put(Conditions.RBAC_READY, () -> adminRbac(user));
            steps.put(Conditions.CREDENTIALS_READY, () -> credentials(user, SYSTEM_NAMESPACE, adminKubeconfigSecret(name)));
        } else {
            steps.put(Conditions.NAMESPACE_READY, () -> namespace(user));
            steps.put(Conditions.QUOTA_READY, () -> quota(user));
            steps.put(Conditions.RBAC_READY, () -> userRbac(user));
            steps.put(Conditions.NETWORK_READY, () -> network(user));
            steps.put(Conditions.CREDENTIALS_READY, () -> credentials(user, userNamespace(name), KUBECONFIG_SECRET));
        }

        PolyUserStatus status = user.getStatus() != null ? user.getStatus() : new PolyUserStatus();
        user.setStatus(status);
        Conditions conditions = new Conditions(status, user.getMetadata().getGeneration());
        conditions.retainOnly(steps.keySet());
        String failure = null;
        for (Map.Entry<String, Step> step : steps.entrySet()) {
            if (failure != null) {
                conditions.set(step.getKey(), "Unknown", "Blocked", "Waits for an earlier step: " + failure);
                continue;
            }
            try {
                String[] result = step.getValue().run();
                conditions.set(step.getKey(), "True", result[0], result[1]);
            } catch (Exception e) {
                failure = step.getKey() + " failed: " + e.getMessage();
                LOG.warnf(e, "PolyUser %s: %s", name, failure);
                conditions.set(step.getKey(), "False", "Failed", String.valueOf(e.getMessage()));
            }
        }

        status.namespace = admin ? null : userNamespace(name);
        status.kubeconfigSecret = admin ? adminKubeconfigSecret(name) : KUBECONFIG_SECRET;
        status.phase = failure == null ? PolyUserStatus.Phase.Ready : PolyUserStatus.Phase.Error;
        status.message = failure;
        status.observedGeneration = user.getMetadata().getGeneration();
        return UpdateControl.patchStatus(user)
                .rescheduleAfter(failure == null ? config.resyncPeriod() : RETRY_AFTER_ERROR);
    }

    // -- user accounts ---------------------------------------------------------------------------

    String[] namespace(PolyUser user) {
        apply(objects.namespace(user));
        return new String[] {"Applied", "Namespace " + userNamespace(user.getMetadata().getName())};
    }

    String[] quota(PolyUser user) {
        apply(objects.resourceQuota(user));
        apply(objects.limitRange(user));
        return new String[] {"Applied", "ResourceQuota " + QUOTA_NAME + " and LimitRange " + LIMIT_RANGE_NAME};
    }

    String[] userRbac(PolyUser user) {
        delete(objects.adminClusterRoleBinding(user));
        apply(objects.imageCloneRoleBinding(user));
        RoleBinding binding = objects.userRoleBinding(user);
        if (user.getSpec().suspended) {
            delete(binding);
            return new String[] {"Suspended", "Account suspended: RoleBinding " + USER_ROLE_BINDING + " removed"};
        }
        apply(binding);
        return new String[] {"Applied", "RoleBinding " + USER_ROLE_BINDING + " to ClusterRole " + USER_CLUSTER_ROLE};
    }

    String[] network(PolyUser user) {
        apply(client.genericKubernetesResources(CCNP).resource(objects.tenantPolicy(user)));
        GenericKubernetesResource baseline = objects.baselinePolicy(user);
        apply(client.genericKubernetesResources(CNP).inNamespace(baseline.getMetadata().getNamespace()).resource(baseline));
        return new String[] {"Applied", "CiliumClusterwideNetworkPolicy " + tenantPolicy(user.getMetadata().getName())
                + " and CiliumNetworkPolicy " + BASELINE_POLICY};
    }

    // -- admin accounts --------------------------------------------------------------------------

    String[] adminRbac(PolyUser user) {
        String name = user.getMetadata().getName();
        // A former user keeps their namespace (owned by the account) but loses the namespaced binding.
        client.rbac().roleBindings().inNamespace(userNamespace(name)).withName(USER_ROLE_BINDING).delete();
        ClusterRoleBinding binding = objects.adminClusterRoleBinding(user);
        if (user.getSpec().suspended) {
            delete(binding);
            return new String[] {"Suspended", "Account suspended: ClusterRoleBinding " + adminClusterRoleBinding(name) + " removed"};
        }
        apply(binding);
        return new String[] {"Applied", "ClusterRoleBinding " + adminClusterRoleBinding(name) + " to ClusterRole " + ADMIN_CLUSTER_ROLE};
    }

    // -- credentials (section 9.3) ---------------------------------------------------------------

    String[] credentials(PolyUser user, String namespace, String secretName) throws Exception {
        String name = user.getMetadata().getName();
        boolean admin = user.getSpec().role == PolyUserSpec.Role.admin;
        String group = kubernetesGroup(user.getSpec().role);
        String server = config.kube().publicUrl();
        // The other role's kubeconfig, after a role change.
        if (admin) {
            client.secrets().inNamespace(userNamespace(name)).withName(KUBECONFIG_SECRET).delete();
        } else {
            client.secrets().inNamespace(SYSTEM_NAMESPACE).withName(adminKubeconfigSecret(name)).delete();
        }

        Secret existing = client.secrets().inNamespace(namespace).withName(secretName).get();
        String renewal = renewalReason(existing, group, server, Instant.now(), config.credentials().renewBefore());
        if (renewal == null) {
            Instant notAfter = Instant.parse(existing.getMetadata().getAnnotations().get(ANNOTATION_NOT_AFTER));
            user.getStatus().certificateNotAfter = notAfter.toString();
            return new String[] {"Valid", "Certificate valid until " + notAfter};
        }
        LOG.infof("Issuing a kubeconfig for %s: %s", name, renewal);
        CredentialsIssuer.Issued issued = issuer.issue(user, group, admin ? null : userNamespace(name));
        Secret secret = new SecretBuilder()
                .withMetadata(TenantObjects.metadata(user, secretName, namespace))
                .editMetadata()
                .addToAnnotations(ANNOTATION_NOT_AFTER, issued.notAfter().toString())
                .addToAnnotations(ANNOTATION_KUBE_GROUP, group)
                .addToAnnotations(ANNOTATION_SERVER, server)
                .endMetadata()
                .withType("Opaque")
                .addToData(KUBECONFIG_KEY, Base64.getEncoder().encodeToString(
                        issued.kubeconfig().getBytes(StandardCharsets.UTF_8)))
                .build();
        apply(secret);
        user.getStatus().certificateNotAfter = issued.notAfter().toString();
        return new String[] {"Issued", "Certificate issued (" + renewal + "), valid until " + issued.notAfter()};
    }

    /** @return why the kubeconfig must be (re)issued, or null if the current one is fine */
    static String renewalReason(Secret existing, String group, String server, Instant now, Duration renewBefore) {
        if (existing == null) {
            return "no kubeconfig yet";
        }
        Map<String, String> annotations = existing.getMetadata().getAnnotations();
        if (annotations == null || existing.getData() == null || !existing.getData().containsKey(KUBECONFIG_KEY)) {
            return "kubeconfig Secret incomplete";
        }
        if (!group.equals(annotations.get(ANNOTATION_KUBE_GROUP))) {
            return "role changed";
        }
        if (!server.equals(annotations.get(ANNOTATION_SERVER))) {
            return "API server URL changed";
        }
        Instant notAfter;
        try {
            notAfter = Instant.parse(annotations.get(ANNOTATION_NOT_AFTER));
        } catch (RuntimeException e) {
            return "unknown expiry";
        }
        if (notAfter.minus(renewBefore).isBefore(now)) {
            return "certificate expires on " + notAfter;
        }
        return null;
    }

    // -- deletion --------------------------------------------------------------------------------

    /**
     * Garbage collection follows the ownerReferences (namespace and its content, bindings,
     * policies, Secrets). The finalizer removes the cluster-scoped objects explicitly anyway, and
     * the CSRs, which carry no ownerReference.
     */
    @Override
    public DeleteControl cleanup(PolyUser user, Context<PolyUser> context) {
        String name = user.getMetadata().getName();
        LOG.infof("Cleaning up PolyUser %s", name);
        client.rbac().clusterRoleBindings().withName(adminClusterRoleBinding(name)).delete();
        client.genericKubernetesResources(CCNP).withName(tenantPolicy(name)).delete();
        client.secrets().inNamespace(SYSTEM_NAMESPACE).withName(adminKubeconfigSecret(name)).delete();
        issuer.deletePendingRequests(name);
        return DeleteControl.defaultDelete();
    }

    // -- helpers ---------------------------------------------------------------------------------

    private void apply(HasMetadata object) {
        apply(client.resource(object));
    }

    /** Writes the full desired object: server-side apply, which also drops fields no longer set. */
    private <T extends HasMetadata> void apply(Resource<T> resource) {
        if (config.serverSideApply()) {
            resource.fieldManager(FIELD_MANAGER).forceConflicts().serverSideApply();
        } else {
            resource.createOr(NonDeletingOperation::update);
        }
    }

    private void delete(HasMetadata object) {
        client.resource(object).delete();
    }
}
