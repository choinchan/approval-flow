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

    public ApprovalException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public ApprovalException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
