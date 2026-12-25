package io.github.choinchan.approvalflow;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** A leave-request handler whose content and behaviour the test controls. */
final class TestHandler implements ApprovalHandler {

    static final Duration TTL = Duration.ofHours(1);

    final AtomicReference<String> content = new AtomicReference<>("2026-02-02..2026-02-04 annual leave");
    final AtomicInteger runs = new AtomicInteger();
    volatile Throwable failWith;
    volatile long delayMillis;
    private final ApprovalPolicy policy;

    TestHandler(ApprovalPolicy policy) {
        this.policy = policy;
    }

    static TestHandler twoSteps() {
        return new TestHandler(ApprovalPolicy.of(TTL, "TEAM_LEAD", "HR"));
    }

    @Override
    public String kind() {
        return "leave";
    }

    @Override
    public ApprovalPolicy policy() {
        return policy;
    }

    @Override
    public String currentContent(String subjectRef) {
        return subjectRef + ":" + content.get();
    }

    @Override
    public void execute(ApprovalRequest request) throws Exception {
        runs.incrementAndGet();
        if (delayMillis > 0) {
            Thread.sleep(delayMillis);
        }
        if (failWith != null) {
            if (failWith instanceof Error error) {
                throw error;
            }
            throw (Exception) failWith;
        }
    }
}
