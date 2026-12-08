# Architecture

## System Overview

```mermaid
flowchart LR
    Client["REST Client / curl / Future UI"] -->|"POST /api/v1/transactions"| Controller["TransactionController"]
    Sim["SimulatorRunner (--profile=simulator)"] -->|"BatchProcessor (N workers)"| Service
    Controller --> Service["TransactionService.process()"]
    Service -->|"TransactionTemplate (READ COMMITTED)"| Executor["TransactionExecutor.execute()"]
    Service -->|"REQUIRES_NEW audit / failure"| Recorder["TransactionOutcomeRecorder"]
    Executor -->|"Idempotency, FOR UPDATE locks, Balance UPDATE"| DB[("PostgreSQL 17")]
    Recorder -->|"transaction_audit / FAILED"| DB
```

## Request Execution & Transaction Flow

```mermaid
sequenceDiagram
    autonumber
    participant C as Client / BatchProcessor
    participant Ctrl as TransactionController
    participant Svc as TransactionService
    participant Exec as TransactionExecutor (READ COMMITTED)
    participant Rec as TransactionOutcomeRecorder (REQUIRES_NEW)
    participant DB as PostgreSQL 17

    C->>Ctrl: POST /api/v1/transactions
    Ctrl->>Svc: process(request)
    Svc->>Svc: validateRequestEnvelope(request) & start timer

    alt Normal / Business Outcome
        Svc->>Exec: execute(request)
        Exec->>DB: INSERT bank_transaction (PROCESSING) ON CONFLICT DO NOTHING
        alt Duplicate transactionId
            Exec->>DB: SELECT existing bank_transaction
            Exec-->>Svc: ExecutionResult(duplicate=true)
            Svc-->>Ctrl: 200 / 400 / 500 stored outcome
        else New transactionId
            Exec->>Exec: validateBusinessRequest(request)
            opt Valid amount & account shape
                Exec->>DB: SELECT account ... WHERE account_id IN (...) ORDER BY account_id FOR UPDATE
                Exec->>Exec: Check existence, ACTIVE status, balance >= amount
                Exec->>DB: UPDATE account SET balance = ...
            end
            Exec->>DB: UPDATE bank_transaction SET status = SUCCESS | REJECTED
            opt status == REJECTED
                Exec->>DB: INSERT failed_transaction
            end
            Exec-->>DB: COMMIT
            Exec-->>Svc: ExecutionResult(duplicate=false)
            Svc->>Rec: recordAudit(..., durationMs, occurredAt)
            Rec->>DB: INSERT transaction_audit + COMMIT
            Svc->>Svc: Log masked outcome
            Svc-->>Ctrl: 200 (SUCCESS) or 400 (REJECTED)
        end
    else DataAccessException / RuntimeException
        Exec-->>DB: ROLLBACK
        Exec-->>Svc: throws exception
        Svc->>Rec: recordFailure(request, category, reason, thread, durationMs)
        Rec->>DB: INSERT bank_transaction (FAILED) ON CONFLICT DO NOTHING
        Rec->>DB: INSERT transaction_audit & failed_transaction + COMMIT
        Svc-->>Ctrl: 500 (FAILED) or existing outcome
    end
```
