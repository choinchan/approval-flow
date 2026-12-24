package io.github.choinchan.approvalflow.example;

import io.github.choinchan.approvalflow.ApprovalException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** One place that turns the library's refusal codes into HTTP status codes. */
@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler(ApprovalException.class)
    ResponseEntity<Map<String, String>> refused(ApprovalException e) {
        return ResponseEntity.status(statusOf(e.code()))
                .body(Map.of("code", e.code().name(), "message", String.valueOf(e.getMessage())));
    }

    static HttpStatus statusOf(ApprovalException.Code code) {
        return switch (code) {
            case BAD_REQUEST -> HttpStatus.BAD_REQUEST;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case EXPIRED -> HttpStatus.GONE;
            case NOT_ALLOWED, CONFLICT, STEP_ORDER, CHANGED -> HttpStatus.CONFLICT;
        };
    }
}
