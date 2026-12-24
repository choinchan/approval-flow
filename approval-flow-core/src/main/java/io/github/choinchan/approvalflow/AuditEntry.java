package io.github.choinchan.approvalflow;

import java.time.Instant;

/** One line of the audit log. {@code from} is null for the first line of a request. */
public record AuditEntry(
        long id,
        String requestId,
        Instant at,
        String actor,
        Status from,
        Status to,
        int step,
        String contentHash,
        String reason) {
}
