package io.github.choinchan.approvalflow;

import io.github.choinchan.approvalflow.ApprovalException.Code;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Entry point of the library.
 *
 * <p>Every change to a request is one short transaction: a conditional UPDATE (on status and
 * version) plus the audit line. If the UPDATE touches no row, someone else got there first
 * and the caller gets {@link Code#CONFLICT}. The business code runs outside any transaction,
 * after the request has been claimed as EXECUTING, so it runs at most once.
 *
 * <p>Logs carry the request id, statuses and exception classes. People, the subject, the content,
 * the reject reason and exception messages are left out; who did what is in the audit log.
 */
public final class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);
    private static final Pattern ID = Pattern.compile("[0-9a-f-]{36}");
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
        return logRefusal("submit", null, () -> doSubmit(kind, subjectRef, requester));
    }

    private ApprovalRequest doSubmit(String kind, String subjectRef, String requester) {
        ApprovalHandler handler = handler(kind);
        if (subjectRef == null || subjectRef.isBlank() || requester == null || requester.isBlank()) {
            throw ApprovalException.own(Code.BAD_REQUEST, "subject and requester are required");
        }
        if (subjectRef.length() > SUBJECT_MAX || requester.length() > Actor.ID_MAX) {
            throw ApprovalException.own(Code.BAD_REQUEST, "subject may have " + SUBJECT_MAX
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
        logMove(request.id(), null, Status.PENDING, 0);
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
        return logRefusal("approve", id, () -> doApprove(id, actor, step));
    }

    private ApprovalRequest doApprove(String id, Actor actor, int step) {
        ApprovalRequest r = findLive(id);
        if (r.status() != Status.PENDING) {
            throw notAllowed(r.status(), Status.APPROVED);
        }
        ApprovalHandler handler = handler(r.kind());
        ApprovalPolicy policy = handler.policy();
        if (!policy.allowSelfApproval() && actor.id().equals(r.requester())) {
            throw ApprovalException.own(Code.FORBIDDEN, "the requester cannot approve their own request");
        }
        if (step != r.currentStep()) {
            throw ApprovalException.own(Code.STEP_ORDER,
                    "step " + step + " is not the current step (" + r.currentStep() + ")");
        }
        String role = policy.stepRoles().get(step - 1);
        if (!actor.hasRole(role)) {
            throw ApprovalException.own(Code.FORBIDDEN, "step " + step + " needs role " + role);
        }
        // Only earlier steps count: they are already committed when this step is current. A decision
        // on this same step means a double click, which the version check below reports as CONFLICT.
        if (!policy.allowSameApprover() && store.approvedEarlierStep(r.id(), actor.id(), step)) {
            throw ApprovalException.own(Code.FORBIDDEN, "one person cannot approve two steps of a request");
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
        logMove(r.id(), Status.PENDING, to, step);
        return find(id);
    }

    /** Rejects a PENDING request. The holder of the current step's role or the requester may do it. */
    public ApprovalRequest reject(String id, Actor actor, String reason) {
        return logRefusal("reject", id, () -> doReject(id, actor, reason));
    }

    private ApprovalRequest doReject(String id, Actor actor, String reason) {
        ApprovalRequest r = findLive(id);
        if (r.status() != Status.PENDING) {
            throw notAllowed(r.status(), Status.REJECTED);
        }
        String role = handler(r.kind()).policy().stepRoles().get(r.currentStep() - 1);
        if (!actor.hasRole(role) && !actor.id().equals(r.requester())) {
            throw ApprovalException.own(Code.FORBIDDEN, "only the requester or role " + role + " can reject");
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
        return logRefusal("execute", id, () -> doExecute(id, actor));
    }

    private ApprovalRequest doExecute(String id, Actor actor) {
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
        long start = System.nanoTime();
        try {
            handler.execute(running);
        } catch (Exception e) {
            logFailure(running, start, e);
            return finish(running, Status.FAILED, actor.id(), "failed: " + e.getClass().getSimpleName());
        } catch (Error e) {
            logFailure(running, start, e);
            // still an error for the caller, but the request must not stay in EXECUTING
            try {
                finish(running, Status.FAILED, actor.id(), "failed: " + e.getClass().getSimpleName());
            } catch (RuntimeException notStored) {
                e.addSuppressed(notStored);
            }
            throw e;
        }
        return finish(running, Status.EXECUTED, actor.id(), "executed");
    }

    /** Stores the outcome. If that fails, only the log knows how the business code ended. */
    private ApprovalRequest finish(ApprovalRequest running, Status outcome, String actorId, String reason) {
        try {
            return transition(running, outcome, actorId, reason);
        } catch (RuntimeException e) {
            log.error("approval outcome not confirmed request={} kind={} outcome={}: may be left in EXECUTING,"
                    + " check by hand, do not run again blindly", running.id(), running.kind(), outcome,
                    MessageWithheld.of(e));
            throw e;
        }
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

    // ---------------------------------------------------------------- logging

    private static ApprovalRequest logRefusal(String action, String id, Supplier<ApprovalRequest> call) {
        try {
            return call.get();
        } catch (ApprovalException e) {
            log.info("approval refused action={} request={} code={} reason=\"{}\"", action, idForLog(id),
                    e.code(), e.logText());
            throw e;
        }
    }

    /** The id comes from outside (often a URL), so anything that is not an id of ours is not written. */
    private static String idForLog(String id) {
        return id == null ? "-" : ID.matcher(id).matches() ? id : "(malformed)";
    }

    /** Inside a caller's transaction the move is not real yet, so the line waits for the outcome. */
    private static void logMove(String id, Status from, Status to, int step) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            log.info("approval moved request={} from={} to={} step={}", id, from, to, step);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    log.info("approval moved request={} from={} to={} step={}", id, from, to, step);
                } else {
                    log.warn("approval move undone by the caller's transaction request={} from={} to={} step={}",
                            id, from, to, step);
                }
            }
        });
    }

    private static void logFailure(ApprovalRequest r, long startNanos, Throwable e) {
        log.error("approval business code failed request={} kind={} tookMs={} error={}", r.id(), r.kind(),
                (System.nanoTime() - startNanos) / 1_000_000, e.getClass().getName(), MessageWithheld.of(e));
    }

    // ---------------------------------------------------------------- internals

    private ApprovalRequest find(String id) {
        return store.find(id).orElseThrow(() -> ApprovalException.own(Code.NOT_FOUND, "no such request"));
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
            throw ApprovalException.own(Code.EXPIRED, "the request has expired");
        }
        return r;
    }

    private void invalidateIfChanged(ApprovalRequest r, ApprovalHandler handler, String actorId) {
        String now;
        boolean gone = false;
        try {
            now = ContentHash.of(handler.currentContent(r.subjectRef()));
        } catch (ApprovalException e) {
            if (e.code() != Code.NOT_FOUND) {
                throw e;
            }
            now = null;
            gone = true;
        }
        if (!r.contentHash().equals(now)) {
            log.info("approval content check failed request={} cause={}", r.id(),
                    gone ? "SUBJECT_GONE" : "HASH_DIFFERS");
            transition(r, Status.INVALIDATED, actorId, "content changed after submission");
            throw ApprovalException.own(Code.CHANGED, "the content changed after the request was made");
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
        logMove(r.id(), r.status(), to, r.currentStep());
        return find(r.id());
    }

    /** Turns database-level races into the library's CONFLICT. */
    private static void guard(Runnable action) {
        try {
            action.run();
        } catch (ConcurrencyFailureException | DuplicateKeyException e) {
            throw ApprovalException.own(Code.CONFLICT, "the request was changed by someone else",
                    "database refused: " + e.getClass().getSimpleName(), e);
        }
    }

    private ApprovalHandler handler(String kind) {
        ApprovalHandler handler = handlers.get(kind);
        if (handler == null) {
            throw ApprovalException.own(Code.BAD_REQUEST, "unknown kind " + kind, "unknown kind", null);
        }
        return handler;
    }

    private static ApprovalException conflict() {
        return ApprovalException.own(Code.CONFLICT, "the request was changed by someone else");
    }

    private static ApprovalException notAllowed(Status from, Status to) {
        return ApprovalException.own(Code.NOT_ALLOWED, "request is " + from + ", cannot go to " + to);
    }

    private static String clip(String text, String fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        String oneLine = String.join(" ", text.trim().split("\\s+"));
        return oneLine.length() > REASON_MAX ? oneLine.substring(0, REASON_MAX) : oneLine;
    }
}
