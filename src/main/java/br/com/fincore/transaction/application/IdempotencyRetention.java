package br.com.fincore.transaction.application;

import java.time.Duration;

public final class IdempotencyRetention {

    public static final Duration DURATION = Duration.ofDays(7);

    private IdempotencyRetention() {
    }
}
