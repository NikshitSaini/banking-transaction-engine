# Performance Analysis

All runs executed on the same deterministic `50,000`-transaction workload (`WorkloadGenerator`, `DEFAULT_SEED = 42L`) after resetting the database with `DataSeeder` (`1,000` customers, `2,000` `ACTIVE` + `5` `INACTIVE` accounts, opening balance `10,939,000.00`). HikariCP `maximum-pool-size` was set to `32` for every run (`>= 20` max workers) so connection pool limits did not throttle worker threads.

Raw data: [`docs/perf-results.csv`](perf-results.csv), runner: [`scripts/run-perf.sh`](../scripts/run-perf.sh).

## Measured Throughput & Scaling

| Workers | Hikari Pool | Total | SUCCESS | REJECTED | FAILED | Errors | Time (ms) | TPS | Speedup vs 1w | Scaling Efficiency | Reconciliation |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1 | 32 | 50,000 | 48,189 | 1,811 | 0 | 0 | 212,825 | 234.93 | 1.00x | 100.0% | PASS |
| 5 | 32 | 50,000 | 48,189 | 1,811 | 0 | 0 | 67,461 | 741.17 | 3.15x | 63.1% | PASS |
| 10 | 32 | 50,000 | 48,189 | 1,811 | 0 | 0 | 34,427 | 1,452.35 | 6.18x | 61.8% | PASS |
| 20 | 32 | 50,000 | 48,188 | 1,812 | 0 | 0 | 22,737 | 2,199.06 | 9.36x | 46.8% | PASS |

- Every run finished with `FAILED=0`, `errors=0`, and `reconciliation=PASS`.
- Scaling efficiency drops from `63.1%` (5 workers) and `61.8%` (10 workers) down to `46.8%` (20 workers): doubling workers from `10` to `20` yields only a `1.51x` TPS gain (`1,452.35` -> `2,199.06` TPS).

## Bottleneck Evidence (`pg_stat_activity` & `pg_locks` Samples)

Sampled every 2 seconds during each run against PostgreSQL (`banking` database):

| Workers | `IO/WalSync` (active) | `LWLock/WALWrite` (active) | `Lock/transactionid` (active) | `Lock/tuple` (active) | Max Ungranted `pg_locks` |
|---:|---:|---:|---:|---:|---:|
| 1 | 67 | 0 | 0 | 0 | 0 |
| 5 | 29 | 85 | 0 | 0 | 0 |
| 10 | 15 | 95 | 4 | 1 | 1 |
| 20 | 9 | 96 | 9 | 3 | 3 |

## Why Throughput Stops Scaling Linearly

1. **Commit `fsync` & WAL Write Serialization (`IO/WalSync`, `LWLock/WALWrite`):**
   - At `1` worker (`234.93 TPS`, `~4.26 ms` average per request), `IO/WalSync` (`67` active samples) is the primary bottleneck because each non-duplicate request commits twice (`TransactionExecutor` + `TransactionOutcomeRecorder.recordAudit` in `REQUIRES_NEW`).
   - As concurrency rises to `5`, `10`, and `20` workers, PostgreSQL amortizes `IO/WalSync` across concurrent commits (active `IO/WalSync` samples drop `67 -> 29 -> 15 -> 9`), but backends increasingly serialize on `LWLock/WALWrite` (`85 -> 95 -> 96` active samples) to flush WAL buffers.

2. **Hot-Row Lock Contention (`Lock/transactionid`, `Lock/tuple`):**
   - `WorkloadGenerator` concentrates a significant share of operations on 5 hot accounts (`ACC-0001` through `ACC-0005`), and `TransactionExecutor` acquires `SELECT ... FOR UPDATE` row locks in ascending `account_id` order.
   - At `1` and `5` workers, no ungranted locks were observed (`max_ungranted_locks=0`). At `10` workers, lock waits appear (`max_ungranted_locks=1`, `4` `Lock/transactionid` + `1` `Lock/tuple` samples), and at `20` workers they triple (`max_ungranted_locks=3`, `9` `Lock/transactionid` + `3` `Lock/tuple` samples). Concurrent workers targeting the same hot account must wait for the holder's transaction to commit.

3. **HikariCP Pool Limits (Eliminated by Configuration):**
   - Setting `spring.datasource.hikari.maximum-pool-size=32` (`>= 20` workers) prevented HikariCP connection starvation; idle backend connections were present in every run (`Client/ClientRead (idle)` samples: `2,992` at 1w, `816` at 5w, `335` at 10w, `142` at 20w). Had the pool remained at Hikari's default of `10`, the 20-worker run would have queued 10 threads waiting on the pool rather than exercising PostgreSQL concurrency.

4. **Coordination & Two-Transaction Overhead:**
   - Each request opens and commits two separate `READ COMMITTED` transactions (`TransactionExecutor` for the money operation and `TransactionOutcomeRecorder` `REQUIRES_NEW` for the post-commit `transaction_audit` row), doubling connection checkout/commit coordination per request. At `20` workers, `LWLock/LockManager` (`1` active sample) and thread-pool scheduling/future collection in `BatchProcessor` further limit marginal gains.
