package io.github.choinchan.approvalflow.example;

import io.github.choinchan.approvalflow.Actor;
import io.github.choinchan.approvalflow.ApprovalException;
import io.github.choinchan.approvalflow.ApprovalException.Code;
import io.github.choinchan.approvalflow.ApprovalRequest;
import io.github.choinchan.approvalflow.ApprovalService;
import io.github.choinchan.approvalflow.AuditEntry;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Approval endpoints. Who is calling comes from two demo headers (X-User-Id, X-Roles) that
 * anybody can set: put real authentication in front of this before using it for anything real.
 */
@RestController
class RequestApi {

    record RejectBody(String reason) {
    }

    private final ApprovalService approvals;

    RequestApi(ApprovalService approvals) {
        this.approvals = approvals;
    }

    @GetMapping("/requests/{id}")
    ApprovalRequest get(@PathVariable String id) {
        return approvals.get(id);
    }

    @GetMapping("/requests/{id}/history")
    List<AuditEntry> history(@PathVariable String id) {
        return approvals.history(id);
    }

    @PostMapping("/requests/{id}/approve")
    ApprovalRequest approve(@PathVariable String id, @RequestParam int step,
                            @RequestHeader(name = "X-User-Id", required = false) String user,
                            @RequestHeader(name = "X-Roles", required = false) String roles) {
        return approvals.approve(id, actor(user, roles), step);
    }

    @PostMapping("/requests/{id}/reject")
    ApprovalRequest reject(@PathVariable String id, @RequestBody(required = false) RejectBody body,
                           @RequestHeader(name = "X-User-Id", required = false) String user,
                           @RequestHeader(name = "X-Roles", required = false) String roles) {
        return approvals.reject(id, actor(user, roles), body == null ? null : body.reason());
    }

    @PostMapping("/requests/{id}/execute")
    ApprovalRequest execute(@PathVariable String id,
                            @RequestHeader(name = "X-User-Id", required = false) String user,
                            @RequestHeader(name = "X-Roles", required = false) String roles) {
        return approvals.execute(id, actor(user, roles));
    }

    /** For a scheduler or an operator: stores EXPIRED for every overdue request. */
    @PostMapping("/requests/expire-overdue")
    Map<String, Integer> expireOverdue() {
        return Map.of("expired", approvals.expireOverdue());
    }

    private static Actor actor(String user, String roles) {
        if (user == null || user.isBlank()) {
            throw new ApprovalException(Code.BAD_REQUEST, "X-User-Id header is required");
        }
        Set<String> roleSet = roles == null ? Set.of()
                : Arrays.stream(roles.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                        .collect(Collectors.toSet());
        return new Actor(user, roleSet);
    }
}
