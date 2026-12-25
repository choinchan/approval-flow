package io.github.choinchan.approvalflow.example;

import io.github.choinchan.approvalflow.ApprovalException;
import io.github.choinchan.approvalflow.ApprovalException.Code;
import io.github.choinchan.approvalflow.ApprovalRequest;
import io.github.choinchan.approvalflow.ApprovalService;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Office-supply orders. Creating one also files the approval request. */
@RestController
class OrderApi {

    record OrderBody(String item, Integer quantity, Long unitPrice) {
    }

    record OrderView(String id, String item, int quantity, long unitPrice, String requester, boolean ordered) {
    }

    record Created(String orderId, String requestId, String status) {
    }

    private static final Logger log = LoggerFactory.getLogger(OrderApi.class);

    private final JdbcTemplate jdbc;
    private final ApprovalService approvals;

    OrderApi(JdbcTemplate jdbc, ApprovalService approvals) {
        this.jdbc = jdbc;
        this.approvals = approvals;
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    Created create(@RequestHeader(name = "X-User-Id", required = false) String user,
                   @RequestBody OrderBody body) {
        requireUser(user);
        validate(body);
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO supply_order (id, item, quantity, unit_price, requester) VALUES (?,?,?,?,?)",
                id, body.item(), body.quantity(), body.unitPrice(), user);
        ApprovalRequest request;
        try {
            request = approvals.submit(SupplyOrderHandler.KIND, id, user);
        } catch (RuntimeException e) {
            log.error("order saved without an approval request order={} error={}", id, e.getClass().getName());
            throw e;
        }
        return new Created(id, request.id(), request.status().name());
    }

    /** Editing is allowed any time before the order is placed. An edit after approval voids it. */
    @PutMapping("/orders/{id}")
    OrderView change(@RequestHeader(name = "X-User-Id", required = false) String user,
                               @PathVariable String id, @RequestBody OrderBody body) {
        requireUser(user);
        validate(body);
        int changed = jdbc.update("UPDATE supply_order SET item = ?, quantity = ?, unit_price = ?"
                        + " WHERE id = ? AND ordered = FALSE",
                body.item(), body.quantity(), body.unitPrice(), id);
        if (changed != 1) {
            throw new ApprovalException(Code.NOT_ALLOWED, "order does not exist or is already placed");
        }
        return order(id);
    }

    @GetMapping("/orders/{id}")
    OrderView order(@PathVariable String id) {
        return jdbc.query("SELECT id, item, quantity, unit_price, requester, ordered"
                        + " FROM supply_order WHERE id = ?",
                        (rs, i) -> new OrderView(rs.getString("id"), rs.getString("item"),
                                rs.getInt("quantity"), rs.getLong("unit_price"),
                                rs.getString("requester"), rs.getBoolean("ordered")), id)
                .stream().findFirst()
                .orElseThrow(() -> new ApprovalException(Code.NOT_FOUND, "no such order"));
    }

    private static void requireUser(String user) {
        if (user == null || user.isBlank()) {
            throw new ApprovalException(Code.BAD_REQUEST, "X-User-Id header is required");
        }
        if (user.length() > 60) {      // the column size; submit() would refuse it only after the order is saved
            throw new ApprovalException(Code.BAD_REQUEST, "X-User-Id may have 60 characters");
        }
    }

    private static void validate(OrderBody body) {
        if (body == null || body.item() == null || body.item().isBlank() || body.item().length() > 100
                || body.quantity() == null || body.quantity() < 1
                || body.unitPrice() == null || body.unitPrice() < 0) {
            throw new ApprovalException(Code.BAD_REQUEST, "item, quantity (>=1) and unitPrice (>=0) are required");
        }
    }
}
