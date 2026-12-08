# Design Note: Concurrency, Integrity, and Performance

## 1. Transaction Boundaries

Money movement is separated into three components with explicit transaction boundaries:

1. **`TransactionService.process()` (non-transactional orchestrator):**
   - Validates the request envelope (`transactionId` non-blank and `<= 100` chars, non-null `type`, account IDs `<= 64` chars).
   - Starts a monotonic timer (`System.nanoTime()`), delegates to `TransactionExecutor.execute()`, catches `DataAccessException` (`DATABASE_ERROR`) and `RuntimeException` (`SYSTEM_ERROR`), emits structured logs with masked account IDs (`***` + last 4 characters), and returns `TransactionResponse` **only after commit**.
2. **`TransactionExecutor.execute()` (`TransactionTemplate`, `ISOLATION_READ_COMMITTED`):**
   - Owns the single atomic database transaction for idempotency registration, business validation, row locking, balance updates, `bank_transaction` status update, and `failed_transaction` insertion (for `REJECTED`).
   - Keeping `TransactionTemplate` in a separate Spring bean avoids Spring `@Transactional` self-invocation bypasses and ensures the HTTP layer never observes uncommitted state.
3. **`TransactionOutcomeRecorder` (`@Transactional(propagation = REQUIRES_NEW, isolation = READ_COMMITTED)`):**
   - `recordAudit(...)` persists `transaction_audit` rows *after* `TransactionExecutor` commits so `duration_ms` and `occurred_at` reflect full transaction commit latency.
   - `recordFailure(...)` runs in an independent transaction *after* a system-error rollback so the `FAILED` status, `transaction_audit`, and `failed_transaction` rows survive the main transaction's rollback.

## 2. Why Pessimistic Locking Prevents Lost Updates

Under `READ COMMITTED`, a naive read-then-write (`SELECT balance`, compute `newBalance` in Java, `UPDATE account SET balance = ...`) causes lost updates when two threads read the same initial balance concurrently and overwrite each other's writes.

`TransactionExecutor.apply()` prevents this by acquiring PostgreSQL row-level exclusive locks before reading balances:

```sql
SELECT account_id, balance, status
FROM account
WHERE account_id IN (...)
ORDER BY account_id
FOR UPDATE
```

The second concurrent transaction blocks on `FOR UPDATE` until the first commits, and under `READ COMMITTED` PostgreSQL re-fetches the latest committed row version once the lock is released.

## 3. Dirty Outcomes, Commit-Before-Success, and Negative-Balance Guards

- **No premature `SUCCESS`:** `TransactionService` returns `SUCCESS` and writes the `INFO` log only after `TransactionExecutor.execute()` returns (i.e., after commit succeeds). If commit fails, `TransactionService` catches the exception and delegates to `TransactionOutcomeRecorder.recordFailure()`.
- **No dirty `PROCESSING` exposure:** `bank_transaction` is inserted with `status = 'PROCESSING'` inside the main transaction and updated to `SUCCESS` or `REJECTED` before commit. Uncommitted `PROCESSING` rows are invisible to other committed reads; if a concurrent duplicate arrives mid-flight and sees `PROCESSING` after a previous state or anomaly, `TransactionExecutor.existingOutcome()` throws `TransactionConflictException` (HTTP `409`).
- **Database safety net:** `account.balance` enforces `NUMERIC(19, 2)` and `CHECK (balance >= 0)` in [`V1__create_banking_schema.sql`](../src/main/resources/db/migration/V1__create_banking_schema.sql), preventing negative balances even if application validation were ever bypassed. All money math uses `BigDecimal`, never `double`.

## 4. Ordered Locks for Deadlock Prevention

When concurrent transfers run in opposite directions (`ACC-A -> ACC-B` and `ACC-B -> ACC-A`), locking source-then-destination creates a classic AB-BA deadlock cycle.

`TransactionExecutor.apply()` collects all non-null account IDs (`sourceAccountId`, `destinationAccountId`), sorts them lexicographically (`accountIds.sort(String::compareTo)`), and locks them in one `SELECT ... WHERE account_id IN (...) ORDER BY account_id FOR UPDATE` statement. Every transaction acquires locks in the same global total order, eliminating circular waits (`TransferDeadlockTest` verifies 200 concurrent opposite-direction rounds with zero deadlocks).

## 5. Idempotency in Application and Database

Idempotency is enforced across both layers:

1. **Database constraint:** `bank_transaction.transaction_id` is `PRIMARY KEY`. `TransactionExecutor.execute()` inserts `'PROCESSING'` with `ON CONFLICT (transaction_id) DO NOTHING` at the start of the transaction.
2. **Concurrent duplicate serialization:** If two threads submit the same `transactionId` concurrently, the second thread's `INSERT ... ON CONFLICT DO NOTHING` blocks on the first transaction's row lock until the first commits or rolls back. Under explicit `READ COMMITTED`, once unblocked, the second thread reads the committed row in `existingOutcome()`.
3. **Payload verification & non-overwrite guarantee:** `existingOutcome()` compares `type`, `amount`, `sourceAccountId`, and `destinationAccountId` against the stored row. Matching payloads return the stored `TransactionResponse` with `duplicate = true` and move zero money; mismatched payloads throw `InvalidTransactionException` (HTTP `400`). In `TransactionOutcomeRecorder.recordFailure()`, `INSERT ... ON CONFLICT (transaction_id) DO NOTHING` guarantees a failure handler never overwrites an existing `SUCCESS`, `REJECTED`, or `FAILED` outcome.

## 6. `REJECTED` vs `FAILED` Outcomes

| Outcome | HTTP | Meaning | Transaction Action | Recorded Tables |
|---|---|---|---|---|
| `SUCCESS` | `200` | Request validated and applied | Main TX commits balance changes | `bank_transaction`, `transaction_audit` |
| `REJECTED` | `400` | Business rule failure (`INVALID_AMOUNT`, `INVALID_ACCOUNTS`, `ACCOUNT_NOT_FOUND`, `ACCOUNT_INACTIVE`, `INSUFFICIENT_BALANCE`) | Main TX commits `REJECTED` status without changing `account.balance` | `bank_transaction`, `transaction_audit`, `failed_transaction` |
| `FAILED` | `500` | Infrastructure/system error (`DATABASE_ERROR`, `SYSTEM_ERROR`) | Main TX rolls back; `REQUIRES_NEW` transaction records failure | `bank_transaction`, `transaction_audit`, `failed_transaction` |

Invalid request envelopes (missing/oversized `transactionId`, missing `type`, oversized account IDs, or reused `transactionId` with a different payload) fail before persistence with HTTP `400` (`InvalidTransactionException`).

## 7. Index Choices (`V1` and `V3`)

- **Core operational & join indexes (`V1`):**
  - `idx_account_customer_id` on `account(customer_id)`
  - `idx_transaction_source_created` on `bank_transaction(source_account_id, created_at DESC)`
  - `idx_transaction_destination_created` on `bank_transaction(destination_account_id, created_at DESC)`
  - `idx_transaction_status_created` on `bank_transaction(status, created_at DESC)`
  - `idx_transaction_audit_transaction` on `transaction_audit(transaction_id, occurred_at)`
- **Kept reporting indexes (`V3`):**
  - `idx_tx_success_source_amount` and `idx_tx_success_dest_amount` are partial covering indexes (`INCLUDE (amount) WHERE status = 'SUCCESS' AND ... IS NOT NULL`). Verified with `EXPLAIN (ANALYZE, BUFFERS)` on the 50,000-row dataset, they convert Report 1's two full `Seq Scan` passes (`1,379` shared buffer hits) into `Index Only Scan` passes with `Heap Fetches: 0` (`288` shared buffer hits).
- **Rejected candidate indexes:** Candidate indexes on `failed_transaction(error_category, reason)` and daily `(created_at AT TIME ZONE 'UTC')::date, type` were tested and dropped because PostgreSQL chose `Seq Scan` + `Hash Join` / `HashAggregate` anyway for full-table aggregations (details in [`docs/query-plans.md`](query-plans.md)).
