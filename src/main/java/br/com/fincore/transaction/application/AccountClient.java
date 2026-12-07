package br.com.fincore.transaction.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.util.UUID;

@Component
public class AccountClient {

    private final RestClient restClient;

    public AccountClient(@Value("${account.base-url}") String baseUrl) {
        this.restClient = RestClient.builder().baseUrl(baseUrl).build();
    }

    public AccountDetails findAccount(UUID accountId, String authorization) {
        try {
            AccountDetails account = restClient.get()
                    .uri("/api/v1/accounts/{accountId}", accountId)
                    .header("Authorization", authorization)
                    .retrieve()
                    .onStatus(status -> status.value() == 404, (request, response) -> {
                        throw new TransferRejectedException("ACCOUNT_NOT_FOUND",
                                "Both accounts must be owned by the authenticated Customer.");
                    })
                    .onStatus(HttpStatusCode::isError, (request, response) -> {
                        throw new AccountServiceUnavailableException(
                                "Account service rejected the account lookup.", null);
                    })
                    .body(AccountDetails.class);
            if (account == null || !account.id().equals(accountId)) {
                throw new AccountServiceUnavailableException(
                        "Account service returned an invalid account response.", null);
            }
            return account;
        } catch (TransferRejectedException | AccountServiceUnavailableException exception) {
            throw exception;
        } catch (RestClientException exception) {
            throw new AccountServiceUnavailableException("Could not verify the transfer accounts.", exception);
        }
    }

    public record AccountDetails(UUID id, String currency, BigDecimal balance, String status,
                                 boolean eligibleForFinancialOperations) {
    }
}
