package com.intrafleettech.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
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

import java.util.stream.Collectors;
import java.util.stream.Stream;

@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ProblemDetail handle(ApiException exception) {
        return ProblemDetail.forStatusAndDetail(exception.status(), exception.getMessage());
    }

    /**
     * A field of the request breaks its rule: say which field and which rule ("speedLimitKmh must be less than or
     * equal to 200") instead of the framework's "Invalid request content". The rejected value is never repeated,
     * so a password that is too short does not come back in the answer or reach a log through it.
     */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException exception, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        String reasons = Stream.concat(
                        exception.getBindingResult().getFieldErrors().stream()
                                .map(error -> error.getField() + " " + error.getDefaultMessage()),
                        exception.getBindingResult().getGlobalErrors().stream().map(error -> error.getDefaultMessage()))
                .distinct().sorted().limit(5).collect(Collectors.joining("; "));
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status,
                reasons.isEmpty() ? "The request is not valid" : "Not accepted: " + reasons);
        return handleExceptionInternal(exception, body, headers, status, request);
    }

    /** A row is busy (for example a tracker whose history is being moved): the caller tries again. */
    @ExceptionHandler(PessimisticLockingFailureException.class)
    ProblemDetail handle(PessimisticLockingFailureException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "The record is being changed by something else; try again in a moment");
    }

    /** Unique keys and foreign keys: report a conflict without leaking constraint or table names. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail handle(DataIntegrityViolationException exception) {
        log.info("Data integrity violation: {}", exception.getMostSpecificCause().getMessage());
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "The change conflicts with existing data (duplicate value or invalid reference)");
    }
}
