package io.github.choinchan.approvalflow;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The one place that says which status moves are allowed.
 *
 * <pre>
 * PENDING   -> APPROVED, REJECTED, EXPIRED, INVALIDATED
 * APPROVED  -> EXECUTING, INVALIDATED
 * EXECUTING -> EXECUTED, FAILED
 * (everything else is final)
 * </pre>
 *
 * Approving a step that is not the last one keeps the request in PENDING; that is
 * recorded in the audit log but is not a status move.
 */
public final class Transitions {

    private static final Map<Status, Set<Status>> TABLE = build();

    private Transitions() {
    }

    private static Map<Status, Set<Status>> build() {
        Map<Status, Set<Status>> table = new EnumMap<>(Status.class);
        for (Status status : Status.values()) {
            table.put(status, EnumSet.noneOf(Status.class));
        }
        table.get(Status.PENDING).addAll(
                EnumSet.of(Status.APPROVED, Status.REJECTED, Status.EXPIRED, Status.INVALIDATED));
        table.get(Status.APPROVED).addAll(EnumSet.of(Status.EXECUTING, Status.INVALIDATED));
        table.get(Status.EXECUTING).addAll(EnumSet.of(Status.EXECUTED, Status.FAILED));
        return table;
    }

    public static boolean allowed(Status from, Status to) {
        return TABLE.get(from).contains(to);
    }

    public static Set<Status> allowedFrom(Status from) {
        return Collections.unmodifiableSet(TABLE.get(from));
    }

    /** Throws {@link ApprovalException.Code#NOT_ALLOWED} when the move is not in the table. */
    public static void require(Status from, Status to) {
        if (!allowed(from, to)) {
            throw ApprovalException.own(ApprovalException.Code.NOT_ALLOWED,
                    "cannot move from " + from + " to " + to);
        }
    }

    /** Human readable form of the table, one line per status. */
    public static String describe() {
        StringBuilder out = new StringBuilder();
        for (Status status : Status.values()) {
            out.append(status).append(" -> ");
            Set<Status> targets = TABLE.get(status);
            out.append(targets.isEmpty() ? "(final)" : targets.toString()).append('\n');
        }
        return out.toString();
    }
}
