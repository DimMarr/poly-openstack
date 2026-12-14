package fr.polytech.polyopenstack.operator;

import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserStatus;
import io.javaoperatorsdk.operator.api.reconciler.Context;
import io.javaoperatorsdk.operator.api.reconciler.ControllerConfiguration;
import io.javaoperatorsdk.operator.api.reconciler.Reconciler;
import io.javaoperatorsdk.operator.api.reconciler.UpdateControl;
import org.jboss.logging.Logger;

/**
 * Materialises a {@link PolyUser}: namespace, quota, limit range, RBAC, network policies and
 * kubeconfig (docs/ARCHITECTURE.md, section 8.3). Every step must be idempotent.
 */
@ControllerConfiguration
public class PolyUserReconciler implements Reconciler<PolyUser> {

    private static final Logger LOG = Logger.getLogger(PolyUserReconciler.class);

    final OperatorConfig config;

    public PolyUserReconciler(OperatorConfig config) {
        this.config = config;
    }

    @Override
    public UpdateControl<PolyUser> reconcile(PolyUser user, Context<PolyUser> context) {
        LOG.infof("Reconciling PolyUser %s (generation %d)", user.getMetadata().getName(),
                user.getMetadata().getGeneration());
        // TODO(step 2 of the implementation plan): namespace, ResourceQuota, LimitRange,
        //  RoleBinding, tenant network policies, then credentials (step 3).

        // Step 7: report which generation was seen. Phase stays Pending until the steps above exist.
        PolyUserStatus status = user.getStatus() != null ? user.getStatus() : new PolyUserStatus();
        status.observedGeneration = user.getMetadata().getGeneration();
        user.setStatus(status);
        return UpdateControl.patchStatus(user);
    }
}
