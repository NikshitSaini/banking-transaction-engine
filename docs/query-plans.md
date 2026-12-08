# Query Plans (`EXPLAIN (ANALYZE, BUFFERS)`)

Benchmarked against PostgreSQL 17.12 (`banking` database) after loading the 50,000-transaction simulator workload (`1,000` customers, `2,005` accounts, `48,952` unique `bank_transaction` rows, `1,776` `failed_transaction` rows) and running `VACUUM ANALYZE`.

> Note: `V1__create_banking_schema.sql` already includes `idx_account_customer_id`, `idx_transaction_source_created`, `idx_transaction_destination_created`, `idx_transaction_status_created`, and `idx_transaction_audit_transaction`. Report 5 (customer full history) already uses `BitmapOr` over `idx_transaction_source_created` and `idx_transaction_destination_created` (`0.650 ms` execution time).

---

## Summary of Index Decisions

| Index | Status | One-line Reason |
|---|---|---|
| `idx_tx_success_source_amount` | **KEPT** (`V3`) | Converts full `Seq Scan` to `Index Only Scan` (`Heap Fetches: 0`), cutting source-side buffer reads from 666 to 110 pages. |
| `idx_tx_success_dest_amount` | **KEPT** (`V3`) | Converts full `Seq Scan` to `Index Only Scan` (`Heap Fetches: 0`), cutting destination-side buffer reads from 666 to 131 pages. |
| `idx_failed_transaction_category_reason` | **DROPPED** | Unused by planner; `failed_transaction` is only 26 pages and full-table aggregation prefers `Seq Scan` + `Hash Join`. |
| `idx_tx_daily_type_amount` | **DROPPED** | Unused by planner; full-table daily aggregation across 48,952 rows prefers `Seq Scan` + `HashAggregate`. |

---

## Query 1: Top 10 Accounts by Volume (Report 1)

```sql
WITH account_activity AS (
    SELECT source_account_id AS account_id, amount
    FROM bank_transaction
    WHERE status = 'SUCCESS' AND source_account_id IS NOT NULL
    UNION ALL
    SELECT destination_account_id AS account_id, amount
    FROM bank_transaction
    WHERE status = 'SUCCESS' AND destination_account_id IS NOT NULL
)
SELECT
    a.account_id,
    c.customer_id,
    c.full_name,
    COUNT(*) AS transaction_count,
    SUM(aa.amount) AS total_volume
FROM account_activity aa
JOIN account a ON a.account_id = aa.account_id
JOIN customer c ON c.customer_id = a.customer_id
GROUP BY a.account_id, c.customer_id, c.full_name
ORDER BY total_volume DESC, transaction_count DESC, a.account_id
LIMIT 10;
```

### Before Indexes
```text
 Limit  (cost=11656.27..11656.30 rows=10 width=71) (actual time=75.987..75.992 rows=10 loops=1)
   Buffers: shared hit=1379, temp read=365 written=366
   ->  Sort  (cost=11656.27..11809.86 rows=61436 width=71) (actual time=75.986..75.990 rows=10 loops=1)
         Sort Key: (sum("*SELECT* 1".amount)) DESC, (count(*)) DESC, a.account_id
         Sort Method: top-N heapsort  Memory: 26kB
         Buffers: shared hit=1379, temp read=365 written=366
         ->  GroupAggregate  (cost=8792.76..10328.66 rows=61436 width=71) (actual time=63.755..75.570 rows=2000 loops=1)
               Group Key: a.account_id, c.customer_id
               Buffers: shared hit=1370, temp read=365 written=366
               ->  Sort  (cost=8792.76..8946.35 rows=61436 width=38) (actual time=63.166..68.801 rows=61542 loops=1)
                     Sort Key: a.account_id, c.customer_id
                     Sort Method: external merge  Disk: 2920kB
                     Buffers: shared hit=1370, temp read=365 written=366
                     ->  Hash Join  (cost=105.61..3906.52 rows=61436 width=38) (actual time=0.811..27.989 rows=61542 loops=1)
                           ->  Append  (cost=0.00..3477.34 rows=61436 width=16) (actual time=0.006..13.160 rows=61542 loops=1)
                                 ->  Seq Scan on bank_transaction  (cost=0.00..1277.90 rows=28466 width=16) (actual time=0.005..4.237 rows=28098 loops=1)
                                       Filter: ((source_account_id IS NOT NULL) AND ((status)::text = 'SUCCESS'::text))
                                       Rows Removed by Filter: 20854
                                       Buffers: shared hit=666
                                 ->  Seq Scan on bank_transaction bank_transaction_1  (cost=0.00..1277.90 rows=32970 width=16) (actual time=0.006..4.029 rows=33444 loops=1)
                                       Filter: ((destination_account_id IS NOT NULL) AND ((status)::text = 'SUCCESS'::text))
                                       Rows Removed by Filter: 15508
                                       Buffers: shared hit=666
 Execution Time: 76.348 ms
```

### After Indexes (`idx_tx_success_source_amount`, `idx_tx_success_dest_amount`)
```text
 Limit  (cost=10967.00..10967.02 rows=10 width=71) (actual time=65.666..65.672 rows=10 loops=1)
   Buffers: shared hit=288, temp read=365 written=366
   ->  Sort  (cost=10967.00..11120.38 rows=61353 width=71) (actual time=65.665..65.670 rows=10 loops=1)
         Sort Key: (sum("*SELECT* 1".amount)) DESC, (count(*)) DESC, a.account_id
         Sort Method: top-N heapsort  Memory: 26kB
         Buffers: shared hit=288, temp read=365 written=366
         ->  GroupAggregate  (cost=8107.36..9641.18 rows=61353 width=71) (actual time=53.555..65.193 rows=2000 loops=1)
               Group Key: a.account_id, c.customer_id
               Buffers: shared hit=279, temp read=365 written=366
               ->  Sort  (cost=8107.36..8260.74 rows=61353 width=38) (actual time=52.981..58.274 rows=61542 loops=1)
                     Sort Key: a.account_id, c.customer_id
                     Sort Method: external merge  Disk: 2920kB
                     Buffers: shared hit=279, temp read=365 written=366
                     ->  Hash Join  (cost=105.90..3228.31 rows=61353 width=38) (actual time=0.584..22.928 rows=61542 loops=1)
                           ->  Append  (cost=0.29..2799.57 rows=61353 width=16) (actual time=0.023..8.640 rows=61542 loops=1)
                                 ->  Index Only Scan using idx_tx_success_source_amount on bank_transaction  (cost=0.29..866.10 rows=28494 width=16) (actual time=0.023..1.690 rows=28098 loops=1)
                                       Heap Fetches: 0
                                       Buffers: shared hit=110
                                 ->  Index Only Scan using idx_tx_success_dest_amount on bank_transaction bank_transaction_1  (cost=0.29..1013.18 rows=32859 width=16) (actual time=0.015..1.922 rows=33444 loops=1)
                                       Heap Fetches: 0
                                       Buffers: shared hit=131
 Execution Time: 65.983 ms
```

- **Observations:**
  - **Scan type:** Switched from two full `Seq Scan` passes on `bank_transaction` to two `Index Only Scan` passes with `Heap Fetches: 0`.
  - **Row estimates:** Planner estimates (`28,494` / `32,859` vs actual `28,098` / `33,444`) are within 2% of actual rows.
  - **Timing & Buffers:** Total shared buffer hits dropped from `1,379` to `288` (~79% reduction), and execution time improved from `76.348 ms` to `65.983 ms` (most remaining time is the 61,542-row external merge sort). **Both indexes kept in `V3`.**

---

## Query 2: Failed Transactions by Category and Reason (Report 2)

```sql
SELECT
    bt.status,
    ft.error_category,
    ft.reason,
    COUNT(*) AS occurrence_count
FROM failed_transaction ft
JOIN bank_transaction bt ON bt.transaction_id = ft.transaction_id
GROUP BY bt.status, ft.error_category, ft.reason
ORDER BY occurrence_count DESC, bt.status, ft.error_category;
```

### Before Index
```text
 Sort  (cost=1368.31..1368.35 rows=18 width=63) (actual time=9.194..9.196 rows=3 loops=1)
   Buffers: shared hit=695
   ->  HashAggregate  (cost=1367.75..1367.93 rows=18 width=63) (actual time=9.155..9.158 rows=3 loops=1)
         Group Key: bt.status, ft.error_category, ft.reason
         ->  Hash Join  (cost=65.96..1349.99 rows=1776 width=55) (actual time=0.623..8.644 rows=1776 loops=1)
               Hash Cond: ((bt.transaction_id)::text = (ft.transaction_id)::text)
               ->  Seq Scan on bank_transaction bt  (cost=0.00..1155.52 rows=48952 width=17) (actual time=0.006..3.432 rows=48952 loops=1)
                     Buffers: shared hit=666
               ->  Hash  (cost=43.76..43.76 rows=1776 width=56) (actual time=0.588..0.589 rows=1776 loops=1)
                     ->  Seq Scan on failed_transaction ft  (cost=0.00..43.76 rows=1776 width=56) (actual time=0.004..0.229 rows=1776 loops=1)
                           Buffers: shared hit=26
 Execution Time: 9.287 ms
```

### After Candidate Index (`idx_failed_transaction_category_reason` on `(error_category, reason)`)
```text
 Sort  (cost=1368.31..1368.35 rows=18 width=63) (actual time=5.662..5.664 rows=3 loops=1)
   Buffers: shared hit=692
   ->  HashAggregate  (cost=1367.75..1367.93 rows=18 width=63) (actual time=5.651..5.653 rows=3 loops=1)
         ->  Hash Join  (cost=65.96..1349.99 rows=1776 width=55) (actual time=0.440..5.315 rows=1776 loops=1)
               ->  Seq Scan on bank_transaction bt  (cost=0.00..1155.52 rows=48952 width=17) (actual time=0.006..1.709 rows=48952 loops=1)
                     Buffers: shared hit=666
               ->  Hash  (cost=43.76..43.76 rows=1776 width=56) (actual time=0.423..0.424 rows=1776 loops=1)
                     ->  Seq Scan on failed_transaction ft  (cost=0.00..43.76 rows=1776 width=56) (actual time=0.003..0.103 rows=1776 loops=1)
                           Buffers: shared hit=26
 Execution Time: 5.759 ms
```

- **Observations:**
  - **Scan type:** Identical plan (`Seq Scan` + `Hash Join` + `HashAggregate`); the candidate index was completely ignored.
  - **Row estimates:** Exact match on join rows (`1,776` estimated vs `1,776` actual); group estimate `18` vs `3` actual.
  - **Timing & Buffers:** Buffer reads were unchanged (`692` vs `695`); the slight timing difference (`9.287 ms` vs `5.759 ms`) is run-to-run variance, not the index. **Index dropped.**

---

## Query 3: Daily Transaction Amount by Type (Report 3)

```sql
SELECT
    (created_at AT TIME ZONE 'UTC')::date AS tx_date,
    type,
    COUNT(*) AS total_attempts,
    COUNT(*) FILTER (WHERE status = 'SUCCESS') AS successful_count,
    COALESCE(SUM(amount) FILTER (WHERE status = 'SUCCESS'), 0) AS successful_amount
FROM bank_transaction
GROUP BY (created_at AT TIME ZONE 'UTC')::date, type
ORDER BY tx_date DESC, type;
```

### Before Index
```text
 GroupAggregate  (cost=5091.04..6790.41 rows=48022 width=61) (actual time=19.098..23.755 rows=3 loops=1)
   Group Key: (date(created_at)), type
   Buffers: shared hit=669
   ->  Sort  (cost=5091.04..5213.42 rows=48952 width=28) (actual time=15.710..17.025 rows=48952 loops=1)
         Sort Key: (date(created_at)) DESC, type
         Sort Method: quicksort  Memory: 3664kB
         ->  Seq Scan on bank_transaction  (cost=0.00..1277.90 rows=48952 width=28) (actual time=0.009..5.734 rows=48952 loops=1)
               Buffers: shared hit=666
 Execution Time: 23.950 ms
```

### After Candidate Index (`idx_tx_daily_type_amount` on `(((created_at AT TIME ZONE 'UTC')::date) DESC, type) INCLUDE (status, amount)`)
```text
 Sort  (cost=2257.02..2257.02 rows=3 width=61) (actual time=16.882..16.883 rows=3 loops=1)
   Sort Key: (((created_at AT TIME ZONE 'UTC'::text))::date) DESC, type
   Sort Method: quicksort  Memory: 25kB
   Buffers: shared hit=666
   ->  HashAggregate  (cost=2256.94..2256.99 rows=3 width=61) (actual time=16.866..16.868 rows=3 loops=1)
         Group Key: ((created_at AT TIME ZONE 'UTC'::text))::date, type
         Batches: 1  Memory Usage: 24kB
         Buffers: shared hit=666
         ->  Seq Scan on bank_transaction  (cost=0.00..1400.28 rows=48952 width=28) (actual time=0.011..7.513 rows=48952 loops=1)
               Buffers: shared hit=666
 Execution Time: 16.939 ms
```

- **Observations:**
  - **Scan type:** `Seq Scan` in both runs; the planner did not use the expression index because aggregating all 48,952 rows via `Seq Scan` + `HashAggregate` (`666` pages) is cheaper than an `Index Only Scan`.
  - **Row estimates:** Without expression statistics, the planner initially overestimated `48,022` groups (forcing a 3.6 MB `Sort` + `GroupAggregate`); expression stats from `ANALYZE` corrected the group estimate to `3` (switching to `HashAggregate` in 24 KB).
  - **Timing & Buffers:** `666` heap buffers read in both; execution time dropped from `23.950 ms` to `16.939 ms` due to `HashAggregate` replacing the 48,952-row sort, not index usage. **Index dropped.**
