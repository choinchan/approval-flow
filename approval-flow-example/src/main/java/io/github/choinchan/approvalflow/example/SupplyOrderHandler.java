package io.github.choinchan.approvalflow.example;

import io.github.choinchan.approvalflow.ApprovalException;
import io.github.choinchan.approvalflow.ApprovalHandler;
import io.github.choinchan.approvalflow.ApprovalPolicy;
import io.github.choinchan.approvalflow.ApprovalRequest;
import java.time.Duration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Office-supply purchase: team lead first, then finance. Placing the order = setting ordered. */
@Component
class SupplyOrderHandler implements ApprovalHandler {

    static final String KIND = "supply-order";

    private final JdbcTemplate jdbc;

    SupplyOrderHandler(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public ApprovalPolicy policy() {
        return ApprovalPolicy.of(Duration.ofDays(3), "TEAM_LEAD", "FINANCE");
    }

    /** What the approvers looked at: item, quantity and unit price. */
    @Override
    public String currentContent(String subjectRef) {
        return jdbc.query("SELECT item, quantity, unit_price FROM supply_order WHERE id = ?",
                        (rs, i) -> rs.getString("item").length() + ":" + rs.getString("item")
                                + "|" + rs.getInt("quantity") + "|" + rs.getLong("unit_price"),
                        subjectRef)
                .stream().findFirst()
                .orElseThrow(() -> new ApprovalException(ApprovalException.Code.NOT_FOUND, "order is gone"));
    }

    @Override
    public void execute(ApprovalRequest request) {
        jdbc.update("UPDATE supply_order SET ordered = TRUE WHERE id = ?", request.subjectRef());
    }
}
