package fr.polytech.polyopenstack.model;

/**
 * Kubernetes naming and labelling conventions shared by the controller and the API
 * (see docs/ARCHITECTURE.md, section 7).
 */
public final class PolyOpenStack {

    public static final String GROUP = "polyopenstack.polytech.fr";

    public static final String SYSTEM_NAMESPACE = "polyopenstack-system";
    public static final String IMAGES_NAMESPACE = "polyopenstack-images";
    public static final String USER_NAMESPACE_PREFIX = "user-";

    public static final String K8S_USER_PREFIX = "polyopenstack:";
    public static final String GROUP_USERS = "polyopenstack:users";
    public static final String GROUP_ADMINS = "polyopenstack:admins";

    public static final String LABEL_MANAGED_BY = "app.kubernetes.io/managed-by";
    public static final String MANAGED_BY_VALUE = "polyopenstack";
    public static final String LABEL_OWNER = GROUP + "/owner";
    public static final String LABEL_WORKLOAD = GROUP + "/workload";
    public static final String LABEL_PROTECTED = GROUP + "/protected";
    public static final String LABEL_SECURITY_GROUP_PREFIX = GROUP + "/sg-";

    public static final String FINALIZER_CLEANUP = GROUP + "/cleanup";

    /** Valid account name: must also form a valid namespace name once prefixed. */
    public static final String USERNAME_PATTERN = "^[a-z][a-z0-9-]{1,30}$";

    private PolyOpenStack() {
    }

    public static String userNamespace(String username) {
        return USER_NAMESPACE_PREFIX + username;
    }

    public static String kubernetesUser(String username) {
        return K8S_USER_PREFIX + username;
    }
}
