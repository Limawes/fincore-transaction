package br.com.fincore.transaction.api;

import br.com.fincore.transaction.application.AccountServiceUnavailableException;
import br.com.fincore.transaction.application.IdempotencyConflictException;
import br.com.fincore.transaction.application.TransferRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

@RestControllerAdvice
public class TransferExceptionHandler {

    @ExceptionHandler(IdempotencyConflictException.class)
    ResponseEntity<ProblemDetail> idempotencyConflict(IdempotencyConflictException exception) {
        return problem(HttpStatus.CONFLICT, "Idempotency key conflict", exception.getMessage(),
                "IDEMPOTENCY_CONFLICT");
    }

    @ExceptionHandler(TransferRejectedException.class)
    ResponseEntity<ProblemDetail> transferRejected(TransferRejectedException exception) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "Transfer rejected", exception.getMessage(),
                exception.code());
    }

    @ExceptionHandler(AccountServiceUnavailableException.class)
    ResponseEntity<ProblemDetail> accountUnavailable(AccountServiceUnavailableException exception) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Account service unavailable",
                exception.getMessage(), "ACCOUNT_SERVICE_UNAVAILABLE");
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HandlerMethodValidationException.class})
    ResponseEntity<ProblemDetail> invalidRequest(Exception exception) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid request",
                "The transfer request contains invalid values.", "INVALID_REQUEST");
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<ProblemDetail> missingRequestHeader(MissingRequestHeaderException exception) {
        if ("Idempotency-Key".equalsIgnoreCase(exception.getHeaderName())) {
            return problem(HttpStatus.BAD_REQUEST, "Idempotency-Key required",
                    "The Idempotency-Key header is required.", "IDEMPOTENCY_KEY_REQUIRED");
        }
        return problem(HttpStatus.BAD_REQUEST, "Invalid request",
                "A required request header is missing.", "INVALID_REQUEST");
    }

    private ResponseEntity<ProblemDetail> problem(HttpStatus status, String title,
                                                   String detail, String code) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        problem.setProperty("code", code);
        return ResponseEntity.status(status).body(problem);
    }
}
