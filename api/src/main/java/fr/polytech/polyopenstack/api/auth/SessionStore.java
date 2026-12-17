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
import java.util.UUID;

/** Table {@code sessions}: one row per issued JWT ({@code jti}), for logout and revocation. */
@ApplicationScoped
public class SessionStore {

    @Inject
    AgroalDataSource dataSource;

    public void create(UUID jti, String username, Instant expiresAt) {
        update("INSERT INTO sessions (jti, username, expires_at) VALUES (?, ?, ?)",
                jti, username, Timestamp.from(expiresAt));
    }

    /** The session exists, belongs to {@code username}, is not revoked and has not expired. */
    public boolean isActive(UUID jti, String username) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT 1 FROM sessions
                        WHERE jti = ? AND username = ? AND NOT revoked AND expires_at > now()""")) {
            ps.setObject(1, jti);
            ps.setString(2, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("sessions: " + e.getMessage(), e);
        }
    }

    public void revoke(UUID jti) {
        update("UPDATE sessions SET revoked = TRUE WHERE jti = ?", jti);
    }

    /** Password change, suspension, role change or deletion: every session of the account ends. */
    public int revokeAll(String username) {
        return update("UPDATE sessions SET revoked = TRUE WHERE username = ? AND NOT revoked", username);
    }

    public int deleteExpired() {
        return update("DELETE FROM sessions WHERE expires_at < now()");
    }

    private int update(String sql, Object... args) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("sessions: " + e.getMessage(), e);
        }
    }
}
