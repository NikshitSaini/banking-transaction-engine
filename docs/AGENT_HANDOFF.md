# Agent Handbook: banking-transaction-engine

Read this file before every task. Update the **Status** section at the end of every task.
If this file and the code disagree, trust the code, then fix this file.

**If you are a new agent taking over:** first compare this file with the repo (class names, test names, simulator command, migration files). Fix anything wrong here, run the 5-times test loop in section 7, and only then start the first item under "Remaining". Data model: `customer`, `account`, `bank_transaction` (UNIQUE `transaction_id`), `transaction_audit`, `failed_transaction`. The `account.balance` column is the source of truth. This is not a double-entry ledger.

## 1. Goal

Build a reliable multi-threaded banking transaction engine (deposit, withdrawal, transfer) that stays correct under load and leaves a full audit trail.
The spec is in `docs/Assignment_Banking_Transaction_System.pdf` (source of truth) and `docs/Assignment_Banking_Transaction_System_Candidate_Briefing.pdf`.

Scoring weights: Java design 20%, concurrency 20%, SQL/DB design 20%, transactions and integrity 15%, logging and exceptions 10%, tests 10%, docs 5%.

## 2. Stack

Java 17, Spring Boot, Maven, PostgreSQL 17, Flyway, JdbcTemplate/JDBC, HikariCP, SLF4J + Logback, JUnit 5.
Docker Compose services: dev database and an isolated `postgres-test` database (host port 5433).
React and any AI features are optional and come last. They must never touch the money-moving path.

## 3. Non-negotiable rules

1. Money is `BigDecimal` in Java and `NUMERIC(19,2)` in SQL. Never `double`.
2. Every money operation runs inside one explicit DB transaction.
3. `SUCCESS` is returned and logged only AFTER the commit succeeds.
4. Pessimistic locking: `SELECT ... WHERE account_id IN (...) ORDER BY account_id FOR UPDATE`. Transfers lock in ascending account ID order.
5. Isolation level is `READ COMMITTED` (explicit). Do not change it without a test proving it is safe.
6. Idempotency: `UNIQUE(transaction_id)` in the DB plus an application check. The idempotency insert is `ON CONFLICT DO NOTHING` inside the main transaction. Never commit a `PROCESSING` row early.
7. A duplicate transaction ID returns the original stored outcome and changes no balance.
8. The recorder must NEVER overwrite a final status (`SUCCESS`, `REJECTED`, `FAILED`).
9. `CHECK (balance >= 0)` stays in the schema as a second safety net.
10. Never log credentials or full account data. Mask account IDs in logs.
11. Never weaken a test to make it pass. If a test is flaky, fix the service.

## 4. Outcomes

| Status | Meaning | Examples | HTTP |
|---|---|---|---|
| SUCCESS | Committed | deposit, withdrawal, transfer done | 200 |
| REJECTED | Business rule failed, no money moved | insufficient balance, inactive account, account not found, invalid amount, same source and destination | 400 |
| FAILED | System error, money changes rolled back | DB error, lock timeout, unexpected exception | 500 |

Every outcome gets a `bank_transaction` row, a `transaction_audit` row (timestamp, thread, duration), and, for REJECTED and FAILED, a `failed_transaction` row with an error category and reason.
A request with no usable transaction ID or type returns 400 and has no record.

## 5. Request flow

```
Controller
  -> TransactionService.process()        non-transactional orchestrator: starts timer, calls executor,
                                          catches system errors, logs, builds the response AFTER commit
       -> TransactionExecutor            TransactionTemplate, READ COMMITTED:
                                          idempotency insert, validate business rules, lock accounts (ordered),
                                          apply, update status (+ failed_transaction if REJECTED), commit
       -> TransactionOutcomeRecorder     REQUIRES_NEW, READ COMMITTED:
                                          writes transaction_audit post-commit for SUCCESS/REJECTED, and
                                          records FAILED + audit + failed_transaction after rollback (DO NOTHING on conflict)
```

Class names follow the design from the fix phase. Verify them in `src/main/java` and correct this section if they differ.

## 6. Status

### Done
- Maven project, Docker Compose (dev and isolated test DB), Flyway schema (V1), follow-up migration (V2), and reporting index migration (V3)
- `POST /api/v1/transactions` for deposit, withdrawal, transfer
- Row locking with ordered locks for transfers
- Idempotency (DB unique constraint plus application check), including concurrent duplicates
- Outcome mapping fixed: insufficient balance is REJECTED, system errors are FAILED
- Commit-before-success flow, FAILED recorder in a separate transaction
- Audit fields (real timestamp, full duration, thread name) and structured logging
- Custom exceptions
- Acceptance-gate tests: 7,000 / 5,000 withdrawal race (repeated), transfer deadlock test, duplicate test, rollback test, validation tests
- Seed data, workload generator, batch processor with worker count, reconciliation check

- SQL reports (5 required) in `sql/reports.sql`
- `EXPLAIN (ANALYZE, BUFFERS)` on 3 queries before and after indexes in `docs/query-plans.md`
- Performance runs with 1, 5, 10, 20 workers on the 50,000 workload (`scripts/run-perf.sh`, `docs/perf-results.csv`, `docs/performance-analysis.md`)
- Sample structured logs in `docs/sample-logs.txt`
- Clean build and verification: `mvn clean verify` passes against isolated `postgres-test`
- Documentation: `README.md`, `docs/design-note.md`, `docs/architecture.md`, `docs/er-diagram.md` (Mermaid)
- Fresh-clone README walkthrough verified end-to-end

### Remaining
1. Optional CI/Docker: GitHub Actions workflow, optional Dockerfile

### Optional (only after everything above)
- Account create and read endpoints, React client, OpenAPI, Micrometer metrics

## 7. Commands

```bash
docker compose up -d postgres-test      # isolated DB, tests truncate tables
mvn test                                # integration suite
for i in 1 2 3 4 5; do mvn -q test || break; done   # stability check, must pass 5 times in a row
```

Simulator command:
```bash
mvn spring-boot:run -Dspring-boot.run.profiles=simulator -Dspring-boot.run.arguments="--workers=10 --count=50000"
```
(`SimulatorRunner` accepts `--workers N` / `--workers=N` and `--count N` / `--count=N`; `seed` profile runs `DataSeeder` alone.)

Health checks in SQL after any heavy run:

```sql
SELECT count(*) FROM account WHERE balance < 0;                    -- must be 0
SELECT count(*) FROM bank_transaction WHERE status = 'PROCESSING'; -- must be 0 when idle
SELECT status, count(*) FROM bank_transaction GROUP BY status;
```

## 8. Gotchas

- Spring `@Transactional` does not apply on self-calls. Keep transactional work in a separate bean or use `TransactionTemplate`.
- A rollback removes rows written in the same transaction. Failure records must be written in a separate transaction.
- Set the HikariCP pool size to at least the worker count in performance runs, and write down the value used. Otherwise you measure the pool, not the database.
- Use the same random seed and the same starting DB state for every performance run.
- Tests truncate tables. Never point them at the dev database.

## 9. How to work

1. Plan first. Show the plan before changing files.
2. One task per session. Keep changes small.
3. Run `mvn test` before saying a task is done.
4. Commit after each finished task with a clear message.
5. Update the Status section of this file at the end of the task.
6. Do not add features outside the spec without asking.