package io.github.choinchan.approvalflow;

/** State of one approval request. Which moves are allowed is defined in {@link Transitions}. */
public enum Status {
    /** Waiting for approval (possibly already past some steps). */
    PENDING,
    /** Every step approved, not executed yet. */
    APPROVED,
    /** Claimed for execution; the business code is running (or the process died while running). */
    EXECUTING,
    EXECUTED,
    REJECTED,
    /** Nobody decided before the deadline. */
    EXPIRED,
    /** The content changed after the request was made, so the approval no longer applies. */
    INVALIDATED,
    /** The business code threw an exception. */
    FAILED;

    public boolean isFinal() {
        return Transitions.allowedFrom(this).isEmpty();
    }
}
