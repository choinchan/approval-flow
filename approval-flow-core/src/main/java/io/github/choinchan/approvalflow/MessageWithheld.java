package io.github.choinchan.approvalflow;

import java.sql.SQLException;

/**
 * A copy of an exception for the log: class names, SQL state and the full stack, but no messages.
 * Messages of business and database exceptions often quote the data ("Duplicate entry 'kim@...'").
 */
final class MessageWithheld extends Exception {

    private static final int MAX_DEPTH = 10;

    private MessageWithheld(String text) {
        super(text);
    }

    static MessageWithheld of(Throwable t) {
        return copy(t, 0);
    }

    private static MessageWithheld copy(Throwable t, int depth) {
        String text = t.getClass().getName();
        if (t instanceof SQLException sql) {
            text += " [SQLState " + sql.getSQLState() + ", code " + sql.getErrorCode() + "]";
        }
        MessageWithheld copy = new MessageWithheld(text);
        copy.setStackTrace(t.getStackTrace());
        if (depth < MAX_DEPTH) {
            if (t.getCause() != null) {
                copy.initCause(copy(t.getCause(), depth + 1));
            }
            for (Throwable s : t.getSuppressed()) {
                copy.addSuppressed(copy(s, depth + 1));
            }
        }
        return copy;
    }
}
