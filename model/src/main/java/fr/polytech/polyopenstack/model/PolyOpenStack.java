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
    /** On the cluster instancetypes offered as flavors (docs/adr/0012). */
    public static final String LABEL_FLAVOR = GROUP + "/flavor";
    /** On the DataSources of the image catalog (docs/adr/0012). */
    public static final String LABEL_IMAGE = GROUP + "/image";
    public static final String ANNOTATION_DISPLAY_NAME = GROUP + "/display-name";
    /** Login of the image's cloud-init default user, shown to the user for SSH. */
    public static final String ANNOTATION_DEFAULT_USER = GROUP + "/default-user";
    /**
     * Namespace label read by KubeVirt: ratio of the virt-launcher memory limit to its request
     * when the namespace quota limits memory (docs/adr/0021).
     */
    public static final String AUTO_MEMORY_LIMITS_RATIO = "alpha.kubevirt.io/auto-memory-limits-ratio";

    public static final String FINALIZER_CLEANUP = GROUP + "/cleanup";

    /** Objects the controller writes (docs/ARCHITECTURE.md, sections 8.3 and 10.1). */
    public static final String QUOTA_NAME = "polyopenstack-quota";
    public static final String LIMIT_RANGE_NAME = "polyopenstack-defaults";
    public static final String USER_ROLE_BINDING = "polyopenstack-user";
    public static final String USER_CLUSTER_ROLE = "polyopenstack-user";
    public static final String ADMIN_CLUSTER_ROLE = "polyopenstack-admin";
    public static final String IMAGE_CLONE_ROLE = "polyopenstack-image-clone";
    public static final String BASELINE_POLICY = "polyopenstack-baseline";
    public static final String KUBECONFIG_SECRET = "polyopenstack-kubeconfig";
    /** Key of the kubeconfig file in the kubeconfig Secrets. */
    public static final String KUBECONFIG_KEY = "kubeconfig";

    /**
     * Valid account name, 2 to 31 characters: {@code user-<name>} must be a valid namespace name
     * (a DNS label, which cannot end with '-').
     */
    public static final String USERNAME_PATTERN = "^[a-z][a-z0-9-]{0,29}[a-z0-9]$";

    private PolyOpenStack() {
    }

    public static String userNamespace(String username) {
        return USER_NAMESPACE_PREFIX + username;
    }

    public static String kubernetesUser(String username) {
        return K8S_USER_PREFIX + username;
    }

    /** Kubernetes group of an account, carried by its certificate and by impersonation. */
    public static String kubernetesGroup(PolyUserSpec.Role role) {
        return role == PolyUserSpec.Role.admin ? GROUP_ADMINS : GROUP_USERS;
    }

    /** The account owning a tenant namespace, or null if it is not one. */
    public static String namespaceOwner(String namespace) {
        return namespace != null && namespace.startsWith(USER_NAMESPACE_PREFIX)
                ? namespace.substring(USER_NAMESPACE_PREFIX.length()) : null;
    }

    public static String tenantPolicy(String username) {
        return "polyopenstack-tenant-" + username;
    }

    public static String adminClusterRoleBinding(String username) {
        return "polyopenstack-admin-" + username;
    }

    public static String imageCloneRoleBinding(String username) {
        return "polyopenstack-image-clone-" + username;
    }

    /** Admins have no namespace: their kubeconfig lives in the system namespace. */
    public static String adminKubeconfigSecret(String username) {
        return KUBECONFIG_SECRET + "-" + username;
    }
}
