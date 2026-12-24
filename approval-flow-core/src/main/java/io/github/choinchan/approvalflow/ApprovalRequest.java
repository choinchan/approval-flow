package io.github.choinchan.approvalflow;

import java.time.Instant;

/**
 * One request. Holds the SHA-256 of the content, never the content itself.
 *
 * @param version     raised by one on every change; used to make updates conditional
 * @param currentStep the step waiting for approval (1-based); stays at the last step afterwards
 */
public record ApprovalRequest(
        String id,
        String kind,
        String subjectRef,
        String requester,
        String contentHash,
        Status status,
        long version,
        int currentStep,
        int totalSteps,
        Instant createdAt,
        Instant expiresAt,
        Instant updatedAt) {

    ApprovalRequest withStatus(Status newStatus) {
        return new ApprovalRequest(id, kind, subjectRef, requester, contentHash, newStatus, version,
                currentStep, totalSteps, createdAt, expiresAt, updatedAt);
    }
}
