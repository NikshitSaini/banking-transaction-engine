-- Banking Transaction Engine: Required SQL Reports
-- Run against the database populated by the simulator or application:
--   psql -h localhost -p 5432 -U banking -d banking -f sql/reports.sql

-- ============================================================================
-- 1. Top 10 accounts by transaction volume (successful transactions)
-- ============================================================================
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

-- ============================================================================
-- 2. Failed (and rejected) transactions by error category and reason
-- ============================================================================
SELECT
    bt.status,
    ft.error_category,
    ft.reason,
    COUNT(*) AS occurrence_count
FROM failed_transaction ft
JOIN bank_transaction bt ON bt.transaction_id = ft.transaction_id
GROUP BY bt.status, ft.error_category, ft.reason
ORDER BY occurrence_count DESC, bt.status, ft.error_category;

-- ============================================================================
-- 3. Daily transaction amount by type
-- ============================================================================
SELECT
    (created_at AT TIME ZONE 'UTC')::date AS tx_date,
    type,
    COUNT(*) AS total_attempts,
    COUNT(*) FILTER (WHERE status = 'SUCCESS') AS successful_count,
    COALESCE(SUM(amount) FILTER (WHERE status = 'SUCCESS'), 0) AS successful_amount
FROM bank_transaction
GROUP BY (created_at AT TIME ZONE 'UTC')::date, type
ORDER BY tx_date DESC, type;

-- ============================================================================
-- 4. Accounts with more than N transactions (N = 50; adjust threshold as needed)
-- ============================================================================
WITH params AS (
    SELECT 50 AS min_transactions
),
account_activity AS (
    SELECT source_account_id AS account_id, transaction_id, status
    FROM bank_transaction
    WHERE source_account_id IS NOT NULL
    UNION ALL
    SELECT destination_account_id AS account_id, transaction_id, status
    FROM bank_transaction
    WHERE destination_account_id IS NOT NULL
)
SELECT
    a.account_id,
    a.customer_id,
    a.status AS account_status,
    a.balance,
    COUNT(*) AS transaction_count,
    COUNT(*) FILTER (WHERE aa.status = 'SUCCESS') AS successful_count
FROM account_activity aa
JOIN account a ON a.account_id = aa.account_id
CROSS JOIN params p
GROUP BY a.account_id, a.customer_id, a.status, a.balance, p.min_transactions
HAVING COUNT(*) > p.min_transactions
ORDER BY transaction_count DESC, a.account_id;

-- ============================================================================
-- 5. Full transaction history for a customer with joins (example: CUST-0001)
-- ============================================================================
SELECT
    c.customer_id,
    c.full_name,
    a.account_id,
    bt.transaction_id,
    bt.type,
    bt.amount,
    bt.source_account_id,
    bt.destination_account_id,
    bt.status,
    bt.created_at,
    bt.completed_at,
    ta.occurred_at AS audit_occurred_at,
    ta.thread_name,
    ta.duration_ms,
    ft.error_category,
    ft.reason AS failure_reason
FROM customer c
JOIN account a ON a.customer_id = c.customer_id
JOIN bank_transaction bt
    ON bt.source_account_id = a.account_id
    OR bt.destination_account_id = a.account_id
LEFT JOIN transaction_audit ta ON ta.transaction_id = bt.transaction_id
LEFT JOIN failed_transaction ft ON ft.transaction_id = bt.transaction_id
WHERE c.customer_id = 'CUST-0001'
ORDER BY bt.created_at DESC, bt.transaction_id;
