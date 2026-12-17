package fr.polytech.polyopenstack.api.accounts;

import fr.polytech.polyopenstack.api.auth.CredentialStore;
import fr.polytech.polyopenstack.api.auth.PasswordHasher;
import fr.polytech.polyopenstack.api.auth.SessionStore;
import fr.polytech.polyopenstack.api.kube.PolyUsers;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import fr.polytech.polyopenstack.model.PolyUser;
import fr.polytech.polyopenstack.model.PolyUserSpec;
import io.agroal.api.AgroalDataSource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * Account housekeeping, safe with several replicas and idempotent:
 * <ul>
 * <li>initial admin (spec 9.5): if no admin PolyUser exists, create {@code admin} with the
 * password of Secret {@code polyopenstack-bootstrap}; never overwrite an existing password;</li>
 * <li>orphan credentials (docs/adr/0003): a password whose PolyUser was deleted with kubectl is
 * tombstoned and its sessions revoked;</li>
 * <li>expired sessions are deleted.</li>
 * </ul>
 * Runs at startup and periodically; the periodic run takes a PostgreSQL advisory lock so that a
 * single replica works at a time.
 */
@ApplicationScoped
public class AccountMaintenance {

    public static final String INITIAL_ADMIN = "admin";
    public static final String BOOTSTRAP_SECRET = "polyopenstack-bootstrap";
    /** Arbitrary key of the advisory lock. */
    static final long LOCK_KEY = 0x706f6c796f7073L;

    private static final Logger LOG = Logger.getLogger(AccountMaintenance.class);

    @Inject
    KubernetesClient serviceAccount;

    @Inject
    PolyUsers polyUsers;

    @Inject
    CredentialStore credentials;

    @Inject
    SessionStore sessions;

    @Inject
    PasswordHasher hasher;

    @Inject
    AgroalDataSource dataSource;

    void onStart(@Observes StartupEvent event) {
        try {
            ensureInitialAdmin();
        } catch (RuntimeException e) {
            LOG.errorf(e, "Initial admin not checked at startup, retried by the periodic maintenance");
        }
    }

    @Scheduled(every = "${polyopenstack.maintenance.interval}", delayed = "30s",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void periodic() {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (tryLock(c)) {
                    runOnce();
                }
            } finally {
                c.commit(); // releases the transaction-level advisory lock
            }
        } catch (SQLException | RuntimeException e) {
            LOG.errorf(e, "Account maintenance failed, retried at the next run");
        }
    }

    public void runOnce() {
        // Purge first: if every admin was deleted with kubectl, the recreated admin must get the
        // bootstrap password, not the stale one of the deleted account.
        purgeOrphanCredentials();
        ensureInitialAdmin();
        int expired = sessions.deleteExpired();
        if (expired > 0) {
            LOG.debugf("Deleted %d expired sessions", expired);
        }
    }

    /** Idempotent; concurrent replicas converge on one {@code admin} account and one password. */
    public void ensureInitialAdmin() {
        boolean adminExists = polyUsers.list().stream()
                .anyMatch(u -> u.getSpec() != null && u.getSpec().role == PolyUserSpec.Role.admin);
        boolean created = false;
        if (!adminExists) {
            String password = bootstrapPassword();
            if (password == null) {
                LOG.warnf("No admin account and no Secret %s/%s: cannot create the initial admin",
                        PolyOpenStack.SYSTEM_NAMESPACE, BOOTSTRAP_SECRET);
                return;
            }
            created = createAdminAccount();
            if (created) {
                LOG.infof("Created the initial admin account '%s'", INITIAL_ADMIN);
            }
        }
        PolyUser admin = polyUsers.get(INITIAL_ADMIN);
        if (admin == null || admin.getSpec() == null || admin.getSpec().role != PolyUserSpec.Role.admin) {
            return;
        }
        if (credentials.find(INITIAL_ADMIN).isPresent() && !created) {
            return; // never overwrite a password, nor revive a deleted name we did not recreate
        }
        String password = bootstrapPassword();
        if (password == null) {
            return;
        }
        String hash = hasher.hash(password);
        if (credentials.createIfAbsent(INITIAL_ADMIN, hash)) {
            LOG.infof("Initial admin password set from Secret %s", BOOTSTRAP_SECRET);
        } else if (created && credentials.revive(INITIAL_ADMIN, hash)) {
            // Every admin had been deleted (with kubectl): the bootstrap password gives access back.
            LOG.warnf("Recreated the initial admin over a deleted name: password reset from Secret %s",
                    BOOTSTRAP_SECRET);
        }
    }

    /**
     * Tombstones passwords whose PolyUser no longer exists. Credentials are read before the
     * accounts: an account created meanwhile has its PolyUser before its password row, so it is
     * never taken for an orphan.
     */
    public int purgeOrphanCredentials() {
        Set<String> withPassword = credentials.liveUsernames();
        if (withPassword.isEmpty()) {
            return 0;
        }
        List<PolyUser> accounts = polyUsers.list(); // throws on failure: never purge on a partial view
        Set<String> existing = new HashSet<>();
        accounts.forEach(u -> existing.add(u.getMetadata().getName()));
        int purged = 0;
        for (String name : withPassword) {
            if (!existing.contains(name)) {
                credentials.tombstone(name);
                sessions.revokeAll(name);
                purged++;
                LOG.infof("Account %s no longer exists: password tombstoned", name);
            }
        }
        return purged;
    }

    private boolean createAdminAccount() {
        PolyUserSpec spec = new PolyUserSpec();
        spec.displayName = "Administrator";
        spec.role = PolyUserSpec.Role.admin;
        PolyUser user = new PolyUser();
        user.setMetadata(new ObjectMetaBuilder().withName(INITIAL_ADMIN)
                .addToLabels(PolyOpenStack.LABEL_MANAGED_BY, PolyOpenStack.MANAGED_BY_VALUE).build());
        user.setSpec(spec);
        try {
            serviceAccount.resource(user).create();
            return true;
        } catch (KubernetesClientException e) {
            if (e.getCode() == 409) {
                return false; // another replica, or an existing user account named admin
            }
            throw e;
        }
    }

    private String bootstrapPassword() {
        Secret secret = serviceAccount.secrets().inNamespace(PolyOpenStack.SYSTEM_NAMESPACE)
                .withName(BOOTSTRAP_SECRET).get();
        String encoded = secret == null || secret.getData() == null ? null : secret.getData().get("password");
        return encoded == null ? null : new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8).trim();
    }

    private static boolean tryLock(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_try_advisory_xact_lock(?)")) {
            ps.setLong(1, LOCK_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }
}
