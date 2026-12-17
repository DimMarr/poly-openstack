package fr.polytech.polyopenstack.api.workloads;

import fr.polytech.polyopenstack.api.resources.Labels;
import fr.polytech.polyopenstack.api.resources.Labels.Effect;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;

/**
 * Changes a label of a workload's pods (docs/adr/0023): in place for a single pod; a Deployment
 * replaces its pods, as for any change of its template.
 */
public final class WorkloadLabels {

    private static final PatchContext MERGE = PatchContext.of(PatchType.JSON_MERGE);

    private WorkloadLabels() {
    }

    /** @param value null to remove the label */
    public static Effect set(KubernetesClient kube, String ns, String name, String key, String value) {
        Workloads.Found found = Workloads.require(kube, ns, name);
        if (found.pod() != null) {
            kube.pods().inNamespace(ns).withName(name).patch(MERGE, Labels.patch(key, value));
            return Effect.LIVE;
        }
        var spec = found.deployment().getSpec();
        boolean stopped = spec.getReplicas() != null && spec.getReplicas() == 0;
        boolean recreate = spec.getStrategy() != null && "Recreate".equals(spec.getStrategy().getType());
        if (!stopped && !recreate) {
            // Rolling update: one extra pod.
            WorkloadsResource.checkQuota(kube, ns, 1, Workloads.perPod(found.spec()));
        }
        kube.apps().deployments().inNamespace(ns).withName(name).patch(MERGE, Labels.templatePatch(key, value));
        return stopped ? Effect.NEXT_START : Effect.ROLLOUT;
    }
}
