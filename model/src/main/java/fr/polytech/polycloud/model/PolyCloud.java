package fr.polytech.polycloud.model;

/**
 * Kubernetes naming and labelling conventions shared by the controller and the API
 * (see docs/ARCHITECTURE.md, section 7).
 */
public final class PolyCloud {

    public static final String GROUP = "polycloud.polytech.fr";

    public static final String SYSTEM_NAMESPACE = "polycloud-system";
    public static final String IMAGES_NAMESPACE = "polycloud-images";
    public static final String USER_NAMESPACE_PREFIX = "user-";

    public static final String K8S_USER_PREFIX = "polycloud:";
    public static final String GROUP_USERS = "polycloud:users";
    public static final String GROUP_ADMINS = "polycloud:admins";

    public static final String LABEL_MANAGED_BY = "app.kubernetes.io/managed-by";
    public static final String MANAGED_BY_VALUE = "polycloud";
    public static final String LABEL_OWNER = GROUP + "/owner";
    public static final String LABEL_WORKLOAD = GROUP + "/workload";
    public static final String LABEL_PROTECTED = GROUP + "/protected";
    public static final String LABEL_SECURITY_GROUP_PREFIX = GROUP + "/sg-";

    public static final String FINALIZER_CLEANUP = GROUP + "/cleanup";

    /** Valid account name: must also form a valid namespace name once prefixed. */
    public static final String USERNAME_PATTERN = "^[a-z][a-z0-9-]{1,30}$";

    private PolyCloud() {
    }

    public static String userNamespace(String username) {
        return USER_NAMESPACE_PREFIX + username;
    }

    public static String kubernetesUser(String username) {
        return K8S_USER_PREFIX + username;
    }
}
