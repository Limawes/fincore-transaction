package br.com.fincore.transaction.security;

import java.util.UUID;

public record AuthenticatedUser(UUID userId, UUID customerId) {
}
