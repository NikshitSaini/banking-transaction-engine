# Banking Transaction Engine

A Java 17 and Spring Boot backend for concurrent banking operations (`DEPOSIT`, `WITHDRAWAL`, `TRANSFER`), backed by PostgreSQL 17, Flyway migrations, `READ COMMITTED` transactions, deterministic row-level pessimistic locking (`SELECT ... FOR UPDATE`), idempotency, and full audit/failure logging.

## Prerequisites

- **Java:** 17+
- **Maven:** 3.9+
- **Docker & Docker Compose** (with Docker daemon running)

Optional environment overrides for the main service (`src/main/resources/application.yml`):
- `DB_URL` (default: `jdbc:postgresql://localhost:5432/banking`)
- `DB_USERNAME` (default: `banking`)
- `DB_PASSWORD` (default: `banking`)

## 1. Run the Integration Test Suite (`postgres-test`)

Tests run against an isolated PostgreSQL 17 container on port `5433` (`banking_test`) and truncate tables before each test case.

```bash
docker compose up -d --wait postgres-test
mvn clean verify
```

To run stability verification (5 consecutive runs):

```bash
for i in 1 2 3 4 5; do mvn -q test || break; done
```

## 2. Start the Dev Database and API Server

Start PostgreSQL 17 on port `5432`:

```bash
docker compose up -d --wait postgres
```

Start the HTTP API server (runs Flyway migrations `V1`–`V3` automatically on startup):

- **With seeded demo data** (1,000 customers `CUST-0001`–`CUST-1000`, 2,000 `ACTIVE` accounts `ACC-0001`–`ACC-2000`, and 5 `INACTIVE` accounts `ACC-2001`–`ACC-2005`):

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=seed
```

- **Or without seeding** (empty schema only):

```bash
mvn spring-boot:run
```

> To seed the database and exit without starting the web server, add `-Dspring-boot.run.arguments="--spring.main.web-application-type=none"`.

Verify the service is up:

```bash
curl -s http://localhost:8080/actuator/health
```

## 3. Submit Transactions (`curl` Examples)

> Run the `seed` profile (step 2) before trying these examples so `ACC-0001` and `ACC-0002` exist.

**Deposit (`200 OK`, `SUCCESS`):**

```bash
curl -i -X POST http://localhost:8080/api/v1/transactions \
  -H "Content-Type: application/json" \
  -d '{
    "transactionId": "TXN-DEMO-DEP-1",
    "type": "DEPOSIT",
    "destinationAccountId": "ACC-0001",
    "amount": 250.00
  }'
```

**Withdrawal (`200 OK`, `SUCCESS`):**

```bash
curl -i -X POST http://localhost:8080/api/v1/transactions \
  -H "Content-Type: application/json" \
  -d '{
    "transactionId": "TXN-DEMO-WDR-1",
    "type": "WITHDRAWAL",
    "sourceAccountId": "ACC-0001",
    "amount": 100.00
  }'
```

**Transfer (`200 OK`, `SUCCESS`):**

```bash
curl -i -X POST http://localhost:8080/api/v1/transactions \
  -H "Content-Type: application/json" \
  -d '{
    "transactionId": "TXN-DEMO-XFR-1",
    "type": "TRANSFER",
    "sourceAccountId": "ACC-0001",
    "destinationAccountId": "ACC-0002",
    "amount": 50.00
  }'
```

**Idempotent Replay (`200 OK`, returns stored `SUCCESS` without moving money again):**

```bash
curl -i -X POST http://localhost:8080/api/v1/transactions \
  -H "Content-Type: application/json" \
  -d '{
    "transactionId": "TXN-DEMO-XFR-1",
    "type": "TRANSFER",
    "sourceAccountId": "ACC-0001",
    "destinationAccountId": "ACC-0002",
    "amount": 50.00
  }'
```

**Business Rejection — Insufficient Balance (`400 Bad Request`, `REJECTED`):**

```bash
curl -i -X POST http://localhost:8080/api/v1/transactions \
  -H "Content-Type: application/json" \
  -d '{
    "transactionId": "TXN-DEMO-REJ-1",
    "type": "WITHDRAWAL",
    "sourceAccountId": "ACC-0001",
    "amount": 99999999.00
  }'
```

## 4. Run the Multi-Threaded Simulator

The `simulator` profile resets and seeds the database (`DataSeeder`), generates a deterministic workload (`WorkloadGenerator`, `DEFAULT_SEED = 42L`), dispatches across a worker pool (`BatchProcessor`), and verifies balance conservation via SQL (`ReconciliationService`).

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=simulator -Dspring-boot.run.arguments="--workers=10 --count=50000"
```

To run the full 1 / 5 / 10 / 20 worker benchmark suite and write `docs/perf-results.csv`:

```bash
./scripts/run-perf.sh
```

## 5. Run SQL Reports

Execute the 5 reporting queries in [`sql/reports.sql`](sql/reports.sql) against the `banking` database:

```bash
docker compose exec -T postgres psql -U banking -d banking < sql/reports.sql
```

## Documentation

- [`docs/architecture.md`](docs/architecture.md) — component and transaction-flow diagrams
- [`docs/er-diagram.md`](docs/er-diagram.md) — PostgreSQL schema ER diagram
- [`docs/design-note.md`](docs/design-note.md) — concurrency, locking, idempotency, outcome, and index design decisions
- [`docs/query-plans.md`](docs/query-plans.md) — `EXPLAIN (ANALYZE, BUFFERS)` before/after index benchmarks
- [`docs/performance-analysis.md`](docs/performance-analysis.md) — 1 / 5 / 10 / 20 worker scaling and bottleneck analysis
- [`docs/sample-logs.txt`](docs/sample-logs.txt) — sample structured logs from a mixed-outcome run
