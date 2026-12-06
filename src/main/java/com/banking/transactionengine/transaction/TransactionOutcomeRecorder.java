package com.banking.transactionengine.transaction;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persists audit and system failure outcomes in independent transactions so audit entries capture
 * post-commit duration and failure records survive rollbacks without overwriting existing statuses.
 */
@Component
public class TransactionOutcomeRecorder {
    private static final int MAX_CATEGORY_LENGTH = 64;
    private static final int MAX_REASON_LENGTH = 500;
    private static final int MAX_THREAD_LENGTH = 120;

    private final JdbcTemplate jdbcTemplate;

    public TransactionOutcomeRecorder(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Records a post-commit audit row for a completed SUCCESS or REJECTED transaction.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void recordAudit(
            TransactionRequest request,
            TransactionStatus status,
            String category,
            String reason,
            String thread,
            long durationMs,
            Instant occurredAt
    ) {
        String safeCategory = category == null ? null : normalize(category, null, MAX_CATEGORY_LENGTH);
        String safeReason = reason == null ? null : normalize(reason, null, MAX_REASON_LENGTH);
        insertAuditRow(request, status, safeCategory, safeReason, thread, durationMs, occurredAt);
    }

    /**
     * Records a FAILED transaction in a new independent transaction if no record exists yet.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public TransactionResponse recordFailure(
            TransactionRequest request,
            String category,
            String reason,
            String thread,
            long durationMs
    ) {
        return recordFailure(request, category, reason, thread, durationMs, Instant.now());
    }

    /**
     * Records a FAILED transaction with an explicit event timestamp if no record exists yet.
     * Existing rows (e.g. SUCCESS, REJECTED, or FAILED) are left untouched and returned as-is.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public TransactionResponse recordFailure(
            TransactionRequest request,
            String category,
            String reason,
            String thread,
            long durationMs,
            Instant occurredAt
    ) {
        String safeCategory = normalize(category, "SYSTEM_ERROR", MAX_CATEGORY_LENGTH);
        String safeReason = normalize(reason, "Unexpected transaction failure", MAX_REASON_LENGTH);
        BigDecimal storableAmount = fitsNumeric19_2(request.amount()) ? request.amount() : null;

        int inserted = jdbcTemplate.update("""
                INSERT INTO bank_transaction
                    (transaction_id, type, amount, source_account_id, destination_account_id,
                     status, error_reason, completed_at)
                VALUES (?, ?, ?, ?, ?, 'FAILED', ?, clock_timestamp())
                ON CONFLICT (transaction_id) DO NOTHING
                """,
                request.transactionId(), request.type().name(), storableAmount,
                request.sourceAccountId(), request.destinationAccountId(), safeReason);

        if (inserted == 0) {
            return jdbcTemplate.queryForObject("""
                    SELECT transaction_id, status, error_reason
                    FROM bank_transaction
                    WHERE transaction_id = ?
                    """, (rs, rowNum) -> new TransactionResponse(
                    rs.getString("transaction_id"),
                    TransactionStatus.valueOf(rs.getString("status")),
                    rs.getString("error_reason")), request.transactionId());
        }

        insertAuditRow(request, TransactionStatus.FAILED, safeCategory, safeReason,
                thread, durationMs, occurredAt);

        jdbcTemplate.update("""
                INSERT INTO failed_transaction (transaction_id, error_category, reason)
                VALUES (?, ?, ?)
                ON CONFLICT (transaction_id) DO NOTHING
                """, request.transactionId(), safeCategory, safeReason);

        return new TransactionResponse(request.transactionId(), TransactionStatus.FAILED, safeReason);
    }

    private void insertAuditRow(
            TransactionRequest request,
            TransactionStatus status,
            String category,
            String reason,
            String thread,
            long durationMs,
            Instant occurredAt
    ) {
        String safeThread = normalize(thread, Thread.currentThread().getName(), MAX_THREAD_LENGTH);
        long safeDurationMs = Math.max(0L, durationMs);
        Instant eventTime = occurredAt != null ? occurredAt : Instant.now();

        jdbcTemplate.update("""
                INSERT INTO transaction_audit
                    (transaction_id, occurred_at, thread_name, operation, result,
                     duration_ms, error_category, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                request.transactionId(), OffsetDateTime.ofInstant(eventTime, ZoneOffset.UTC),
                safeThread, request.type().name(), status.name(),
                safeDurationMs, category, reason);
    }

    private boolean fitsNumeric19_2(BigDecimal amount) {
        return amount != null
                && amount.scale() <= 2
                && amount.precision() - amount.scale() <= 17;
    }

    private String normalize(String value, String fallback, int maxLength) {
        String resolved = (value == null || value.isBlank()) ? fallback : value;
        if (resolved == null) {
            return null;
        }
        return resolved.length() <= maxLength ? resolved : resolved.substring(0, maxLength);
    }
}
