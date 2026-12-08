# Entity-Relationship Diagram

Schema defined by Flyway migrations [`V1__create_banking_schema.sql`](../src/main/resources/db/migration/V1__create_banking_schema.sql), [`V2__allow_null_transaction_amount.sql`](../src/main/resources/db/migration/V2__allow_null_transaction_amount.sql), and [`V3__add_reporting_indexes.sql`](../src/main/resources/db/migration/V3__add_reporting_indexes.sql).

```mermaid
erDiagram
    customer ||--o{ account : owns
    bank_transaction ||--o{ transaction_audit : audited_by
    bank_transaction ||--o| failed_transaction : failure_details
    account ||..o{ bank_transaction : "source_account_id (logical)"
    account ||..o{ bank_transaction : "destination_account_id (logical)"

    customer {
        varchar(64) customer_id PK
        varchar(200) full_name
        varchar(320) email UK
        timestamptz created_at
    }

    account {
        varchar(64) account_id PK
        varchar(64) customer_id FK
        numeric(19_2) balance "CHECK (balance >= 0)"
        varchar(16) status "ACTIVE | INACTIVE | CLOSED"
        timestamptz created_at
    }

    bank_transaction {
        varchar(100) transaction_id PK
        varchar(16) type "DEPOSIT | WITHDRAWAL | TRANSFER"
        numeric(19_2) amount "nullable for invalid-amount rejections"
        varchar(64) source_account_id "nullable; unreferenced to preserve bad IDs"
        varchar(64) destination_account_id "nullable; unreferenced to preserve bad IDs"
        varchar(16) status "PROCESSING | SUCCESS | FAILED | REJECTED"
        varchar(500) error_reason
        timestamptz created_at
        timestamptz completed_at
    }

    transaction_audit {
        bigint audit_id PK "IDENTITY"
        varchar(100) transaction_id FK
        timestamptz occurred_at
        varchar(120) thread_name
        varchar(16) operation
        varchar(16) result
        bigint duration_ms "CHECK (duration_ms >= 0)"
        varchar(64) error_category
        varchar(500) reason
    }

    failed_transaction {
        varchar(100) transaction_id PK,FK
        varchar(64) error_category
        varchar(500) reason
        timestamptz recorded_at
    }
```
