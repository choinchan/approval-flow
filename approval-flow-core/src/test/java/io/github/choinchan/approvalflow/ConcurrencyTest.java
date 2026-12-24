package io.github.choinchan.approvalflow;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.choinchan.approvalflow.ApprovalException.Code;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 20 threads start at the same moment and hit the same request. */
class ConcurrencyTest {

    private static final int THREADS = 20;

    private record Outcome(ApprovalRequest request, ApprovalException refusal) {
    }

    private static List<Outcome> raceAll(Callable<ApprovalRequest> action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            CountDownLatch ready = new CountDownLatch(THREADS);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Outcome>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        return new Outcome(action.call(), null);
                    } catch (ApprovalException e) {
                        return new Outcome(null, e);
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<Outcome> outcomes = new ArrayList<>();
            for (Future<Outcome> future : futures) {
                outcomes.add(future.get(30, TimeUnit.SECONDS));   // any other exception fails the test here
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void twentyThreadsExecuteBusinessCodeRunsOnce() throws Exception {
        Fixture f = Fixture.twoSteps();
        f.handler.delayMillis = 100;   // keep the first runner busy so the others really overlap
        ApprovalRequest r = f.submitAndApproveAll();

        List<Outcome> outcomes = raceAll(() -> f.service.execute(r.id(), Fixture.LEAD));

        long winners = outcomes.stream().filter(o -> o.request() != null).count();
        assertThat(winners).isEqualTo(1);
        assertThat(f.handler.runs.get()).isEqualTo(1);
        assertThat(f.storedStatus(r.id())).isEqualTo("EXECUTED");
        assertThat(outcomes.stream().filter(o -> o.refusal() != null).map(o -> o.refusal().code()))
                .allMatch(code -> code == Code.NOT_ALLOWED || code == Code.CONFLICT);
        f.assertAuditMatchesStatus(r.id());
        assertThat(f.service.history(r.id())).hasSize(5);   // submitted, 2 approvals, executing, executed
    }

    @Test
    void twentyThreadsApproveSameStepOnlyOneCounts() throws Exception {
        Fixture f = Fixture.twoSteps();
        ApprovalRequest r = f.submit();

        List<Outcome> outcomes = raceAll(() -> f.service.approve(r.id(), Fixture.LEAD, 1));

        assertThat(outcomes.stream().filter(o -> o.request() != null).count()).isEqualTo(1);
        assertThat(outcomes.stream().filter(o -> o.refusal() != null).map(o -> o.refusal().code()))
                .allMatch(code -> code == Code.CONFLICT || code == Code.STEP_ORDER);
        assertThat(f.service.get(r.id()).currentStep()).isEqualTo(2);
        assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM approval_decision WHERE request_id = ?",
                Integer.class, r.id())).isEqualTo(1);
        f.assertAuditMatchesStatus(r.id());
    }

    @Test
    void approveAndRejectRaceEndsInExactlyOneFinalAnswer() throws Exception {
        TestHandler handler = new TestHandler(ApprovalPolicy.of(TestHandler.TTL, "TEAM_LEAD"));
        Fixture f = new Fixture(handler);
        ApprovalRequest r = f.submit();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            Future<String> approve = pool.submit(() -> attempt(go, () -> f.service.approve(r.id(), Fixture.LEAD, 1)));
            Future<String> reject = pool.submit(() -> attempt(go, () -> f.service.reject(r.id(), Fixture.LEAD, "no")));
            go.countDown();
            String a = approve.get(30, TimeUnit.SECONDS);
            String b = reject.get(30, TimeUnit.SECONDS);
            assertThat(List.of(a, b)).containsOnlyOnce("ok");
        } finally {
            pool.shutdownNow();
        }
        assertThat(f.storedStatus(r.id())).isIn("APPROVED", "REJECTED");
        f.assertAuditMatchesStatus(r.id());
    }

    private static String attempt(CountDownLatch go, Callable<ApprovalRequest> action) throws Exception {
        go.await();
        try {
            action.call();
            return "ok";
        } catch (ApprovalException e) {
            return e.code().name();
        }
    }
}
