# FinCore Transaction

Transaction owns transfer acceptance, idempotency, and transfer-limit enforcement.
It is a standalone Spring Boot service backed by PostgreSQL.

## Run and test

Requires Java 21, Maven, and Docker (for PostgreSQL Testcontainers).

```bash
mvn test
```

Configure the service with `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `JWT_SECRET`,
and `ACCOUNT_BASE_URL`. `JWT_ISSUER` defaults to `api-fincore` and
`JWT_AUDIENCE` defaults to `fincore-api`; they and the signing secret must match
the Auth and Account services.

Transfer limits are global and accumulated per currency because the service
does not convert currencies:

| Environment variable | Default | Meaning |
| --- | ---: | --- |
| `TRANSFER_MAX_PER_TRANSFER` | `5000` | Maximum amount in one transfer |
| `TRANSFER_DAILY_LIMIT` | `10000` | Maximum accepted amount per business day |
| `TRANSFER_NIGHT_LIMIT` | `2000` | Maximum accepted amount per 22:00–06:00 window |
| `TRANSFER_BUSINESS_TIMEZONE` | `America/Sao_Paulo` | Timezone used for daily and night-window boundaries |

## Transfer API

Submit an authenticated transfer with `POST /fincore/api/v1/transfers`.
Requests require an `Idempotency-Key` header and a signed Bearer JWT with a
`USER` role, user ID subject, and `customerId` claim.

```json
{
  "sourceAccountId": "12bc48e4-8e10-42f3-88d0-744d48b71428",
  "destinationAccountId": "adc76865-cdb1-4f9a-a139-9323bb43ca5e",
  "amount": 125.50,
  "currency": "BRL"
}
```

Accepted requests return HTTP 201 with a persisted Transfer ID and initial
`CREATED` state. The same authenticated user, key, and payload replay that
response for seven days; reusing the key with a different payload returns 409.
Account ownership, eligibility, currency compatibility, and source balance are
checked through the Account API before accepting the transfer. Acceptance
does not debit or credit balances; execution is handled by the subsequent
transfer-processing slice.
