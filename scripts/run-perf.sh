#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

COUNT=50000
POOL_SIZE=32
WORKERS_LIST=(1 5 10 20)
CSV_FILE="docs/perf-results.csv"
LOG_DIR="target/perf"
BOTTLENECK_LOG="$LOG_DIR/bottlenecks.log"

mkdir -p docs "$LOG_DIR"

echo "workers,hikari_pool_size,total_count,success,rejected,failed,errors,time_ms,tps,reconciliation" > "$CSV_FILE"
: > "$BOTTLENECK_LOG"

echo "Building application once before benchmark runs..."
mvn -q package -DskipTests
JAR_PATH="target/transaction-engine-0.1.0-SNAPSHOT.jar"

for w in "${WORKERS_LIST[@]}"; do
    echo "=== Running benchmark: workers=$w pool=$POOL_SIZE count=$COUNT ==="
    RUN_LOG="$LOG_DIR/run-w${w}.log"

    java -jar "$JAR_PATH" \
        --spring.profiles.active=simulator \
        --spring.datasource.hikari.maximum-pool-size="$POOL_SIZE" \
        --workers="$w" \
        --count="$COUNT" > "$RUN_LOG" 2>&1 &
    APP_PID=$!

    {
        echo "--- Bottleneck samples for workers=$w (pool=$POOL_SIZE) ---"
        while kill -0 "$APP_PID" 2>/dev/null; do
            docker compose exec -T postgres psql -U banking -d banking -t -A -c "
                SELECT to_char(clock_timestamp(), 'HH24:MI:SS'),
                       COALESCE(wait_event_type, 'CPU/None'),
                       COALESCE(wait_event, 'None'),
                       state,
                       COUNT(*)
                FROM pg_stat_activity
                WHERE datname = 'banking' AND pid <> pg_backend_pid()
                GROUP BY 2, 3, 4
                ORDER BY 5 DESC;
            " 2>/dev/null || true
            LOCK_WAITS=$(docker compose exec -T postgres psql -U banking -d banking -t -A -c "
                SELECT COUNT(*) FROM pg_locks WHERE NOT granted;
            " 2>/dev/null || echo "0")
            echo "ungranted_locks=${LOCK_WAITS}"
            sleep 2
        done
    } >> "$BOTTLENECK_LOG" &
    SAMPLER_PID=$!

    wait "$APP_PID"
    APP_EXIT=$?
    wait "$SAMPLER_PID" || true

    if [[ "$APP_EXIT" -ne 0 ]]; then
        echo "Run failed for workers=$w (exit=$APP_EXIT). Check $RUN_LOG"
        exit "$APP_EXIT"
    fi

    BATCH_LINE=$(grep "Batch completed:" "$RUN_LOG" | tail -n 1)
    RECON_LINE=$(grep "Reconciliation:" "$RUN_LOG" | tail -n 1)

    SUCCESS=$(echo "$BATCH_LINE" | sed -n 's/.*SUCCESS=\([0-9]*\).*/\1/p')
    REJECTED=$(echo "$BATCH_LINE" | sed -n 's/.*REJECTED=\([0-9]*\).*/\1/p')
    FAILED=$(echo "$BATCH_LINE" | sed -n 's/.*FAILED=\([0-9]*\).*/\1/p')
    ERRORS=$(echo "$BATCH_LINE" | sed -n 's/.*errors=\([0-9]*\).*/\1/p')
    TIME_MS=$(echo "$BATCH_LINE" | sed -n 's/.*timeMs=\([0-9]*\).*/\1/p')
    TPS=$(echo "$BATCH_LINE" | sed -n 's/.*TPS=\([0-9.]*\).*/\1/p')
    RECON=$(echo "$RECON_LINE" | awk '{print $NF}')

    echo "$w,$POOL_SIZE,$COUNT,$SUCCESS,$REJECTED,$FAILED,$ERRORS,$TIME_MS,$TPS,$RECON" >> "$CSV_FILE"
    echo "Recorded: workers=$w timeMs=$TIME_MS TPS=$TPS reconciliation=$RECON"
done

echo "Done. Results written to $CSV_FILE and bottleneck samples to $BOTTLENECK_LOG"
