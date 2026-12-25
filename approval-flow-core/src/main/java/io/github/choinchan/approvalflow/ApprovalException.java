package io.github.choinchan.approvalflow;

/** Every refusal of the library. Messages never contain request content. */
public class ApprovalException extends RuntimeException {

    public enum Code {
        BAD_REQUEST,
        NOT_FOUND,
        /** The status does not allow this action. */
        NOT_ALLOWED,
        /** Someone else changed the request at the same time. */
        CONFLICT,
        /** Wrong role, or approving one's own request. */
        FORBIDDEN,
        /** Approving a step that is not the current one. */
        STEP_ORDER,
        EXPIRED,
        /** The content changed after the request was made. */
        CHANGED
    }

    private final Code code;
    private final String logText;

    public ApprovalException(Code code, String message) {
        super(message);
        this.code = code;
        this.logText = null;
    }

    public ApprovalException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.logText = null;
    }

    private ApprovalException(Code code, String message, String logText, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.logText = logText;
    }

    /** For the library's own fixed texts, which may be logged. A handler's message never is. */
    static ApprovalException own(Code code, String message, String logText, Throwable cause) {
        return new ApprovalException(code, message, logText, cause);
    }

    static ApprovalException own(Code code, String message) {
        return new ApprovalException(code, message, message, null);
    }

    String logText() {
        return logText == null ? "(message not logged)" : logText;
    }

    public Code code() {
        return code;
    }
}
