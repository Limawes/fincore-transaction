package br.com.fincore.transaction;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.QueueDispatcher;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TransferApiIntegrationTest.TestClockConfiguration.class)
class TransferApiIntegrationTest {

    private static final String JWT_SECRET = "test-jwt-secret-with-sufficient-length";
    private static final UUID CUSTOMER_ID = UUID.fromString("97378f35-bb15-4f2a-9736-13dc88973d9b");
    private static final UUID USER_ID = UUID.fromString("5b0d6150-2199-44f2-b946-a6383a18d90e");
    private static final UUID SOURCE_ID = UUID.fromString("12bc48e4-8e10-42f3-88d0-744d48b71428");
    private static final UUID DESTINATION_ID = UUID.fromString("adc76865-cdb1-4f9a-a139-9323bb43ca5e");
    private static final MockWebServer ACCOUNT_SERVER = startAccountServer();
    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    @Container
    private static final PostgreSQLContainer<?> DATABASE =
            new PostgreSQLContainer<>("postgres:16-alpine");

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MutableClock clock;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
        registry.add("spring.datasource.username", DATABASE::getUsername);
        registry.add("spring.datasource.password", DATABASE::getPassword);
        registry.add("jwt.secret.key", () -> JWT_SECRET);
        registry.add("jwt.issuer", () -> "api-fincore");
        registry.add("jwt.audience", () -> "fincore-api");
        registry.add("account.base-url", () -> ACCOUNT_SERVER.url("/fincore").toString());
    }

    @AfterAll
    static void stopAccountServer() throws IOException {
        ACCOUNT_SERVER.shutdown();
    }

    @BeforeEach
    void resetState() {
        jdbcTemplate.update("DELETE FROM transfer_idempotency");
        jdbcTemplate.update("DELETE FROM transfers");
        jdbcTemplate.update("DELETE FROM transfer_limit_usage");
        clock.set(Instant.parse("2026-12-07T15:00:00Z"));
        ACCOUNT_SERVER.setDispatcher(new QueueDispatcher());
    }

    @Test
    void sameUserAndKeyAndPayloadReturnTheOriginalTransfer() throws Exception {
        enqueueValidAccounts();
        String body = transferBody("125.50");

        JsonNode first = objectMapper.readTree(
                postTransfer("payment-2026-001", body).body());
        UUID transferId = UUID.fromString(first.path("transferId").asText());
        ACCOUNT_SERVER.enqueue(movementResponse(transferId, "DEBIT", "374.50"));
        ACCOUNT_SERVER.enqueue(movementResponse(transferId, "CREDIT", "625.50"));
        HttpResponse<String> retry = postTransfer("payment-2026-001", body);
        JsonNode retryBody = objectMapper.readTree(retry.body());

        assertThat(first.path("status").asText()).isEqualTo("CREATED");
        assertThat(first.path("transferId").asText()).isNotBlank();
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retryBody.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(retryBody.path("transferId").asText()).isEqualTo(first.path("transferId").asText());
    }

    @Test
    void successfulTransferCompletesExactlyOnceAndIsQueryableById() throws Exception {
        enqueueValidAccounts();
        String body = transferBody("125.50");

        JsonNode accepted = objectMapper.readTree(
                postTransfer("payment-2026-021", body).body());
        UUID transferId = UUID.fromString(accepted.path("transferId").asText());
        int requestsBeforeProcessing = ACCOUNT_SERVER.getRequestCount();
        ACCOUNT_SERVER.takeRequest();
        ACCOUNT_SERVER.takeRequest();

        ACCOUNT_SERVER.enqueue(movementResponse(transferId, "DEBIT", "374.50"));
        ACCOUNT_SERVER.enqueue(movementResponse(transferId, "CREDIT", "625.50"));

        HttpResponse<String> processed = postTransfer("payment-2026-021", body);
        HttpResponse<String> processedAgain = postTransfer("payment-2026-021", body);
        HttpResponse<String> queried = getTransfer(transferId);

        assertThat(processed.statusCode()).isEqualTo(201);
        assertThat(objectMapper.readTree(processed.body()).path("status").asText())
                .isEqualTo("COMPLETED");
        assertThat(processedAgain.statusCode()).isEqualTo(201);
        assertThat(objectMapper.readTree(processedAgain.body()).path("status").asText())
                .isEqualTo("COMPLETED");
        assertThat(queried.statusCode()).isEqualTo(200);

        JsonNode transfer = objectMapper.readTree(queried.body());
        assertThat(transfer.path("transferId").asText()).isEqualTo(transferId.toString());
        assertThat(transfer.path("amount").decimalValue()).isEqualByComparingTo("125.50");
        assertThat(transfer.path("currency").asText()).isEqualTo("BRL");
        assertThat(transfer.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, transferId))
                .isEqualTo("COMPLETED");
        assertThat(ACCOUNT_SERVER.getRequestCount()).isEqualTo(requestsBeforeProcessing + 2);

        RecordedRequest debit = ACCOUNT_SERVER.takeRequest();
        RecordedRequest credit = ACCOUNT_SERVER.takeRequest();
        String debitBody = debit.getBody().readUtf8();
        String creditBody = credit.getBody().readUtf8();
        assertThat(debit.getPath()).endsWith("/api/v1/accounts/" + SOURCE_ID + "/debit");
        assertThat(credit.getPath()).endsWith("/api/v1/accounts/" + DESTINATION_ID + "/credit");
        assertThat(debitBody).contains("\"amount\":125.5000", "\"currency\":\"BRL\"");
        assertThat(creditBody).contains("\"amount\":125.5000", "\"currency\":\"BRL\"");
        UUID debitCommandId = UUID.fromString(objectMapper.readTree(debitBody).path("commandId").asText());
        UUID creditCommandId = UUID.fromString(objectMapper.readTree(creditBody).path("commandId").asText());
        assertThat(debitCommandId).isEqualTo(UUID.nameUUIDFromBytes(
                ("fincore-transfer:" + transferId + ":DEBIT").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(creditCommandId).isEqualTo(UUID.nameUUIDFromBytes(
                ("fincore-transfer:" + transferId + ":CREDIT").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Test
    void retryFromProcessingRemainsMonotonicAndDoesNotAdvanceToCompletedBeforeBothMovements() throws Exception {
        enqueueValidAccounts();
        String body = transferBody("125.50");

        JsonNode accepted = objectMapper.readTree(
                postTransfer("payment-2026-022", body).body());
        UUID transferId = UUID.fromString(accepted.path("transferId").asText());
        ACCOUNT_SERVER.takeRequest();
        ACCOUNT_SERVER.takeRequest();
        jdbcTemplate.update("UPDATE transfers SET status = 'PROCESSING' WHERE id = ?", transferId);

        ACCOUNT_SERVER.enqueue(movementResponse(transferId, "DEBIT", "374.50"));
        ACCOUNT_SERVER.enqueue(movementResponse(transferId, "CREDIT", "625.50"));

        HttpResponse<String> retried = postTransfer("payment-2026-022", body);

        assertThat(retried.statusCode()).isEqualTo(201);
        assertThat(objectMapper.readTree(retried.body()).path("status").asText())
                .isEqualTo("COMPLETED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM transfers WHERE id = ?", String.class, transferId))
                .isEqualTo("COMPLETED");
    }

    @Test
    void sameUserAndKeyWithDifferentPayloadReturnsConflict() throws Exception {
        enqueueValidAccounts();
        HttpResponse<String> first = postTransfer("payment-2026-002", transferBody("125.50"));
        HttpResponse<String> conflicting = postTransfer("payment-2026-002", transferBody("126.50"));

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(conflicting.statusCode()).isEqualTo(409);
        assertThat(objectMapper.readTree(conflicting.body()).path("code").asText())
                .isEqualTo("IDEMPOTENCY_CONFLICT");
    }

    @Test
    void idempotencyKeyIsScopedToAuthenticatedUser() throws Exception {
        enqueueValidAccounts();
        enqueueValidAccounts();

        JsonNode first = objectMapper.readTree(
                postTransfer("payment-2026-017", transferBody("125.50")).body());
        JsonNode second = objectMapper.readTree(
                postTransfer("payment-2026-017", transferBody("125.50"),
                        UUID.fromString("6cd96c10-1a71-47cb-b1ec-7318a2380860")).body());

        assertThat(first.path("transferId").asText()).isNotEqualTo(second.path("transferId").asText());
    }

    @Test
    void idempotencyKeyCanBeReusedAfterSevenDays() throws Exception {
        enqueueValidAccounts();
        Instant acceptedAt = clock.instant();
        JsonNode original = objectMapper.readTree(
                postTransfer("payment-2026-018", transferBody("125.50")).body());
        UUID transferId = UUID.fromString(original.path("transferId").asText());
        ACCOUNT_SERVER.enqueue(movementResponse(transferId, "DEBIT", "374.50"));
        ACCOUNT_SERVER.enqueue(movementResponse(transferId, "CREDIT", "625.50"));

        clock.set(acceptedAt.plusSeconds(7 * 24 * 60 * 60L - 1));
        JsonNode beforeExpiry = objectMapper.readTree(
                postTransfer("payment-2026-018", transferBody("125.50")).body());

        clock.set(acceptedAt.plusSeconds(7 * 24 * 60 * 60L));
        enqueueValidAccounts();
        JsonNode afterExpiry = objectMapper.readTree(
                postTransfer("payment-2026-018", transferBody("125.50")).body());

        assertThat(beforeExpiry.path("transferId").asText())
                .isEqualTo(original.path("transferId").asText());
        assertThat(afterExpiry.path("transferId").asText())
                .isNotEqualTo(original.path("transferId").asText());
    }

    @Test
    void transferRequiresAnIdempotencyKey() throws Exception {
        enqueueValidAccounts();
        HttpResponse<String> accepted = postTransfer("payment-2026-020", transferBody("125.50"));
        HttpResponse<String> response = postTransferWithoutKey(transferBody("125.50"));

        assertThat(accepted.statusCode()).isEqualTo(201);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(objectMapper.readTree(response.body()).path("code").asText())
                .isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void transferRequiresAnAuthenticatedUser() throws Exception {
        HttpResponse<String> response = postTransferWithoutAuthentication(transferBody("125.50"));

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void nonPositiveAmountIsRejectedAsInvalidRequest() throws Exception {
        HttpResponse<String> response = postTransfer("payment-2026-019", transferBody("0"));

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(response.body()).path("code").asText())
                .isEqualTo("INVALID_REQUEST");
    }

    @Test
    void accountNotOwnedByTheAuthenticatedCustomerIsRejected() throws Exception {
        ACCOUNT_SERVER.enqueue(accountResponse(SOURCE_ID));
        ACCOUNT_SERVER.enqueue(new MockResponse().setResponseCode(404));

        HttpResponse<String> response = postTransfer("payment-2026-003", transferBody("125.50"));

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(objectMapper.readTree(response.body()).path("code").asText())
                .isEqualTo("ACCOUNT_NOT_FOUND");
    }

    @Test
    void sameSourceAndDestinationAreRejected() throws Exception {
        HttpResponse<String> response = postTransfer(
                "payment-2026-004", transferBody(SOURCE_ID, SOURCE_ID, "125.50", "BRL"));

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(objectMapper.readTree(response.body()).path("code").asText())
                .isEqualTo("SOURCE_EQUALS_DESTINATION");
    }

    @Test
    void insufficientBalanceIsRejectedBeforeTransferAcceptance() throws Exception {
        ACCOUNT_SERVER.enqueue(accountResponse(SOURCE_ID, "BRL", "100.00", true));
        ACCOUNT_SERVER.enqueue(accountResponse(DESTINATION_ID, "BRL", "500.00", true));

        HttpResponse<String> response = postTransfer("payment-2026-005", transferBody("125.50"));

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(objectMapper.readTree(response.body()).path("code").asText())
                .isEqualTo("INSUFFICIENT_BALANCE");
    }

    @Test
    void inactiveAccountIsRejectedBeforeTransferAcceptance() throws Exception {
        ACCOUNT_SERVER.enqueue(accountResponse(SOURCE_ID, "BRL", "500.00", true));
        ACCOUNT_SERVER.enqueue(accountResponse(DESTINATION_ID, "BRL", "500.00", false));

        HttpResponse<String> response = postTransfer("payment-2026-006", transferBody("125.50"));

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(objectMapper.readTree(response.body()).path("code").asText())
                .isEqualTo("INACTIVE_ACCOUNT");
    }

    @Test
    void incompatibleAccountCurrenciesAreRejectedBeforeTransferAcceptance() throws Exception {
        ACCOUNT_SERVER.enqueue(accountResponse(SOURCE_ID, "BRL", "500.00", true));
        ACCOUNT_SERVER.enqueue(accountResponse(DESTINATION_ID, "USD", "500.00", true));

        HttpResponse<String> response = postTransfer("payment-2026-007", transferBody("125.50"));

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(objectMapper.readTree(response.body()).path("code").asText())
                .isEqualTo("CURRENCY_MISMATCH");
    }

    @Test
    void firstNightTransferCannotExceedNightWindowLimit() throws Exception {
        clock.set(Instant.parse("2026-12-08T01:00:00Z"));
        ACCOUNT_SERVER.enqueue(accountResponse(SOURCE_ID, "BRL", "5000.00", true));
        ACCOUNT_SERVER.enqueue(accountResponse(DESTINATION_ID, "BRL", "5000.00", true));

        HttpResponse<String> response = postTransfer("payment-2026-008", transferBody("2000.01"));

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(objectMapper.readTree(response.body()).path("code").asText())
                .isEqualTo("NIGHT_LIMIT_EXCEEDED");
    }

    @Test
    void perTransferLimitAcceptsBoundaryAndRejectsAnAmountAboveIt() throws Exception {
        ACCOUNT_SERVER.enqueue(accountResponse(SOURCE_ID, "BRL", "20000.00", true));
        ACCOUNT_SERVER.enqueue(accountResponse(DESTINATION_ID, "BRL", "500.00", true));

        HttpResponse<String> atLimit = postTransfer("payment-2026-009", transferBody("5000.00"));
        HttpResponse<String> overLimit = postTransfer("payment-2026-010", transferBody("5000.01"));

        assertThat(atLimit.statusCode()).isEqualTo(201);
        assertThat(overLimit.statusCode()).isEqualTo(422);
        assertThat(objectMapper.readTree(overLimit.body()).path("code").asText())
                .isEqualTo("PER_TRANSFER_LIMIT_EXCEEDED");
    }

    @Test
    void dailyLimitIncludesPreviouslyAcceptedTransfers() throws Exception {
        for (int request = 0; request < 3; request++) {
            ACCOUNT_SERVER.enqueue(accountResponse(SOURCE_ID, "BRL", "20000.00", true));
            ACCOUNT_SERVER.enqueue(accountResponse(DESTINATION_ID, "BRL", "500.00", true));
        }

        assertThat(postTransfer("payment-2026-011", transferBody("5000.00")).statusCode())
                .isEqualTo(201);
        assertThat(postTransfer("payment-2026-012", transferBody("5000.00")).statusCode())
                .isEqualTo(201);
        HttpResponse<String> overLimit = postTransfer("payment-2026-013", transferBody("0.01"));

        assertThat(overLimit.statusCode()).isEqualTo(422);
        assertThat(objectMapper.readTree(overLimit.body()).path("code").asText())
                .isEqualTo("DAILY_LIMIT_EXCEEDED");
    }

    @Test
    void nightWindowLimitUsesConfiguredBusinessTimezoneAndAggregatesTransfers() throws Exception {
        clock.set(Instant.parse("2026-12-08T01:00:00Z"));
        for (int request = 0; request < 3; request++) {
            ACCOUNT_SERVER.enqueue(accountResponse(SOURCE_ID, "BRL", "20000.00", true));
            ACCOUNT_SERVER.enqueue(accountResponse(DESTINATION_ID, "BRL", "500.00", true));
        }

        assertThat(postTransfer("payment-2026-014", transferBody("1000.00")).statusCode())
                .isEqualTo(201);
        assertThat(postTransfer("payment-2026-015", transferBody("1000.00")).statusCode())
                .isEqualTo(201);
        HttpResponse<String> overLimit = postTransfer("payment-2026-016", transferBody("0.01"));

        assertThat(overLimit.statusCode()).isEqualTo(422);
        assertThat(objectMapper.readTree(overLimit.body()).path("code").asText())
                .isEqualTo("NIGHT_LIMIT_EXCEEDED");
    }

    private HttpResponse<String> postTransfer(String key, String body) throws Exception {
        return postTransfer(key, body, USER_ID);
    }

    private HttpResponse<String> postTransfer(String key, String body, UUID userId) throws Exception {
        String path = "http://localhost:" + port + "/fincore/api/v1/transfers";
        HttpRequest request = HttpRequest.newBuilder(URI.create(path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + userToken(userId))
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postTransferWithoutKey(String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(transferUri())
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + userToken(USER_ID))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postTransferWithoutAuthentication(String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(transferUri())
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "missing-auth")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI transferUri() {
        return URI.create("http://localhost:" + port + "/fincore/api/v1/transfers");
    }

    private HttpResponse<String> getTransfer(UUID transferId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/fincore/api/v1/transfers/" + transferId))
                .header("Authorization", "Bearer " + userToken(USER_ID))
                .GET()
                .build();
        return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String userToken(UUID userId) {
        return JWT.create()
                .withIssuer("api-fincore")
                .withAudience("fincore-api")
                .withSubject(userId.toString())
                .withExpiresAt(Date.from(Instant.now().plusSeconds(300)))
                .withClaim("role", "USER")
                .withClaim("customerId", CUSTOMER_ID.toString())
                .sign(Algorithm.HMAC256(JWT_SECRET));
    }

    private String transferBody(String amount) {
        return transferBody(SOURCE_ID, DESTINATION_ID, amount, "BRL");
    }

    private String transferBody(UUID sourceId, UUID destinationId, String amount, String currency) {
        return """
                {
                  "sourceAccountId": "%s",
                  "destinationAccountId": "%s",
                  "amount": %s,
                  "currency": "%s"
                }
                """.formatted(sourceId, destinationId, amount, currency);
    }

    private void enqueueValidAccounts() {
        ACCOUNT_SERVER.enqueue(accountResponse(SOURCE_ID));
        ACCOUNT_SERVER.enqueue(accountResponse(DESTINATION_ID));
    }

    private static MockResponse accountResponse(UUID accountId) {
        return accountResponse(accountId, "BRL", "500.00", true);
    }

    private static MockResponse accountResponse(UUID accountId, String currency,
                                                String balance, boolean eligible) {
        return new MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody("""
                        {
                          "id": "%s",
                          "currency": "%s",
                          "balance": %s,
                          "status": "%s",
                          "eligibleForFinancialOperations": %s
                        }
                        """.formatted(accountId, currency, balance,
                        eligible ? "ACTIVE" : "BLOCKED", eligible));
    }

    private static MockResponse movementResponse(UUID transferId, String operation, String balance) {
        UUID commandId = UUID.nameUUIDFromBytes(
                ("fincore-transfer:" + transferId + ":" + operation).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return new MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody("""
                        {
                          "commandId": "%s",
                          "status": "APPLIED",
                          "balance": %s,
                          "reason": null
                        }
                        """.formatted(commandId, balance));
    }

    @TestConfiguration
    static class TestClockConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-12-07T15:00:00Z"));
        }
    }

    private static MockWebServer startAccountServer() {
        MockWebServer server = new MockWebServer();
        try {
            server.start();
            return server;
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }
}
