package dev.vaultrail.common;

import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** The base class already turns Spring's own errors (bad JSON, missing header) into problem documents. */
@RestControllerAdvice
class ProblemHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ProblemHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> refused(ApiException e) {
        ErrorCode code = e.code();
        return ResponseEntity.status(code.status())
                .body(Problems.of(code.status(), code.name(), code.title(), e.getMessage()));
    }

    /**
     * 503 and not 409: nothing about the request is wrong and the client should not change it. It
     * should send the same request, with the same idempotency key, a little later.
     */
    @ExceptionHandler(ContentionException.class)
    ResponseEntity<ProblemDetail> contention(ContentionException e) {
        HttpStatus status = HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(Problems.of(status, "CONTENTION", "Too much contention", e.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e) {
        log.error("unhandled exception", e);
        HttpStatus status = HttpStatus.INTERNAL_SERVER_ERROR;
        return ResponseEntity.status(status)
                .body(Problems.of(status, "INTERNAL_ERROR", "Internal error", "The error has been logged."));
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        Map<String, String> fields = new TreeMap<>();
        e.getBindingResult().getFieldErrors().forEach(f -> fields.putIfAbsent(f.getField(), f.getDefaultMessage()));
        ProblemDetail problem = Problems.of(
                HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid request", "One or more fields are invalid.");
        problem.setProperty("fields", fields);
        return ResponseEntity.badRequest().body(problem);
    }
}
