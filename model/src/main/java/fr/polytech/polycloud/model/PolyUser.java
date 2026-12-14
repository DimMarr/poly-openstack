package fr.polytech.polycloud.model;

import io.fabric8.kubernetes.api.model.Namespaced;
import io.fabric8.kubernetes.client.CustomResource;
import io.fabric8.kubernetes.model.annotation.Group;
import io.fabric8.kubernetes.model.annotation.ShortNames;
import io.fabric8.kubernetes.model.annotation.Version;

/**
 * A PolyCloud account. Cluster-scoped: it intentionally does not implement {@link Namespaced}.
 */
@Group(PolyCloud.GROUP)
@Version("v1")
@ShortNames("pu")
public class PolyUser extends CustomResource<PolyUserSpec, PolyUserStatus> {
}
