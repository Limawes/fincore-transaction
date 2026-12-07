package br.com.fincore.transaction.security;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

@Service
public class JwtService {

    private final Algorithm algorithm;
    private final String issuer;
    private final String audience;

    public JwtService(@Value("${jwt.secret.key}") String secret,
                      @Value("${jwt.issuer}") String issuer,
                      @Value("${jwt.audience}") String audience) {
        this.algorithm = Algorithm.HMAC256(secret);
        this.issuer = issuer;
        this.audience = audience;
    }

    public AuthenticatedUser authenticate(String token) {
        try {
            var jwt = JWT.require(algorithm)
                    .withIssuer(issuer)
                    .withAudience(audience)
                    .build()
                    .verify(token);
            if (!"USER".equals(jwt.getClaim("role").asString())
                    || jwt.getSubject() == null
                    || jwt.getExpiresAt() == null
                    || !jwt.getExpiresAt().toInstant().isAfter(Instant.now())) {
                return null;
            }
            UUID userId = UUID.fromString(jwt.getSubject());
            UUID customerId = UUID.fromString(jwt.getClaim("customerId").asString());
            return new AuthenticatedUser(userId, customerId);
        } catch (JWTVerificationException | IllegalArgumentException exception) {
            return null;
        }
    }
}
