package io.github.choinchan.approvalflow;

import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Append-only history of status changes. The class has an INSERT and a SELECT and nothing
 * else: no update, no delete. It stores the content hash, never the content.
 */
public final class AuditLog {

    private static final RowMapper<AuditEntry> MAPPER = (rs, i) -> {
        String from = rs.getString("from_status");
        return new AuditEntry(
                rs.getLong("id"),
                rs.getString("request_id"),
                Instant.ofEpochMilli(rs.getLong("recorded_at")),
                rs.getString("actor"),
                from == null ? null : Status.valueOf(from),
                Status.valueOf(rs.getString("to_status")),
                rs.getInt("step"),
                rs.getString("content_hash"),
                rs.getString("reason"));
    };

    private final JdbcTemplate jdbc;

    AuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void append(String requestId, Instant at, String actor, Status from, Status to, int step,
                String contentHash, String reason) {
        jdbc.update("INSERT INTO approval_audit (request_id, recorded_at, actor, from_status, to_status,"
                        + " step, content_hash, reason) VALUES (?,?,?,?,?,?,?,?)",
                requestId, at.toEpochMilli(), actor, from == null ? null : from.name(), to.name(),
                step, contentHash, reason);
    }

    /** Oldest first. */
    public List<AuditEntry> list(String requestId) {
        return jdbc.query("SELECT * FROM approval_audit WHERE request_id = ? ORDER BY id", MAPPER, requestId);
    }
}
