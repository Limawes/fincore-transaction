package br.com.fincore.transaction.application;

import br.com.fincore.transaction.api.CreateTransferRequest;
import br.com.fincore.transaction.api.TransferResponse;
import br.com.fincore.transaction.application.AccountClient.AccountDetails;
import br.com.fincore.transaction.security.AuthenticatedUser;
import br.com.fincore.transaction.persistence.TransferRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
public class TransferService {

    private static final String INITIAL_STATUS = "CREATED";
    private static final LocalTime NIGHT_START = LocalTime.of(22, 0);
    private static final LocalTime NIGHT_END = LocalTime.of(6, 0);

    private final TransferRepository repository;
    private final AccountClient accountClient;
    private final BigDecimal perTransferLimit;
    private final BigDecimal dailyLimit;
    private final BigDecimal nightWindowLimit;
    private final ZoneId businessZone;
    private final Clock clock;

    public TransferService(TransferRepository repository,
                           AccountClient accountClient,
                           Clock clock,
                           @Value("${transfer.limits.max-per-transfer}") BigDecimal perTransferLimit,
                           @Value("${transfer.limits.daily}") BigDecimal dailyLimit,
                           @Value("${transfer.limits.night-window}") BigDecimal nightWindowLimit,
                           @Value("${transfer.business-timezone}") String businessTimezone) {
        this.repository = repository;
        this.accountClient = accountClient;
        this.clock = clock;
        this.perTransferLimit = requirePositiveLimit(perTransferLimit, "per-transfer");
        this.dailyLimit = requirePositiveLimit(dailyLimit, "daily");
        this.nightWindowLimit = requirePositiveLimit(nightWindowLimit, "night-window");
        this.businessZone = ZoneId.of(businessTimezone);
    }

    @Transactional
    public TransferResponse accept(AuthenticatedUser user, String authorization,
                                   String idempotencyKey, CreateTransferRequest request) {
        if (request.sourceAccountId().equals(request.destinationAccountId())) {
            throw new TransferRejectedException("SOURCE_EQUALS_DESTINATION",
                    "Source and destination accounts must differ.");
        }

        BigDecimal amount = request.amount().setScale(4);
        String currency = request.currency().toUpperCase(Locale.ROOT);
        String payloadHash = payloadHash(request.sourceAccountId(), request.destinationAccountId(),
                amount, currency);

        repository.lockIdempotencyKey(user.userId(), idempotencyKey);
        Optional<TransferRepository.IdempotencyRecord> existing =
                repository.findIdempotency(user.userId(), idempotencyKey);
        if (existing.isPresent()) {
            TransferRepository.IdempotencyRecord record = existing.get();
            if (record.expiresAt().isAfter(clock.instant())) {
                if (!record.payloadHash().equals(payloadHash)) {
                    throw new IdempotencyConflictException(idempotencyKey);
                }
                return record.toResponse();
            }
            repository.deleteIdempotency(user.userId(), idempotencyKey);
        }

        if (amount.compareTo(perTransferLimit) > 0) {
            throw new TransferRejectedException("PER_TRANSFER_LIMIT_EXCEEDED",
                    "The amount exceeds the per-transfer limit.");
        }

        AccountDetails source = accountClient.findAccount(request.sourceAccountId(), authorization);
        AccountDetails destination = accountClient.findAccount(request.destinationAccountId(), authorization);
        validateAccounts(source, destination, amount, currency);

        reserveLimits(amount, currency);

        UUID transferId = UUID.randomUUID();
        Instant createdAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        repository.insertTransfer(transferId, user, request.sourceAccountId(),
                request.destinationAccountId(), amount, currency, INITIAL_STATUS, createdAt);
        repository.insertIdempotency(user.userId(), idempotencyKey, payloadHash, transferId,
                request.sourceAccountId(), request.destinationAccountId(), amount, currency,
                INITIAL_STATUS, createdAt, createdAt.plus(IdempotencyRetention.DURATION));

        return new TransferResponse(transferId, request.sourceAccountId(), request.destinationAccountId(),
                amount, currency, INITIAL_STATUS, createdAt);
    }

    private void validateAccounts(AccountDetails source, AccountDetails destination,
                                  BigDecimal amount, String currency) {
        if (!source.eligibleForFinancialOperations() || !destination.eligibleForFinancialOperations()) {
            throw new TransferRejectedException("INACTIVE_ACCOUNT",
                    "Both accounts must be eligible for financial operations.");
        }
        if (!source.currency().equalsIgnoreCase(currency)
                || !destination.currency().equalsIgnoreCase(currency)
                || !source.currency().equalsIgnoreCase(destination.currency())) {
            throw new TransferRejectedException("CURRENCY_MISMATCH",
                    "Transfer and account currencies must match.");
        }
        if (source.balance().compareTo(amount) < 0) {
            throw new TransferRejectedException("INSUFFICIENT_BALANCE",
                    "The source account has insufficient balance.");
        }
    }

    private void reserveLimits(BigDecimal amount, String currency) {
        if (amount.compareTo(dailyLimit) > 0) {
            throw new TransferRejectedException("DAILY_LIMIT_EXCEEDED",
                    "The daily transfer limit would be exceeded.");
        }

        ZonedDateTime businessNow = clock.instant().atZone(businessZone);
        Instant dayStart = businessNow.toLocalDate().atStartOfDay(businessZone).toInstant();
        if (!repository.reserveLimit("DAILY", currency, dayStart, amount, dailyLimit)) {
            throw new TransferRejectedException("DAILY_LIMIT_EXCEEDED",
                    "The daily transfer limit would be exceeded.");
        }

        LocalTime time = businessNow.toLocalTime();
        if (!time.isBefore(NIGHT_START) || time.isBefore(NIGHT_END)) {
            if (amount.compareTo(nightWindowLimit) > 0) {
                throw new TransferRejectedException("NIGHT_LIMIT_EXCEEDED",
                        "The night-window transfer limit would be exceeded.");
            }
            Instant nightStart = (time.isBefore(NIGHT_END)
                    ? businessNow.toLocalDate().minusDays(1)
                    : businessNow.toLocalDate())
                    .atTime(NIGHT_START).atZone(businessZone).toInstant();
            if (!repository.reserveLimit("NIGHT", currency, nightStart, amount, nightWindowLimit)) {
                throw new TransferRejectedException("NIGHT_LIMIT_EXCEEDED",
                        "The night-window transfer limit would be exceeded.");
            }
        }
    }

    private String payloadHash(UUID sourceId, UUID destinationId, BigDecimal amount, String currency) {
        return repository.payloadHash(sourceId, destinationId, amount, currency);
    }

    private BigDecimal requirePositiveLimit(BigDecimal limit, String name) {
        if (limit.signum() <= 0) {
            throw new IllegalArgumentException("The " + name + " transfer limit must be positive.");
        }
        return limit;
    }
}
