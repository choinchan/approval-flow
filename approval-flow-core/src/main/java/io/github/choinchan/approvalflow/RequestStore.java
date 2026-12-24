package io.github.choinchan.approvalflow;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Plain SQL for approval_request and approval_decision. Every change is conditional on version. */
final class RequestStore {

    private static final RowMapper<ApprovalRequest> MAPPER = (rs, i) -> new ApprovalRequest(
            rs.getString("id"),
            rs.getString("kind"),
            rs.getString("subject_ref"),
            rs.getString("requester"),
            rs.getString("content_hash"),
            Status.valueOf(rs.getString("status")),
            rs.getLong("version"),
            rs.getInt("current_step"),
            rs.getInt("total_steps"),
            Instant.ofEpochMilli(rs.getLong("created_at")),
            Instant.ofEpochMilli(rs.getLong("expires_at")),
            Instant.ofEpochMilli(rs.getLong("updated_at")));

    private final JdbcTemplate jdbc;

    RequestStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insert(ApprovalRequest r) {
        jdbc.update("INSERT INTO approval_request (id, kind, subject_ref, requester, content_hash, status,"
                        + " version, current_step, total_steps, created_at, expires_at, updated_at)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                r.id(), r.kind(), r.subjectRef(), r.requester(), r.contentHash(), r.status().name(),
                r.version(), r.currentStep(), r.totalSteps(), r.createdAt().toEpochMilli(),
                r.expiresAt().toEpochMilli(), r.updatedAt().toEpochMilli());
    }

    Optional<ApprovalRequest> find(String id) {
        return jdbc.query("SELECT * FROM approval_request WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    /** Returns 1 if this call made the move, 0 if status or version had already changed. */
    int moveStatus(String id, long version, Status from, Status to, Instant now) {
        return jdbc.update("UPDATE approval_request SET status = ?, version = version + 1, updated_at = ?"
                        + " WHERE id = ? AND version = ? AND status = ?",
                to.name(), now.toEpochMilli(), id, version, from.name());
    }

    /** Moves a still-PENDING request from {@code step} to the next step. */
    int advanceStep(String id, long version, int step, Instant now) {
        return jdbc.update("UPDATE approval_request SET current_step = current_step + 1,"
                        + " version = version + 1, updated_at = ?"
                        + " WHERE id = ? AND version = ? AND status = 'PENDING' AND current_step = ?",
                now.toEpochMilli(), id, version, step);
    }

    void insertDecision(String requestId, int step, String approver, Instant at) {
        jdbc.update("INSERT INTO approval_decision (request_id, step, approver, decided_at) VALUES (?,?,?,?)",
                requestId, step, approver, at.toEpochMilli());
    }

    /** True if this person approved a step before {@code step}. */
    boolean approvedEarlierStep(String requestId, String approver, int step) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM approval_decision"
                        + " WHERE request_id = ? AND approver = ? AND step < ?",
                Integer.class, requestId, approver, step) > 0;
    }

    List<String> overdueIds(Instant now) {
        return jdbc.queryForList("SELECT id FROM approval_request WHERE status = 'PENDING'"
                + " AND expires_at <= ? ORDER BY expires_at", String.class, now.toEpochMilli());
    }
}
