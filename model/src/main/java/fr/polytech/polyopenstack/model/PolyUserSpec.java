package fr.polytech.polyopenstack.model;

import io.fabric8.generator.annotation.Pattern;
import io.fabric8.generator.annotation.Required;

public class PolyUserSpec {

    public enum Role { user, admin }

    public String displayName;

    @Required
    public Role role = Role.user;

    public boolean suspended;

    /** Ignored when {@code role == admin}. */
    public Quota quota;

    public static class Quota {
        public Integer vms;
        public Integer pods;
        @Pattern("^[0-9]+(\\.[0-9]+)?m?$")
        public String cpu;
        @Pattern("^[0-9]+(Ki|Mi|Gi|Ti)?$")
        public String memory;
        @Pattern("^[0-9]+(Ki|Mi|Gi|Ti)?$")
        public String storage;
        public Integer volumes;
        public Integer nodePorts;
    }
}
