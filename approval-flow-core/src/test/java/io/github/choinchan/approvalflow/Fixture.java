package io.github.choinchan.approvalflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** A fresh in-memory H2 database, a movable clock and one handler per test. */
final class Fixture {

    static final Actor REQUESTER = Actor.of("kim");
    static final Actor LEAD = Actor.of("lee", "TEAM_LEAD");
    static final Actor HR = Actor.of("park", "HR");

    final MutableClock clock = new MutableClock(Instant.parse("2026-02-02T09:00:00Z"));
    final TestHandler handler;
    final DataSource dataSource;
    final JdbcTemplate jdbc;
    final ApprovalService service;

    Fixture(TestHandler handler) {
        this.handler = handler;
        this.dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "");
        ApprovalSchema.create(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.service = new ApprovalService(jdbc, new DataSourceTransactionManager(dataSource), clock,
                List.of(handler));
    }

    static Fixture twoSteps() {
        return new Fixture(TestHandler.twoSteps());
    }

    ApprovalRequest submit() {
        return service.submit("leave", "L-1", REQUESTER.id());
    }

    ApprovalRequest submitAndApproveAll() {
        ApprovalRequest r = submit();
        service.approve(r.id(), LEAD, 1);
        return service.approve(r.id(), HR, 2);
    }

    String storedStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM approval_request WHERE id = ?", String.class, id);
    }

    /** The audit log must tell the same story as the stored status. */
    void assertAuditMatchesStatus(String id) {
        List<AuditEntry> entries = service.auditLog().list(id);
        assertThat(entries).isNotEmpty();
        assertThat(entries.get(0).from()).isNull();
        assertThat(entries.get(0).to()).isEqualTo(Status.PENDING);
        for (int i = 1; i < entries.size(); i++) {
            assertThat(entries.get(i).from())
                    .as("entry %d starts where entry %d ended", i, i - 1)
                    .isEqualTo(entries.get(i - 1).to());
            if (entries.get(i).from() != entries.get(i).to()) {
                assertThat(Transitions.allowed(entries.get(i).from(), entries.get(i).to())).isTrue();
            }
        }
        assertThat(entries.get(entries.size() - 1).to().name()).isEqualTo(storedStatus(id));
    }
}
