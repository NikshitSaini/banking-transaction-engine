# Banking Transaction Engine

A Java 17+ backend for concurrent banking operations, designed around transactional
consistency, idempotency, and an auditable outcome for every accepted request.

## Architecture

```text
REST clients (future React UI, simulators, other channels)
                  |
             Spring Boot API
                  |
       Transaction application service
                  |
     JDBC + PostgreSQL row-level locks
                  |
 Customer / Account / Transaction / Audit / Failure records
```

The backend is the source of truth. Monetary operations are processed in one
database transaction, accounts are locked in ascending account-ID order, and a
unique transaction ID prevents repeated requests from applying twice. A future
frontend or AI feature must use the API and must not bypass transaction rules;
AI can assist with read-only explanations or operational insights, never make
the authoritative decision to move money.

Transaction records retain the submitted account identifiers, including
nonexistent IDs, so rejected attempts can be audited. Reusing an idempotency
key with a different payload is rejected instead of returning an unrelated
prior result.

## Implementation plan

| Phase | Focus | Outcome |
| --- | --- | --- |
| 1 | Requirements, architecture, project setup | Java/Spring Boot/PostgreSQL foundation and schema |
| 2 | Core domain and database operations | Customer/account management and deposit, withdrawal, transfer |
| 3 | Concurrency and integrity | Idempotency, deterministic row locking, rollback and concurrency tests |
| 4 | REST, errors, and observability | Stable API contracts, structured logs, audit/failure outcomes |
| 5 | SQL evidence and performance | Reporting queries, query plans, 50k workload at 1/5/10/20 workers |
| 6 | Delivery and extension points | Setup guide, diagrams/design note; future React client and isolated AI integrations |

**Started:** Phase 1 and the first transaction-processing vertical slice
(REST request, idempotency, row locking, balance update, and persistent outcome).
The first PostgreSQL integration tests now cover idempotent transfers, rejected
accounts, and simultaneous withdrawals.
**Next:** add customer/account creation and retrieval, then reporting queries
and the larger performance workload.

## Run locally

Requirements: Java 17+, Maven 3.9+, and Docker Compose.

1. Start PostgreSQL: `docker compose up -d postgres`
2. Run the service: `mvn spring-boot:run`
3. The API listens on `http://localhost:8080`; health check:
   `GET http://localhost:8080/actuator/health`

The application uses Flyway to create the schema. Configure another database
with `DB_URL`, `DB_USERNAME`, and `DB_PASSWORD`; local defaults are for the
included development-only PostgreSQL container.

Run the PostgreSQL-backed integration suite against its isolated test database:
`docker compose up -d postgres-test`, then `mvn test`.

## Submit a transaction

`POST /api/v1/transactions`:

```json
{
  "transactionId": "TXN100234",
  "type": "TRANSFER",
  "sourceAccountId": "ACC1001",
  "destinationAccountId": "ACC2004",
  "amount": 12500.00
}
```

For a deposit, set `destinationAccountId`; for a withdrawal, set
`sourceAccountId`. A repeated transaction ID with the same request returns its
recorded outcome without applying the monetary operation again. Outcomes are `SUCCESS`,
`FAILED`, or `REJECTED`, with a reason when the operation does not succeed.

## Future extension boundaries

- A React UI can be added as an independent API client; no UI framework is
  included in the initial backend.
- Keep any generative/agentic AI integration in a separate application/service
  layer with explicit authorization and human oversight. It must not be in the
  balance-update path or receive secrets/sensitive account data unnecessarily.
- Performance results and query-plan observations will be recorded only after
  repeatable runs against a configured database; no measurements are claimed yet.
