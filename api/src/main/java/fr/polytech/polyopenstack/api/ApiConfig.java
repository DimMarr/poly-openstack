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
