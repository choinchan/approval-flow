package io.github.choinchan.approvalflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The log must lead to the cause, and must not carry people, content or exception messages. */
class LogTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(ApprovalService.class);
    private final ListAppender<ILoggingEvent> seen = new ListAppender<>();
    private final Fixture f = Fixture.twoSteps();

    @BeforeEach
    void listen() {
        seen.start();
        logger.addAppender(seen);
    }

    @AfterEach
    void stop() {
        logger.detachAppender(seen);
    }

    private static String text(ILoggingEvent e) {
        return e.getLevel() + " " + e.getFormattedMessage()
                + (e.getThrowableProxy() == null ? "" : "\n" + ThrowableProxyUtil.asString(e.getThrowableProxy()));
    }

    private String all() {
        return String.join("\n", seen.list.stream().map(LogTest::text).toList());
    }

    private List<String> at(Level level) {
        return seen.list.stream().filter(e -> e.getLevel() == level).map(LogTest::text).toList();
    }

    @Test
    void aFailureShowsTheRootCauseAndThePlaceButNoMessage() {
        ApprovalRequest r = f.submitAndApproveAll();
        f.handler.failWith = new IllegalStateException("could not mail hong@example.com",
                new SQLException("Duplicate entry '010-1234-5678'", "23505", 1062));

        f.service.execute(r.id(), Fixture.LEAD);

        assertThat(at(Level.ERROR)).singleElement().asString()
                .contains("request=" + r.id(), "kind=leave", "java.lang.IllegalStateException",
                        "SQLState 23505, code 1062", "LogTest.java");
        assertThat(all()).contains("from=EXECUTING to=FAILED")
                .doesNotContain("hong@example.com", "010-1234-5678");
    }

    @Test
    void whenTheOutcomeCannotBeStoredTheLogSaysHowTheWorkEnded() {
        ApprovalRequest r = f.submitAndApproveAll();
        f.jdbc.execute("ALTER TABLE approval_audit ADD CONSTRAINT no_executed CHECK (to_status <> 'EXECUTED')");

        assertThatThrownBy(() -> f.service.execute(r.id(), Fixture.LEAD)).isInstanceOf(RuntimeException.class);

        assertThat(f.storedStatus(r.id())).isEqualTo("EXECUTING");
        assertThat(at(Level.ERROR)).singleElement().asString()
                .contains("outcome not confirmed", "request=" + r.id(), "outcome=EXECUTED", "SQLState 23513");
    }

    @Test
    void refusalsWithTheSameCodeCanBeToldApart() {
        ApprovalRequest r = f.submit();
        assertThatThrownBy(() -> f.service.approve(r.id(), Fixture.REQUESTER, 1));
        assertThatThrownBy(() -> f.service.approve(r.id(), Fixture.HR, 1));
        assertThat(all()).contains("code=FORBIDDEN reason=\"the requester cannot approve their own request\"",
                "code=FORBIDDEN reason=\"step 1 needs role TEAM_LEAD\"");
    }

    @Test
    void peopleContentReasonsAndForeignIdsStayOut() {
        ApprovalRequest r = f.service.submit("leave", "subject-of-hong", "hong-gildong");
        f.service.reject(r.id(), Actor.of("lee-sunsin", "TEAM_LEAD"), "call me at 010-1234-5678");
        assertThatThrownBy(() -> f.service.approve("hong@example.com\nfake line", Fixture.LEAD, 1));
        assertThatThrownBy(() -> f.service.submit("kind-of-hong", "x", "y"));
        assertThat(all()).contains("to=REJECTED", "request=(malformed) code=NOT_FOUND", "reason=\"unknown kind\"")
                .doesNotContain("hong", "lee-sunsin", "010-1234", "fake line", "annual leave");
    }

    @Test
    void aMoveUndoneByTheCallersTransactionIsNotReportedAsDone() {
        ApprovalRequest r = f.submit();
        seen.list.clear();
        new TransactionTemplate(new DataSourceTransactionManager(f.dataSource)).executeWithoutResult(s -> {
            f.service.approve(r.id(), Fixture.LEAD, 1);
            s.setRollbackOnly();
        });
        assertThat(seen.list).singleElement().extracting(LogTest::text).asString()
                .startsWith("WARN approval move undone by the caller's transaction");
    }

    /** SUPPORTS opens a scope without a transaction: the approval commits by itself, whatever the scope does. */
    @Test
    void aScopeWithoutATransactionDoesNotHideTheMove() {
        ApprovalRequest r = f.submit();
        seen.list.clear();
        TransactionTemplate scope = new TransactionTemplate(new DataSourceTransactionManager(f.dataSource));
        scope.setPropagationBehavior(TransactionTemplate.PROPAGATION_SUPPORTS);
        scope.executeWithoutResult(s -> {
            f.service.approve(r.id(), Fixture.LEAD, 1);
            s.setRollbackOnly();
        });
        assertThat(f.service.get(r.id()).currentStep()).isEqualTo(2);
        assertThat(seen.list).singleElement().extracting(LogTest::text).asString().startsWith("INFO approval moved");
    }

    @Test
    void anInvalidatedRequestSaysWhetherTheContentChangedOrIsGone() {
        ApprovalRequest r = f.submitAndApproveAll();
        f.handler.content.set("something else");
        assertThatThrownBy(() -> f.service.execute(r.id(), Fixture.LEAD));
        assertThat(all()).contains("cause=HASH_DIFFERS", "from=APPROVED to=INVALIDATED", "code=CHANGED")
                .doesNotContain("something else");
    }
}
