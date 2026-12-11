package br.com.fincore.transaction.persistence;

import br.com.fincore.transaction.api.TransferResponse;
import br.com.fincore.transaction.security.AuthenticatedUser;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TransferRepository {

    private final JdbcTemplate jdbcTemplate;

    public TransferRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void lockIdempotencyKey(UUID userId, String idempotencyKey) {
        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
                statement.setString(1, userId + ":" + idempotencyKey);
                statement.execute();
            }
            return null;
        });
    }

    public Optional<IdempotencyRecord> findIdempotency(UUID userId, String idempotencyKey) {
        List<IdempotencyRecord> records = jdbcTemplate.query(
                "SELECT payload_hash, transfer_id, source_account_id, destination_account_id, amount, "
                        + "currency, response_status, response_created_at, expires_at "
                        + "FROM transfer_idempotency WHERE user_id = ? AND idempotency_key = ?",
                (resultSet, rowNumber) -> new IdempotencyRecord(
                        resultSet.getString("payload_hash"),
                        resultSet.getObject("transfer_id", UUID.class),
                        resultSet.getObject("source_account_id", UUID.class),
                        resultSet.getObject("destination_account_id", UUID.class),
                        resultSet.getBigDecimal("amount"),
                        resultSet.getString("currency"),
                        resultSet.getString("response_status"),
                        resultSet.getTimestamp("response_created_at").toInstant(),
                        resultSet.getTimestamp("expires_at").toInstant()),
                userId, idempotencyKey);
        return records.stream().findFirst();
    }

    public void deleteIdempotency(UUID userId, String idempotencyKey) {
        jdbcTemplate.update(
                "DELETE FROM transfer_idempotency WHERE user_id = ? AND idempotency_key = ?",
                userId, idempotencyKey);
    }

    public void insertTransfer(UUID transferId, AuthenticatedUser user, UUID sourceAccountId,
                               UUID destinationAccountId, BigDecimal amount, String currency,
                               String status, Instant createdAt) {
        jdbcTemplate.update(
                "INSERT INTO transfers (id, user_id, customer_id, source_account_id, "
                        + "destination_account_id, amount, currency, status, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                transferId, user.userId(), user.customerId(), sourceAccountId,
                destinationAccountId, amount, currency, status, Timestamp.from(createdAt));
    }

    public void insertIdempotency(UUID userId, String idempotencyKey, String payloadHash,
                                  UUID transferId, UUID sourceAccountId, UUID destinationAccountId,
                                  BigDecimal amount, String currency, String responseStatus,
                                  Instant createdAt, Instant expiresAt) {
        jdbcTemplate.update(
                "INSERT INTO transfer_idempotency (user_id, idempotency_key, payload_hash, "
                        + "transfer_id, source_account_id, destination_account_id, amount, currency, "
                        + "response_status, response_created_at, created_at, expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                userId, idempotencyKey, payloadHash, transferId, sourceAccountId,
                destinationAccountId, amount, currency, responseStatus,
                Timestamp.from(createdAt), Timestamp.from(createdAt), Timestamp.from(expiresAt));
    }

    public Optional<TransferRecord> lockTransfer(UUID transferId) {
        List<TransferRecord> records = jdbcTemplate.query(
                "SELECT id, source_account_id, destination_account_id, amount, currency, status, created_at "
                        + "FROM transfers WHERE id = ? FOR UPDATE",
                (resultSet, rowNumber) -> new TransferRecord(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("source_account_id", UUID.class),
                        resultSet.getObject("destination_account_id", UUID.class),
                        resultSet.getBigDecimal("amount"),
                        resultSet.getString("currency"),
                        resultSet.getString("status"),
                        resultSet.getTimestamp("created_at").toInstant()),
                transferId);
        return records.stream().findFirst();
    }

    public Optional<TransferRecord> findTransfer(UUID transferId, UUID customerId) {
        List<TransferRecord> records = customerId == null
                ? jdbcTemplate.query(
                        "SELECT id, source_account_id, destination_account_id, amount, currency, status, created_at "
                                + "FROM transfers WHERE id = ?",
                        transferRowMapper(), transferId)
                : jdbcTemplate.query(
                        "SELECT id, source_account_id, destination_account_id, amount, currency, status, created_at "
                                + "FROM transfers WHERE id = ? AND customer_id = ?",
                        transferRowMapper(), transferId, customerId);
        return records.stream().findFirst();
    }

    private org.springframework.jdbc.core.RowMapper<TransferRecord> transferRowMapper() {
        return (resultSet, rowNumber) -> new TransferRecord(
                resultSet.getObject("id", UUID.class),
                resultSet.getObject("source_account_id", UUID.class),
                resultSet.getObject("destination_account_id", UUID.class),
                resultSet.getBigDecimal("amount"),
                resultSet.getString("currency"),
                resultSet.getString("status"),
                resultSet.getTimestamp("created_at").toInstant());
    }

    public void transitionTransfer(UUID transferId, String fromStatus, String toStatus) {
        int updated = jdbcTemplate.update(
                "UPDATE transfers SET status = ? WHERE id = ? AND status = ?",
                toStatus, transferId, fromStatus);
        if (updated == 0) {
            throw new IllegalStateException("Transfer state transition is not permitted.");
        }
    }

    public void updateIdempotencyStatus(UUID transferId, String status) {
        jdbcTemplate.update(
                "UPDATE transfer_idempotency SET response_status = ? WHERE transfer_id = ?",
                status, transferId);
    }

    public boolean reserveLimit(String bucketType, String currency, Instant bucketStart,
                               BigDecimal amount, BigDecimal maximum) {
        List<BigDecimal> updatedAmount = jdbcTemplate.query(
                "INSERT INTO transfer_limit_usage (bucket_type, currency, bucket_start, used_amount) "
                        + "VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (bucket_type, currency, bucket_start) DO UPDATE "
                        + "SET used_amount = transfer_limit_usage.used_amount + EXCLUDED.used_amount "
                        + "WHERE transfer_limit_usage.used_amount + EXCLUDED.used_amount <= ? "
                        + "RETURNING used_amount",
                (statement) -> {
                    statement.setString(1, bucketType);
                    statement.setString(2, currency);
                    statement.setTimestamp(3, Timestamp.from(bucketStart));
                    statement.setBigDecimal(4, amount);
                    statement.setBigDecimal(5, maximum);
                },
                (resultSet, rowNumber) -> resultSet.getBigDecimal(1));
        return !updatedAmount.isEmpty();
    }

    public int deleteExpiredIdempotency(Instant now) {
        return jdbcTemplate.update(
                "DELETE FROM transfer_idempotency WHERE expires_at <= ?", Timestamp.from(now));
    }

    public String payloadHash(UUID sourceId, UUID destinationId, BigDecimal amount, String currency) {
        String canonical = sourceId + "|" + destinationId + "|"
                + amount.stripTrailingZeros().toPlainString() + "|" + currency;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

    public record IdempotencyRecord(String payloadHash, UUID transferId, UUID sourceAccountId,
                                    UUID destinationAccountId, BigDecimal amount, String currency,
                                    String status, Instant createdAt, Instant expiresAt) {

        public TransferResponse toResponse() {
            return new TransferResponse(transferId, sourceAccountId, destinationAccountId,
                    amount, currency, status, createdAt);
        }
    }

    public record TransferRecord(UUID transferId, UUID sourceAccountId, UUID destinationAccountId,
                                 BigDecimal amount, String currency, String status,
                                 Instant createdAt) {
        public TransferResponse toResponse() {
            return new TransferResponse(transferId, sourceAccountId, destinationAccountId,
                    amount, currency, status, createdAt);
        }
    }
}
