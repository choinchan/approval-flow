package io.github.choinchan.approvalflow;

import java.time.Duration;
import java.util.List;

/**
 * Rules for one kind of request.
 *
 * @param stepRoles         role needed for step 1, 2, ... in order
 * @param ttl               how long a request may wait in PENDING
 * @param allowSelfApproval false (the default) blocks the requester from approving their own request
 * @param allowSameApprover false (the default) blocks one person from approving more than one step
 */
public record ApprovalPolicy(List<String> stepRoles, Duration ttl, boolean allowSelfApproval,
                             boolean allowSameApprover) {

    public ApprovalPolicy {
        if (stepRoles == null || stepRoles.isEmpty()) {
            throw new IllegalArgumentException("at least one approval step is needed");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        stepRoles = List.copyOf(stepRoles);
    }

    public static ApprovalPolicy of(Duration ttl, String... stepRoles) {
        return new ApprovalPolicy(List.of(stepRoles), ttl, false, false);
    }

    public ApprovalPolicy allowingSelfApproval() {
        return new ApprovalPolicy(stepRoles, ttl, true, allowSameApprover);
    }

    public ApprovalPolicy allowingSameApprover() {
        return new ApprovalPolicy(stepRoles, ttl, allowSelfApproval, true);
    }
}
