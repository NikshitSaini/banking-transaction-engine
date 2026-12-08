WITH opening AS (
    SELECT (
        (SELECT COALESCE(SUM((1000 + ((i * 137) % 9000))::numeric(19, 2)), 0) FROM generate_series(1, 2000) AS s(i))
        + (SELECT COALESCE(SUM(1000.00::numeric(19, 2)), 0) FROM generate_series(2001, 2005) AS s(i))
    ) AS opening_total
),
actual AS (
    SELECT
        COALESCE(SUM(balance), 0) AS actual_total,
        COUNT(*) FILTER (WHERE balance < 0) AS negative_balance_count
    FROM account
),
tx_summary AS (
    SELECT
        COALESCE(SUM(amount) FILTER (WHERE type = 'DEPOSIT' AND status = 'SUCCESS'), 0) AS successful_deposits,
        COALESCE(SUM(amount) FILTER (WHERE type = 'WITHDRAWAL' AND status = 'SUCCESS'), 0) AS successful_withdrawals
    FROM bank_transaction
)
SELECT
    actual.negative_balance_count,
    opening.opening_total,
    tx_summary.successful_deposits,
    tx_summary.successful_withdrawals,
    (opening.opening_total + tx_summary.successful_deposits - tx_summary.successful_withdrawals) AS expected_total,
    actual.actual_total,
    CASE
        WHEN actual.negative_balance_count = 0
         AND actual.actual_total = (opening.opening_total + tx_summary.successful_deposits - tx_summary.successful_withdrawals)
        THEN 'PASS'
        ELSE 'FAIL'
    END AS reconciliation_status
FROM opening, actual, tx_summary;
