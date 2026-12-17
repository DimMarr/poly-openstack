package fr.polytech.polyopenstack.api.auth;

import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Table {@code credentials}: password hashes only (docs/adr/0003). A row whose
 * {@code deleted_at} is set is a tombstone: the account was deleted and its name stays reserved
 * while its certificates may be valid (docs/adr/0006).
 */
@ApplicationScoped
public class CredentialStore {

    public record Credential(String username, String passwordHash, Instant deletedAt) {
        public boolean live() {
            return deletedAt == null;
        }
    }

    @Inject
    AgroalDataSource dataSource;

    public Optional<Credential> find(String username) {
        return query("SELECT username, password_hash, deleted_at FROM credentials WHERE username = ?", ps -> {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Timestamp deleted = rs.getTimestamp(3);
                return Optional.of(new Credential(rs.getString(1), rs.getString(2),
                        deleted == null ? null : deleted.toInstant()));
            }
        });
    }

    /** Accounts with a usable password. */
    public Set<String> liveUsernames() {
        return query("SELECT username FROM credentials WHERE deleted_at IS NULL", ps -> {
            Set<String> names = new HashSet<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
            return names;
        });
    }

    /** New account: fails if any row, tombstone included, exists. */
    public void create(String username, String hash) {
        update("INSERT INTO credentials (username, password_hash) VALUES (?, ?)", username, hash);
    }

    /** Sets the password of a live or missing row. False if the name is a tombstone. */
    public boolean setPassword(String username, String hash) {
        return update("""
                INSERT INTO credentials (username, password_hash) VALUES (?, ?)
                ON CONFLICT (username) DO UPDATE SET password_hash = EXCLUDED.password_hash, updated_at = now()
                WHERE credentials.deleted_at IS NULL""", username, hash) > 0;
    }

    /** Inserts only when no row exists: never overwrites a password (initial admin, spec 9.5). */
    public boolean createIfAbsent(String username, String hash) {
        return update("INSERT INTO credentials (username, password_hash) VALUES (?, ?) ON CONFLICT DO NOTHING",
                username, hash) > 0;
    }

    /** Gives a usable password back to a tombstoned name (initial admin recreated only). */
    public boolean revive(String username, String hash) {
        return update("""
                UPDATE credentials SET password_hash = ?, deleted_at = NULL, updated_at = now()
                WHERE username = ? AND deleted_at IS NOT NULL""", hash, username) > 0;
    }

    /** Makes the password unusable and reserves the name; keeps the first deletion date. */
    public void tombstone(String username) {
        update("""
                INSERT INTO credentials (username, password_hash, deleted_at) VALUES (?, ?, now())
                ON CONFLICT (username) DO UPDATE SET password_hash = EXCLUDED.password_hash,
                    deleted_at = now(), updated_at = now()
                WHERE credentials.deleted_at IS NULL""", username, PasswordHasher.UNUSABLE);
    }

    /** Frees a name whose tombstone is older than {@code cutoff}. */
    public boolean releaseTombstone(String username, Instant cutoff) {
        return update("DELETE FROM credentials WHERE username = ? AND deleted_at IS NOT NULL AND deleted_at < ?",
                username, Timestamp.from(cutoff)) > 0;
    }

    private int update(String sql, Object... args) {
        return query(sql, ps -> {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps.executeUpdate();
        });
    }

    interface Statement<T> {
        T run(PreparedStatement ps) throws SQLException;
    }

    private <T> T query(String sql, Statement<T> body) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            return body.run(ps);
        } catch (SQLException e) {
            throw new IllegalStateException("credentials: " + e.getMessage(), e);
        }
    }
}
