package io.github.choinchan.approvalflow;

/** What a kind of request needs from the application. One handler per kind. */
public interface ApprovalHandler {

    String kind();

    ApprovalPolicy policy();

    /**
     * The current content of the thing being approved, in a stable text form. The library only
     * keeps its SHA-256 and compares it again before every approval and before execution.
     * Throw {@link ApprovalException} with NOT_FOUND if the subject no longer exists.
     */
    String currentContent(String subjectRef);

    /** The business action. Runs at most once per request. */
    void execute(ApprovalRequest request) throws Exception;
}
