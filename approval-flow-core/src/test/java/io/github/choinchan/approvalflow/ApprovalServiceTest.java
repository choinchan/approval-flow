package io.github.choinchan.approvalflow;

import static io.github.choinchan.approvalflow.Fixture.HR;
import static io.github.choinchan.approvalflow.Fixture.LEAD;
import static io.github.choinchan.approvalflow.Fixture.REQUESTER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.choinchan.approvalflow.ApprovalException.Code;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class ApprovalServiceTest {

    private static void assertCode(Runnable action, Code code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ApprovalException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    // ------------------------------------------------------------ happy path

    @Test
    void twoStepsThenExecute() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();
        assertThat(r.status()).isEqualTo(Status.PENDING);
        assertThat(r.currentStep()).isEqualTo(1);
        assertThat(r.totalSteps()).isEqualTo(2);

        ApprovalRequest afterFirst = f.service.approve(r.id(), LEAD, 1);
        assertThat(afterFirst.status()).isEqualTo(Status.PENDING);
        assertThat(afterFirst.currentStep()).isEqualTo(2);

        ApprovalRequest afterSecond = f.service.approve(r.id(), HR, 2);
        assertThat(afterSecond.status()).isEqualTo(Status.APPROVED);
        assertThat(f.handler.runs.get()).isZero();

        ApprovalRequest done = f.service.execute(r.id(), REQUESTER);
        assertThat(done.status()).isEqualTo(Status.EXECUTED);
        assertThat(f.handler.runs.get()).isEqualTo(1);
        f.assertAuditMatchesStatus(r.id());
        assertThat(f.service.history(r.id())).hasSize(5);
    }

    @Test
    void unknownRequestAndKind() {
        Fixture f = Fixture.twoSteps();
        assertCode(() -> f.service.get("nope"), Code.NOT_FOUND);
        assertCode(() -> f.service.approve("nope", LEAD, 1), Code.NOT_FOUND);
        assertCode(() -> f.service.submit("travel", "T-1", "kim"), Code.BAD_REQUEST);
    }

    // ------------------------------------------------------------ who may approve

    @Test
    void requesterCannotApproveOwnRequest() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.service.submit("leave", "L-1", "lee");
        // lee has the step-1 role but is also the requester
        assertCode(() -> f.service.approve(r.id(), LEAD, 1), Code.FORBIDDEN);
        assertThat(f.service.get(r.id()).currentStep()).isEqualTo(1);
        assertThat(f.service.history(r.id())).hasSize(1);
    }

    @Test
    void selfApprovalCanBeTurnedOn() {
        TestHandler handler = new TestHandler(
                ApprovalPolicy.of(TestHandler.TTL, "TEAM_LEAD").allowingSelfApproval());
        Fixture f = new Fixture(handler);
        ApprovalRequest r = f.service.submit("leave", "L-1", "lee");
        assertThat(f.service.approve(r.id(), LEAD, 1).status()).isEqualTo(Status.APPROVED);
    }

    @Test
    void onePersonCannotApproveTwoStepsEvenWithBothRoles() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();
        Actor both = Actor.of("choi", "TEAM_LEAD", "HR");
        f.service.approve(r.id(), both, 1);

        assertCode(() -> f.service.approve(r.id(), both, 2), Code.FORBIDDEN);

        assertThat(f.storedStatus(r.id())).isEqualTo("PENDING");
        assertThat(f.service.approve(r.id(), Fixture.HR, 2).status()).isEqualTo(Status.APPROVED);
    }

    @Test
    void sameApproverCanBeTurnedOn() {
        Fixture f = new Fixture(new TestHandler(
                ApprovalPolicy.of(TestHandler.TTL, "TEAM_LEAD", "HR").allowingSameApprover()));
        ApprovalRequest r = f.submit();
        Actor both = Actor.of("choi", "TEAM_LEAD", "HR");
        f.service.approve(r.id(), both, 1);

        assertThat(f.service.approve(r.id(), both, 2).status()).isEqualTo(Status.APPROVED);
    }

    @Test
    void wrongRoleIsRefused() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();
        assertCode(() -> f.service.approve(r.id(), HR, 1), Code.FORBIDDEN);
        assertCode(() -> f.service.approve(r.id(), Actor.of("choi"), 1), Code.FORBIDDEN);
    }

    @Test
    void stepsCannotBeSkippedOrRepeated() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();
        assertCode(() -> f.service.approve(r.id(), HR, 2), Code.STEP_ORDER);
        assertCode(() -> f.service.approve(r.id(), LEAD, 0), Code.STEP_ORDER);
        f.service.approve(r.id(), LEAD, 1);
        assertCode(() -> f.service.approve(r.id(), LEAD, 1), Code.STEP_ORDER);
        assertCode(() -> f.service.approve(r.id(), LEAD, 3), Code.STEP_ORDER);
        assertThat(f.service.get(r.id()).currentStep()).isEqualTo(2);
    }

    @Test
    void rejectByRoleHolderOrRequesterOnly() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest first = f.submit();
        assertCode(() -> f.service.reject(first.id(), HR, "no"), Code.FORBIDDEN);
        ApprovalRequest rejected = f.service.reject(first.id(), LEAD, "team is short that week");
        assertThat(rejected.status()).isEqualTo(Status.REJECTED);
        assertThat(f.service.history(first.id()).get(1).reason()).isEqualTo("team is short that week");

        ApprovalRequest second = f.submit();
        assertThat(f.service.reject(second.id(), REQUESTER, null).status()).isEqualTo(Status.REJECTED);
        f.assertAuditMatchesStatus(first.id());
        f.assertAuditMatchesStatus(second.id());
    }

    @Test
    void rejectedRequestCannotMoveAgain() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();
        f.service.reject(r.id(), LEAD, "no");
        assertCode(() -> f.service.approve(r.id(), LEAD, 1), Code.NOT_ALLOWED);
        assertCode(() -> f.service.reject(r.id(), LEAD, "again"), Code.NOT_ALLOWED);
        assertCode(() -> f.service.execute(r.id(), LEAD), Code.NOT_ALLOWED);
    }

    // ------------------------------------------------------------ execute rules

    @Test
    void cannotExecuteBeforeFullyApproved() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();
        assertCode(() -> f.service.execute(r.id(), LEAD), Code.NOT_ALLOWED);
        f.service.approve(r.id(), LEAD, 1);
        assertCode(() -> f.service.execute(r.id(), LEAD), Code.NOT_ALLOWED);
        assertThat(f.handler.runs.get()).isZero();
    }

    @Test
    void secondExecuteIsRefusedAndCodeRunsOnce() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submitAndApproveAll();
        f.service.execute(r.id(), LEAD);
        assertCode(() -> f.service.execute(r.id(), LEAD), Code.NOT_ALLOWED);
        assertThat(f.handler.runs.get()).isEqualTo(1);
    }

    @Test
    void exceptionInBusinessCodeEndsInFailed() {
        Fixture f = Fixture.twoSteps();
        f.handler.failWith = new IllegalStateException("secret detail that must not be logged");
        ApprovalRequest r = f.submitAndApproveAll();
        ApprovalRequest result = f.service.execute(r.id(), LEAD);
        assertThat(result.status()).isEqualTo(Status.FAILED);
        assertThat(f.handler.runs.get()).isEqualTo(1);
        List<AuditEntry> history = f.service.history(r.id());
        assertThat(history.get(history.size() - 1).reason()).isEqualTo("failed: IllegalStateException");
        assertThat(history.toString()).doesNotContain("secret detail");
        // FAILED is final: no automatic retry
        assertCode(() -> f.service.execute(r.id(), LEAD), Code.NOT_ALLOWED);
        assertThat(f.handler.runs.get()).isEqualTo(1);
        f.assertAuditMatchesStatus(r.id());
    }

    // ------------------------------------------------------------ content changes

    @Test
    void contentChangedAfterApprovalBlocksExecution() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submitAndApproveAll();
        f.handler.content.set("2026-02-02..2026-02-20 annual leave");
        assertCode(() -> f.service.execute(r.id(), LEAD), Code.CHANGED);
        assertThat(f.handler.runs.get()).isZero();
        assertThat(f.service.get(r.id()).status()).isEqualTo(Status.INVALIDATED);
        assertCode(() -> f.service.execute(r.id(), LEAD), Code.NOT_ALLOWED);
        f.assertAuditMatchesStatus(r.id());
    }

    @Test
    void changeThenChangeBackStillCountsAsUnchanged() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submitAndApproveAll();
        String original = f.handler.content.get();
        f.handler.content.set("something else");
        f.handler.content.set(original);
        assertThat(f.service.execute(r.id(), LEAD).status()).isEqualTo(Status.EXECUTED);
    }

    @Test
    void contentChangedBeforeLastStepInvalidatesPendingRequest() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();
        f.service.approve(r.id(), LEAD, 1);
        f.handler.content.set("changed");
        assertCode(() -> f.service.approve(r.id(), HR, 2), Code.CHANGED);
        assertThat(f.service.get(r.id()).status()).isEqualTo(Status.INVALIDATED);
        f.assertAuditMatchesStatus(r.id());
    }

    // ------------------------------------------------------------ expiry

    @Test
    void expiryBoundaryIsInclusive() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();
        f.clock.set(r.expiresAt().minusMillis(1));
        assertThat(f.service.get(r.id()).status()).isEqualTo(Status.PENDING);
        assertThat(f.service.approve(r.id(), LEAD, 1).currentStep()).isEqualTo(2);

        f.clock.set(r.expiresAt());
        assertThat(f.service.get(r.id()).status()).isEqualTo(Status.EXPIRED);
        assertCode(() -> f.service.approve(r.id(), HR, 2), Code.EXPIRED);
    }

    @Test
    void readingDoesNotWriteButActingDoes() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();
        f.clock.advance(Duration.ofHours(2));
        assertThat(f.service.get(r.id()).status()).isEqualTo(Status.EXPIRED);
        assertThat(f.storedStatus(r.id())).isEqualTo("PENDING");
        assertCode(() -> f.service.approve(r.id(), LEAD, 1), Code.EXPIRED);
        assertThat(f.storedStatus(r.id())).isEqualTo("EXPIRED");
        assertThat(f.service.history(r.id()).get(1).actor()).isEqualTo("system");
        f.assertAuditMatchesStatus(r.id());
    }

    @Test
    void expireOverdueSweepsOnlyOverdueRequests() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest old1 = f.submit();
        ApprovalRequest old2 = f.submit();
        f.clock.advance(Duration.ofMinutes(30));
        ApprovalRequest fresh = f.submit();
        f.clock.advance(Duration.ofMinutes(31));   // old ones are 61 min old, fresh one 31 min
        assertThat(f.service.expireOverdue()).isEqualTo(2);
        assertThat(f.storedStatus(old1.id())).isEqualTo("EXPIRED");
        assertThat(f.storedStatus(old2.id())).isEqualTo("EXPIRED");
        assertThat(f.storedStatus(fresh.id())).isEqualTo("PENDING");
        assertThat(f.service.expireOverdue()).isZero();
    }

    @Test
    void approvedRequestDoesNotExpire() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submitAndApproveAll();
        f.clock.advance(Duration.ofDays(30));
        assertThat(f.service.expireOverdue()).isZero();
        assertThat(f.service.execute(r.id(), LEAD).status()).isEqualTo(Status.EXECUTED);
    }

    // ------------------------------------------------------------ audit log

    @Test
    void auditLogNeverHoldsTheContent() {
        Fixture f = Fixture.twoSteps();
        f.handler.content.set("TOP-SECRET-WORDS");
        ApprovalRequest r = f.submitAndApproveAll();
        f.service.execute(r.id(), LEAD);
        for (String table : List.of("approval_request", "approval_decision", "approval_audit")) {
            List<String> rows = f.jdbc.query("SELECT * FROM " + table, (rs, i) -> {
                StringBuilder sb = new StringBuilder();
                for (int c = 1; c <= rs.getMetaData().getColumnCount(); c++) {
                    sb.append(rs.getString(c)).append('|');
                }
                return sb.toString();
            });
            assertThat(rows).as(table).isNotEmpty();
            assertThat(String.join("\n", rows)).doesNotContain("TOP-SECRET-WORDS");
        }
        assertThat(f.service.history(r.id()).get(0).contentHash()).hasSize(64);
    }

    @Test
    void auditLogHasNoWayToChangeOrDelete() {
        for (Method m : AuditLog.class.getDeclaredMethods()) {
            String name = m.getName().toLowerCase();
            assertThat(name).doesNotContain("update").doesNotContain("delete").doesNotContain("remove")
                    .doesNotContain("clear").doesNotContain("set");
        }
    }

    @Test
    void auditMatchesStatusAcrossManyPaths() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest a = f.submitAndApproveAll();
        f.service.execute(a.id(), LEAD);
        ApprovalRequest b = f.submit();
        f.service.reject(b.id(), LEAD, "no");
        ApprovalRequest c = f.submit();
        f.service.approve(c.id(), LEAD, 1);
        f.clock.advance(Duration.ofHours(3));
        f.service.expireOverdue();
        for (ApprovalRequest r : List.of(a, b, c)) {
            f.assertAuditMatchesStatus(r.id());
        }
    }

    // ------------------------------------------------------------ callers that already have a transaction

    @Test
    void executeInsideACallersTransactionIsRefusedBecauseARollbackWouldRunItTwice() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submitAndApproveAll();
        TransactionTemplate outer = new TransactionTemplate(new DataSourceTransactionManager(f.dataSource));
        try {
            outer.executeWithoutResult(s -> {
                f.service.execute(r.id(), REQUESTER);
                s.setRollbackOnly();
            });
        } catch (IllegalStateException refused) {
            assertThat(f.handler.runs.get()).isZero();
        }
        f.service.execute(r.id(), REQUESTER);
        assertThat(f.handler.runs.get()).isEqualTo(1);
        assertThat(f.storedStatus(r.id())).isEqualTo("EXECUTED");
    }

    @Test
    void anErrorInBusinessCodeIsStoredAsFailedAndStillThrown() {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submitAndApproveAll();
        f.handler.failWith = new NoClassDefFoundError("missing");
        assertThatThrownBy(() -> f.service.execute(r.id(), REQUESTER)).isInstanceOf(NoClassDefFoundError.class);
        assertThat(f.storedStatus(r.id())).isEqualTo("FAILED");
        f.assertAuditMatchesStatus(r.id());
    }

    @Test
    void namesLongerThanTheirColumnAreABadRequest() {
        Fixture f = Fixture.twoSteps();
        assertCode(() -> f.service.submit("leave", "L-1", "k".repeat(61)), Code.BAD_REQUEST);
        assertCode(() -> f.service.submit("leave", "L".repeat(101), "kim"), Code.BAD_REQUEST);
        assertCode(() -> Actor.of("k".repeat(61)), Code.BAD_REQUEST);
    }
}
