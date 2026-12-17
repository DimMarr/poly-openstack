package fr.polytech.polyopenstack.api;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.time.Duration;

@ConfigMapping(prefix = "polyopenstack")
public interface ApiConfig {

    Auth auth();

    Accounts accounts();

    Kube kube();

    Maintenance maintenance();

    Vms vms();

    interface Vms {
        /** StorageClass of the root disks cloned from the images (docs/adr/0007). */
        String storageClass();

        /** Size of a VM's root disk; at least the virtual size of every image. */
        String rootDiskSize();

        /** virt-launcher memory request on top of the guest memory (docs/adr/0011). */
        String launcherMemoryOverhead();

        /** virt-launcher CPU request per guest vCPU. */
        String launcherCpuPerVcpu();
    }

    interface Kube {
        /** API server URL written into kubeconfig files (set by the chart). */
        String publicUrl();
    }

    interface Maintenance {
        /** Period of {@code AccountMaintenance}, a scheduler expression such as {@code 10m}. */
        String interval();
    }

    interface Auth {
        String cookieName();

        Duration sessionDuration();

        @WithDefault("true")
        boolean cookieSecure();

        /** Failed logins of one account within {@link #failedLoginWindow()} before refusing (429). */
        int maxFailedLogins();

        Duration failedLoginWindow();
    }

    interface Accounts {
        /** How long a deleted account name stays reserved (docs/adr/0006). */
        Duration nameReuseDelay();

        int minPasswordLength();
    }
}
