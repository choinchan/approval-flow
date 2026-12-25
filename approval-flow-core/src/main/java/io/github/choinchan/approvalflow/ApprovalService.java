package io.github.choinchan.approvalflow;

import io.github.choinchan.approvalflow.ApprovalException.Code;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Entry point of the library.
 *
 * <p>Every change to a request is one short transaction: a conditional UPDATE (on status and
 * version) plus the audit line. If the UPDATE touches no row, someone else got there first
 * and the caller gets {@link Code#CONFLICT}. The business code runs outside any transaction,
 * after the request has been claimed as EXECUTING, so it runs at most once.
 */
public final class ApprovalService {

    private static final int REASON_MAX = 200;
    private static final int SUBJECT_MAX = 100;

    private final RequestStore store;
    private final AuditLog audit;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Map<String, ApprovalHandler> handlers = new HashMap<>();

    public ApprovalService(JdbcTemplate jdbc, PlatformTransactionManager txManager, Clock clock,
                           Collection<? extends ApprovalHandler> handlers) {
        this.store = new RequestStore(jdbc);
        this.audit = new AuditLog(jdbc);
        this.tx = new TransactionTemplate(txManager);
        this.clock = clock;
        for (ApprovalHandler handler : handlers) {
            if (this.handlers.put(handler.kind(), handler) != null) {
                throw new IllegalArgumentException("two handlers for kind " + handler.kind());
            }
        }
    }

    public AuditLog auditLog() {
        return audit;
    }

    /** Makes a new PENDING request for the subject as it looks right now. */
    public ApprovalRequest submit(String kind, String subjectRef, String requester) {
        ApprovalHandler handler = handler(kind);
        if (subjectRef == null || subjectRef.isBlank() || requester == null || requester.isBlank()) {
            throw new ApprovalException(Code.BAD_REQUEST, "subject and requester are required");
        }
        if (subjectRef.length() > SUBJECT_MAX || requester.length() > Actor.ID_MAX) {
            throw new ApprovalException(Code.BAD_REQUEST, "subject may have " + SUBJECT_MAX
                    + " characters, requester " + Actor.ID_MAX);
        }
        String hash = ContentHash.of(handler.currentContent(subjectRef));
        ApprovalPolicy policy = handler.policy();
        Instant now = clock.instant();
        ApprovalRequest request = new ApprovalRequest(UUID.randomUUID().toString(), kind, subjectRef,
                requester, hash, Status.PENDING, 0, 1, policy.stepRoles().size(), now,
                now.plus(policy.ttl()), now);
        tx.executeWithoutResult(s -> {
            store.insert(request);
            audit.append(request.id(), now, requester, null, Status.PENDING, 0, hash, "submitted");
        });
        return request;
    }

    /**
     * Reads one request. An overdue PENDING request is shown as EXPIRED; nothing is written.
     * {@link #expireOverdue()} or the next approve/reject call stores the change.
     */
    public ApprovalRequest get(String id) {
        ApprovalRequest r = find(id);
        return isOverdue(r) ? r.withStatus(Status.EXPIRED) : r;
    }

    /** Audit history, oldest first. */
    public List<AuditEntry> history(String id) {
        find(id);
        return audit.list(id);
    }

    /**
     * Approves the given step. {@code step} must be the current step, so a stale screen or a
     * double click cannot approve the wrong one.
     */
    public ApprovalRequest approve(String id, Actor actor, int step) {
        ApprovalRequest r = findLive(id);
        if (r.status() != Status.PENDING) {
            throw notAllowed(r.status(), Status.APPROVED);
        }
        ApprovalHandler handler = handler(r.kind());
        ApprovalPolicy policy = handler.policy();
        if (!policy.allowSelfApproval() && actor.id().equals(r.requester())) {
            throw new ApprovalException(Code.FORBIDDEN, "the requester cannot approve their own request");
        }
        if (step != r.currentStep()) {
            throw new ApprovalException(Code.STEP_ORDER,
                    "step " + step + " is not the current step (" + r.currentStep() + ")");
        }
        String role = policy.stepRoles().get(step - 1);
        if (!actor.hasRole(role)) {
            throw new ApprovalException(Code.FORBIDDEN, "step " + step + " needs role " + role);
        }
        // Only earlier steps count: they are already committed when this step is current. A decision
        // on this same step means a double click, which the version check below reports as CONFLICT.
        if (!policy.allowSameApprover() && store.approvedEarlierStep(r.id(), actor.id(), step)) {
            throw new ApprovalException(Code.FORBIDDEN, "one person cannot approve two steps of a request");
        }
        invalidateIfChanged(r, handler, actor.id());

        boolean last = step == r.totalSteps();
        Status to = last ? Status.APPROVED : Status.PENDING;
        if (last) {
            Transitions.require(Status.PENDING, Status.APPROVED);
        }
        Instant now = clock.instant();
        guard(() -> tx.executeWithoutResult(s -> {
            int changed = last
                    ? store.moveStatus(r.id(), r.version(), Status.PENDING, Status.APPROVED, now)
                    : store.advanceStep(r.id(), r.version(), step, now);
            if (changed != 1) {
                throw conflict();
            }
            store.insertDecision(r.id(), step, actor.id(), now);
            audit.append(r.id(), now, actor.id(), Status.PENDING, to, step, r.contentHash(),
                    "step " + step + " approved");
        }));
        return find(id);
    }

    /** Rejects a PENDING request. The holder of the current step's role or the requester may do it. */
    public ApprovalRequest reject(String id, Actor actor, String reason) {
        ApprovalRequest r = findLive(id);
        if (r.status() != Status.PENDING) {
            throw notAllowed(r.status(), Status.REJECTED);
        }
        String role = handler(r.kind()).policy().stepRoles().get(r.currentStep() - 1);
        if (!actor.hasRole(role) && !actor.id().equals(r.requester())) {
            throw new ApprovalException(Code.FORBIDDEN, "only the requester or role " + role + " can reject");
        }
        return transition(r, Status.REJECTED, actor.id(), clip(reason, "rejected"));
    }

    /**
     * Runs the business code for an APPROVED request. Returns the request in EXECUTED or, if the
     * code threw, FAILED. If the content changed since the request was made the code does not
     * run, the request becomes INVALIDATED and {@link Code#CHANGED} is thrown.
     *
     * <p>Must not be called inside a transaction: a rollback would also undo the EXECUTING claim
     * and the business code could run a second time. That is refused with IllegalStateException.
     */
    public ApprovalRequest execute(String id, Actor actor) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("execute() must be called outside a transaction");
        }
        ApprovalRequest r = find(id);
        if (r.status() != Status.APPROVED) {
            throw notAllowed(r.status(), Status.EXECUTING);
        }
        ApprovalHandler handler = handler(r.kind());
        invalidateIfChanged(r, handler, actor.id());
        ApprovalRequest running = transition(r, Status.EXECUTING, actor.id(), "execution started");
        try {
            handler.execute(running);
        } catch (Exception e) {
            return transition(running, Status.FAILED, actor.id(), "failed: " + e.getClass().getSimpleName());
        } catch (Error e) {
            // still an error for the caller, but the request must not stay in EXECUTING
            try {
                transition(running, Status.FAILED, actor.id(), "failed: " + e.getClass().getSimpleName());
            } catch (RuntimeException notStored) {
                e.addSuppressed(notStored);
            }
            throw e;
        }
        return transition(running, Status.EXECUTED, actor.id(), "executed");
    }

    /** Stores EXPIRED for every overdue PENDING request. Safe to call from a scheduler. */
    public int expireOverdue() {
        int count = 0;
        for (String id : store.overdueIds(clock.instant())) {
            try {
                transition(find(id), Status.EXPIRED, "system", "expired");
                count++;
            } catch (ApprovalException e) {
                if (e.code() != Code.CONFLICT && e.code() != Code.NOT_ALLOWED) {
                    throw e;
                }
            }
        }
        return count;
    }

    // ---------------------------------------------------------------- internals

    private ApprovalRequest find(String id) {
        return store.find(id).orElseThrow(() -> new ApprovalException(Code.NOT_FOUND, "no such request"));
    }

    private boolean isOverdue(ApprovalRequest r) {
        return r.status() == Status.PENDING && !clock.instant().isBefore(r.expiresAt());
    }

    /** Like find, but an overdue request is stored as EXPIRED and then refused. */
    private ApprovalRequest findLive(String id) {
        ApprovalRequest r = find(id);
        if (isOverdue(r)) {
            try {
                transition(r, Status.EXPIRED, "system", "expired");
            } catch (ApprovalException e) {
                if (e.code() != Code.CONFLICT) {
                    throw e;
                }
            }
            throw new ApprovalException(Code.EXPIRED, "the request has expired");
        }
        return r;
    }

    private void invalidateIfChanged(ApprovalRequest r, ApprovalHandler handler, String actorId) {
        String now;
        try {
            now = ContentHash.of(handler.currentContent(r.subjectRef()));
        } catch (ApprovalException e) {
            if (e.code() != Code.NOT_FOUND) {
                throw e;
            }
            now = null;
        }
        if (!r.contentHash().equals(now)) {
            transition(r, Status.INVALIDATED, actorId, "content changed after submission");
            throw new ApprovalException(Code.CHANGED, "the content changed after the request was made");
        }
    }

    /** One checked move: table check, conditional UPDATE and audit line in one transaction. */
    private ApprovalRequest transition(ApprovalRequest r, Status to, String actorId, String reason) {
        Transitions.require(r.status(), to);
        Instant now = clock.instant();
        guard(() -> tx.executeWithoutResult(s -> {
            if (store.moveStatus(r.id(), r.version(), r.status(), to, now) != 1) {
                throw conflict();
            }
            audit.append(r.id(), now, actorId, r.status(), to, r.currentStep(), r.contentHash(), reason);
        }));
        return find(r.id());
    }

    /** Turns database-level races into the library's CONFLICT. */
    private static void guard(Runnable action) {
        try {
            action.run();
        } catch (ConcurrencyFailureException | DuplicateKeyException e) {
            throw new ApprovalException(Code.CONFLICT, "the request was changed by someone else", e);
        }
    }

    private ApprovalHandler handler(String kind) {
        ApprovalHandler handler = handlers.get(kind);
        if (handler == null) {
            throw new ApprovalException(Code.BAD_REQUEST, "unknown kind " + kind);
        }
        return handler;
    }

    private static ApprovalException conflict() {
        return new ApprovalException(Code.CONFLICT, "the request was changed by someone else");
    }

    private static ApprovalException notAllowed(Status from, Status to) {
        return new ApprovalException(Code.NOT_ALLOWED, "request is " + from + ", cannot go to " + to);
    }

    private static String clip(String text, String fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        String oneLine = String.join(" ", text.trim().split("\\s+"));
        return oneLine.length() > REASON_MAX ? oneLine.substring(0, REASON_MAX) : oneLine;
    }
}
