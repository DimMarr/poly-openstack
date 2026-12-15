package fr.polytech.polyopenstack.operator;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.time.Duration;

/** Controller settings, set by the Helm chart through environment variables. */
@ConfigMapping(prefix = "polyopenstack")
public interface OperatorConfig {

    Kube kube();

    /** Defaults of the {@code polyopenstack-defaults} LimitRange written in each tenant namespace. */
    LimitRange limitRange();

    /** Quota of the fields a PolyUser leaves empty (chart value {@code defaultQuota}). */
    DefaultQuota defaultQuota();

    Credentials credentials();

    /**
     * Write the controller's objects with server-side apply (true in production). The tests turn
     * it off: the mock API server does not implement it.
     */
    @WithDefault("true")
    boolean serverSideApply();

    /** Period of the drift repair: every account is reconciled again after this delay. */
    @WithDefault("10m")
    Duration resyncPeriod();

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

    interface DefaultQuota {
        @WithDefault("2")
        int vms();

        @WithDefault("10")
        int pods();

        @WithDefault("2")
        String cpu();

        @WithDefault("2Gi")
        String memory();

        @WithDefault("10Gi")
        String storage();

        @WithDefault("5")
        int volumes();

        @WithDefault("3")
        int nodePorts();
    }

    /** docs/adr/0006-user-credentials-x509-csr.md */
    interface Credentials {
        /** Certificate lifetime requested in the CSR. */
        @WithDefault("90d")
        Duration validity();

        /** A certificate is renewed when it expires within this delay. */
        @WithDefault("30d")
        Duration renewBefore();

        /** How long to wait for kube-controller-manager to sign an approved CSR. */
        @WithDefault("30s")
        Duration signingTimeout();
    }
}
