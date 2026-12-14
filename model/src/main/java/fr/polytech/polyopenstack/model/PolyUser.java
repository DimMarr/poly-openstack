package fr.polytech.polyopenstack.model;

import io.fabric8.kubernetes.api.model.Namespaced;
import io.fabric8.kubernetes.client.CustomResource;
import io.fabric8.kubernetes.model.annotation.Group;
import io.fabric8.kubernetes.model.annotation.ShortNames;
import io.fabric8.kubernetes.model.annotation.Version;

/**
 * A PolyOpenStack account. Cluster-scoped: it intentionally does not implement {@link Namespaced}.
 */
@Group(PolyOpenStack.GROUP)
@Version("v1")
@ShortNames("pu")
public class PolyUser extends CustomResource<PolyUserSpec, PolyUserStatus> {
}
