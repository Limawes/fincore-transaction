package br.com.fincore.transaction.application;

public class IdempotencyConflictException extends RuntimeException {

    public IdempotencyConflictException(String idempotencyKey) {
        super("Idempotency key is already associated with a different transfer payload.");
    }
}
