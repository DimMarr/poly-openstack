package fr.polytech.polyopenstack.api.audit;

import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/** Table {@code audit_log}: one row per write action (docs/ARCHITECTURE.md section 11.1). */
@ApplicationScoped
public class AuditStore {

    public static final String OK = "ok";

    @Schema(name = "AuditEntry")
    public record Entry(long id, Instant ts, String username, String action, String target, String result) {
    }

    @Inject
    AgroalDataSource dataSource;

    public void record(String username, String action, String target, String result) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO audit_log (username, action, target, result) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, truncate(username, 32));
            ps.setString(2, truncate(action, 64));
            ps.setString(3, truncate(target, 255));
            ps.setString(4, truncate(result, 32));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("audit_log: " + e.getMessage(), e);
        }
    }

    /** Rows of {@code action} by {@code username} with {@code result} since {@code since}. */
    public int count(String username, String action, String result, Instant since) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT count(*) FROM audit_log
                        WHERE username = ? AND action = ? AND result = ? AND ts > ?""")) {
            ps.setString(1, username);
            ps.setString(2, action);
            ps.setString(3, result);
            ps.setTimestamp(4, Timestamp.from(since));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("audit_log: " + e.getMessage(), e);
        }
    }

    /** Newest first, keyset pagination: entries with an id lower than {@code beforeId}. */
    public List<Entry> page(Long beforeId, String username, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT id, ts, username, action, target, result FROM audit_log WHERE TRUE");
        if (beforeId != null) {
            sql.append(" AND id < ?");
        }
        if (username != null) {
            sql.append(" AND username = ?");
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql.toString())) {
            int i = 1;
            if (beforeId != null) {
                ps.setLong(i++, beforeId);
            }
            if (username != null) {
                ps.setString(i++, username);
            }
            ps.setInt(i, limit);
            List<Entry> entries = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(new Entry(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6)));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new IllegalStateException("audit_log: " + e.getMessage(), e);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
