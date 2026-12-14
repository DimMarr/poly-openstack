package fr.polytech.polyopenstack.operator;

import fr.polytech.polyopenstack.model.PolyUser;
import io.javaoperatorsdk.operator.api.reconciler.Context;
import io.javaoperatorsdk.operator.api.reconciler.ControllerConfiguration;
import io.javaoperatorsdk.operator.api.reconciler.Reconciler;
import io.javaoperatorsdk.operator.api.reconciler.UpdateControl;

/**
 * Materialises a {@link PolyUser}: namespace, quota, limit range, RBAC, network policies and
 * kubeconfig (docs/ARCHITECTURE.md, section 8.3). Every step must be idempotent.
 */
@ControllerConfiguration
public class PolyUserReconciler implements Reconciler<PolyUser> {

    @Override
    public UpdateControl<PolyUser> reconcile(PolyUser user, Context<PolyUser> context) {
        // TODO(step 2 of the implementation plan): namespace, ResourceQuota, LimitRange,
        //  RoleBinding, tenant network policies, then credentials (step 3).
        return UpdateControl.noUpdate();
    }
}
