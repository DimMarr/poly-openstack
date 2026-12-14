package fr.polytech.polyopenstack.operator;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

/** Controller settings, set by the Helm chart through environment variables. */
@ConfigMapping(prefix = "polyopenstack")
public interface OperatorConfig {

    Kube kube();

    /** Defaults of the {@code polyopenstack-defaults} LimitRange written in each tenant namespace. */
    LimitRange limitRange();

    interface Kube {
        /** API server URL written into the kubeconfig files ({@code POLYOPENSTACK_KUBE_PUBLIC_URL}). */
        String publicUrl();
    }

    interface LimitRange {
        @WithDefault("100m")
        String defaultRequestCpu();

        @WithDefault("128Mi")
        String defaultRequestMemory();

        @WithDefault("500m")
        String defaultCpu();

        @WithDefault("256Mi")
        String defaultMemory();
    }
}
