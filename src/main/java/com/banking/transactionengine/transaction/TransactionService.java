package com.banking.transactionengine.transaction;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TransactionService {
    private static final Logger log = LoggerFactory.getLogger(TransactionService.class);

    private final JdbcTemplate jdbcTemplate;

    public TransactionService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public TransactionResponse process(TransactionRequest request) {
        validateRequestEnvelope(request);
        int inserted = jdbcTemplate.update("""
                INSERT INTO bank_transaction
                    (transaction_id, type, amount, source_account_id, destination_account_id, status)
                VALUES (?, ?, ?, ?, ?, 'PROCESSING')
                ON CONFLICT (transaction_id) DO NOTHING
                """,
                request.transactionId(), request.type().name(), request.amount(),
                request.sourceAccountId(), request.destinationAccountId());

        if (inserted == 0) {
            return existingOutcome(request);
        }

        long startedAt = System.nanoTime();
        Outcome outcome = validateBusinessRequest(request);
        if (outcome == null) {
            outcome = apply(request);
        }
        long durationMs = (System.nanoTime() - startedAt) / 1_000_000;

        jdbcTemplate.update("""
                UPDATE bank_transaction
                SET status = ?, error_reason = ?, completed_at = CURRENT_TIMESTAMP
                WHERE transaction_id = ?
                """, outcome.status().name(), outcome.reason(), request.transactionId());
        jdbcTemplate.update("""
                INSERT INTO transaction_audit
                    (transaction_id, thread_name, operation, result, duration_ms, error_category, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                request.transactionId(), Thread.currentThread().getName(), request.type().name(),
                outcome.status().name(), durationMs, outcome.errorCategory(), outcome.reason());

        if (outcome.status() != TransactionStatus.SUCCESS) {
            jdbcTemplate.update("""
                    INSERT INTO failed_transaction (transaction_id, error_category, reason)
                    VALUES (?, ?, ?)
                    """, request.transactionId(), outcome.errorCategory(), outcome.reason());
            log.warn("Banking transaction completed transactionId={} sourceAccountId={} destinationAccountId={} operation={} result={} errorCategory={} durationMs={}",
                    request.transactionId(), request.sourceAccountId(), request.destinationAccountId(),
                    request.type(), outcome.status(), outcome.errorCategory(), durationMs);
        } else {
            log.info("Banking transaction completed transactionId={} sourceAccountId={} destinationAccountId={} operation={} result={} durationMs={}",
                    request.transactionId(), request.sourceAccountId(), request.destinationAccountId(),
                    request.type(), outcome.status(), durationMs);
        }
        return new TransactionResponse(request.transactionId(), outcome.status(), outcome.reason());
    }

    private void validateRequestEnvelope(TransactionRequest request) {
        if (request == null || request.transactionId() == null || request.transactionId().isBlank()) {
            throw new InvalidTransactionException("transactionId is required");
        }
        if (request.transactionId().length() > 100) {
            throw new InvalidTransactionException("transactionId must not exceed 100 characters");
        }
        if (request.type() == null) {
            throw new InvalidTransactionException("type is required");
        }
        if (exceedsAccountIdLimit(request.sourceAccountId())
                || exceedsAccountIdLimit(request.destinationAccountId())) {
            throw new InvalidTransactionException("account identifiers must not exceed 64 characters");
        }
        if (request.amount() != null && (request.amount().scale() > 2
                || request.amount().precision() - request.amount().scale() > 17)) {
            throw new InvalidTransactionException("amount must fit NUMERIC(19,2)");
        }
    }

    private boolean exceedsAccountIdLimit(String accountId) {
        return accountId != null && accountId.length() > 64;
    }

    private Outcome validateBusinessRequest(TransactionRequest request) {
        if (request.amount() == null || request.amount().compareTo(BigDecimal.ZERO) <= 0) {
            return Outcome.rejected("INVALID_AMOUNT", "Amount must be greater than zero");
        }
        boolean hasSource = request.sourceAccountId() != null && !request.sourceAccountId().isBlank();
        boolean hasDestination = request.destinationAccountId() != null
                && !request.destinationAccountId().isBlank();
        boolean validAccounts = switch (request.type()) {
            case DEPOSIT -> !hasSource && hasDestination;
            case WITHDRAWAL -> hasSource && !hasDestination;
            case TRANSFER -> hasSource && hasDestination
                    && !request.sourceAccountId().equals(request.destinationAccountId());
        };
        if (!validAccounts) {
            return Outcome.rejected("INVALID_ACCOUNTS", "Account identifiers do not match the transaction type");
        }
        return null;
    }

    private TransactionResponse existingOutcome(TransactionRequest request) {
        return jdbcTemplate.queryForObject("""
                SELECT transaction_id, type, amount, source_account_id, destination_account_id, status, error_reason
                FROM bank_transaction WHERE transaction_id = ?
                """, (rs, rowNum) -> {
                    BigDecimal storedAmount = rs.getBigDecimal("amount");
                    boolean sameRequest = request.type().name().equals(rs.getString("type"))
                            && (request.amount() == null ? storedAmount == null
                                    : storedAmount != null && request.amount().compareTo(storedAmount) == 0)
                            && Objects.equals(request.sourceAccountId(), rs.getString("source_account_id"))
                            && Objects.equals(request.destinationAccountId(),
                                    rs.getString("destination_account_id"));
                    if (!sameRequest) {
                        throw new InvalidTransactionException(
                                "transactionId was already used for a different request");
                    }
                    return new TransactionResponse(
                            rs.getString("transaction_id"),
                            TransactionStatus.valueOf(rs.getString("status")),
                            rs.getString("error_reason"));
                }, request.transactionId());
    }

    private Outcome apply(TransactionRequest request) {
        List<String> accountIds = new ArrayList<>();
        if (request.sourceAccountId() != null) {
            accountIds.add(request.sourceAccountId());
        }
        if (request.destinationAccountId() != null) {
            accountIds.add(request.destinationAccountId());
        }
        accountIds.sort(String::compareTo);

        String placeholders = String.join(",", accountIds.stream().map(id -> "?").toList());
        Map<String, AccountRow> accounts = new LinkedHashMap<>();
        jdbcTemplate.query("""
                SELECT account_id, balance, status FROM account
                WHERE account_id IN (%s) ORDER BY account_id FOR UPDATE
                """.formatted(placeholders),
                rs -> {
                    accounts.put(rs.getString("account_id"),
                            new AccountRow(rs.getBigDecimal("balance"), rs.getString("status")));
                },
                accountIds.toArray());

        for (String accountId : accountIds) {
            if (!accounts.containsKey(accountId)) {
                return Outcome.rejected("ACCOUNT_NOT_FOUND", "An account does not exist");
            }
            if (!"ACTIVE".equals(accounts.get(accountId).status())) {
                return Outcome.rejected("ACCOUNT_INACTIVE", "An account is not active");
            }
        }

        String sourceId = request.sourceAccountId();
        String destinationId = request.destinationAccountId();
        BigDecimal amount = request.amount();
        if (sourceId != null && accounts.get(sourceId).balance().compareTo(amount) < 0) {
            return Outcome.failed("INSUFFICIENT_BALANCE", "Available balance is insufficient");
        }
        if (sourceId != null) {
            jdbcTemplate.update("UPDATE account SET balance = balance - ? WHERE account_id = ?",
                    amount, sourceId);
        }
        if (destinationId != null) {
            jdbcTemplate.update("UPDATE account SET balance = balance + ? WHERE account_id = ?",
                    amount, destinationId);
        }
        return Outcome.success();
    }

    private record AccountRow(BigDecimal balance, String status) {
    }

    private record Outcome(TransactionStatus status, String errorCategory, String reason) {
        private static Outcome success() {
            return new Outcome(TransactionStatus.SUCCESS, null, null);
        }

        private static Outcome failed(String category, String reason) {
            return new Outcome(TransactionStatus.FAILED, category, reason);
        }

        private static Outcome rejected(String category, String reason) {
            return new Outcome(TransactionStatus.REJECTED, category, reason);
        }
    }
}
