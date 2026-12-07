package br.com.fincore.transaction.persistence;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;

@Component
public class IdempotencyCleanup {

    private final TransferRepository repository;
    private final Clock clock;

    public IdempotencyCleanup(TransferRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${transfer.idempotency.cleanup-interval:3600000}")
    public void removeExpiredRecords() {
        repository.deleteExpiredIdempotency(clock.instant());
    }
}
