TRUNCATE TABLE failed_transaction, transaction_audit, bank_transaction, account, customer
    RESTART IDENTITY CASCADE;

INSERT INTO customer (customer_id, full_name, email)
SELECT
    'CUST-' || LPAD(i::text, 4, '0'),
    'Customer ' || i,
    'customer' || i || '@example.com'
FROM generate_series(1, 1000) AS s(i);

INSERT INTO account (account_id, customer_id, balance, status)
SELECT
    'ACC-' || LPAD(i::text, 4, '0'),
    'CUST-' || LPAD((((i - 1) % 1000) + 1)::text, 4, '0'),
    (1000 + ((i * 137) % 9000))::numeric(19, 2),
    'ACTIVE'
FROM generate_series(1, 2000) AS s(i);

INSERT INTO account (account_id, customer_id, balance, status)
SELECT
    'ACC-' || LPAD(i::text, 4, '0'),
    'CUST-' || LPAD((((i - 1) % 1000) + 1)::text, 4, '0'),
    1000.00::numeric(19, 2),
    'INACTIVE'
FROM generate_series(2001, 2005) AS s(i);
