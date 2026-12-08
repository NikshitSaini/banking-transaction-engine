-- Kept reporting indexes verified with EXPLAIN (ANALYZE, BUFFERS) on 50,000-row simulator dataset.

-- Enables Index Only Scan (0 heap fetches) for successful outbound volume per account, cutting buffer reads by ~82%.
CREATE INDEX idx_tx_success_source_amount
    ON bank_transaction (source_account_id)
    INCLUDE (amount)
    WHERE status = 'SUCCESS' AND source_account_id IS NOT NULL;

-- Enables Index Only Scan (0 heap fetches) for successful inbound volume per account, cutting buffer reads by ~80%.
CREATE INDEX idx_tx_success_dest_amount
    ON bank_transaction (destination_account_id)
    INCLUDE (amount)
    WHERE status = 'SUCCESS' AND destination_account_id IS NOT NULL;
