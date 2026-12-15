package fr.polytech.polyopenstack.model;

import io.fabric8.generator.annotation.Default;
import io.fabric8.generator.annotation.Min;
import io.fabric8.generator.annotation.Pattern;
import io.fabric8.generator.annotation.Required;
import io.fabric8.generator.annotation.Size;

public class PolyUserSpec {

    public enum Role { user, admin }

    /** CPU quantity: whole or decimal cores, or millicores ({@code 2}, {@code 0.5}, {@code 500m}). */
    public static final String CPU_PATTERN = "^([0-9]+(\\.[0-9]+)?|[0-9]+m)$";
    /** Memory or storage quantity in bytes or binary units ({@code 512Mi}, {@code 2Gi}). */
    public static final String BYTES_PATTERN = "^[0-9]+(Ki|Mi|Gi|Ti)?$";

    @Size(max = 100)
    public String displayName;

    @Required
    @Default("user")
    public Role role = Role.user;

    /** Removes the user's rights and refuses console logins, without deleting anything. */
    public boolean suspended;

    /**
     * Ignored when {@code role == admin}. A missing field takes the default of the installation
     * (chart value {@code defaultQuota}).
     */
    public Quota quota;

    public static class Quota {
        /** {@code count/virtualmachines.kubevirt.io} */
        @Min(0)
        public Integer vms;
        /** {@code pods}, virt-launcher and CDI pods included */
        @Min(0)
        public Integer pods;
        /** {@code requests.cpu} */
        @Pattern(CPU_PATTERN)
        public String cpu;
        /** {@code requests.memory} and {@code limits.memory} */
        @Pattern(BYTES_PATTERN)
        public String memory;
        /** {@code requests.storage} */
        @Pattern(BYTES_PATTERN)
        public String storage;
        /** {@code persistentvolumeclaims} */
        @Min(0)
        public Integer volumes;
        /** {@code services.nodeports} */
        @Min(0)
        public Integer nodePorts;
    }
}
