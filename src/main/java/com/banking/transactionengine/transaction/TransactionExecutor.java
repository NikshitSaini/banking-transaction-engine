package com.banking.transactionengine.transaction;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Executes a single banking transaction atomically inside an explicit READ COMMITTED transaction.
 */
@Component
public class TransactionExecutor {
    private static final int MAX_REASON_LENGTH = 500;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    public TransactionExecutor(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        // Set READ COMMITTED explicitly so a concurrent duplicate request that blocks on
        // INSERT ... ON CONFLICT (transaction_id) DO NOTHING acquires a fresh snapshot once
        // the first transaction commits and sees its final outcome, while SELECT ... FOR UPDATE
        // serializes concurrent balance updates on the locked account rows.
        this.transactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * Runs idempotency registration, validation, locking, balance updates, and status persistence in
     * one database transaction, committing both SUCCESS and business REJECTED outcomes.
     */
    public ExecutionResult execute(TransactionRequest request) {
        return Objects.requireNonNull(transactionTemplate.execute(status -> {
            BigDecimal storableAmount = fitsNumeric19_2(request.amount()) ? request.amount() : null;
            int inserted = jdbcTemplate.update("""
                    INSERT INTO bank_transaction
                        (transaction_id, type, amount, source_account_id, destination_account_id, status)
                    VALUES (?, ?, ?, ?, ?, 'PROCESSING')
                    ON CONFLICT (transaction_id) DO NOTHING
                    """,
                    request.transactionId(), request.type().name(), storableAmount,
                    request.sourceAccountId(), request.destinationAccountId());

            if (inserted == 0) {
                TransactionResponse existing = existingOutcome(request);
                return new ExecutionResult(existing.status(), null, existing.reason(), true);
            }

            Outcome outcome = validateBusinessRequest(request);
            if (outcome == null) {
                outcome = apply(request);
            }

            jdbcTemplate.update("""
                    UPDATE bank_transaction
                    SET status = ?, error_reason = ?, completed_at = clock_timestamp()
                    WHERE transaction_id = ?
                    """, outcome.status().name(), outcome.reason(), request.transactionId());

            if (outcome.status() != TransactionStatus.SUCCESS) {
                jdbcTemplate.update("""
                        INSERT INTO failed_transaction (transaction_id, error_category, reason)
                        VALUES (?, ?, ?)
                        """, request.transactionId(), outcome.errorCategory(), outcome.reason());
            }

            return new ExecutionResult(outcome.status(), outcome.errorCategory(), outcome.reason(), false);
        }));
    }

    private Outcome validateBusinessRequest(TransactionRequest request) {
        String amountError = badAmountReason(request.amount());
        if (amountError != null) {
            return Outcome.rejected("INVALID_AMOUNT", amountError);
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

    private boolean fitsNumeric19_2(BigDecimal amount) {
        return amount != null
                && amount.scale() <= 2
                && amount.precision() - amount.scale() <= 17;
    }

    private String badAmountReason(BigDecimal amount) {
        if (amount == null) {
            return "Invalid amount: null (must be greater than zero)";
        }
        String rawValue = amount.toPlainString();
        String reason;
        if (amount.scale() > 2) {
            reason = "Invalid amount '" + rawValue + "': must have at most 2 decimal places";
        } else if (amount.precision() - amount.scale() > 17) {
            reason = "Invalid amount '" + rawValue + "': exceeds NUMERIC(19,2) limit";
        } else if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            reason = "Invalid amount '" + rawValue + "': must be greater than zero";
        } else {
            return null;
        }
        return reason.length() <= MAX_REASON_LENGTH ? reason : reason.substring(0, MAX_REASON_LENGTH);
    }

    private TransactionResponse existingOutcome(TransactionRequest request) {
        return jdbcTemplate.queryForObject("""
                SELECT transaction_id, type, amount, source_account_id, destination_account_id, status, error_reason
                FROM bank_transaction WHERE transaction_id = ?
                """, (rs, rowNum) -> {
                    TransactionStatus existingStatus = TransactionStatus.valueOf(rs.getString("status"));
                    if (existingStatus == TransactionStatus.PROCESSING) {
                        throw new TransactionConflictException(
                                "Transaction is still processing for transactionId: " + request.transactionId());
                    }
                    BigDecimal storedAmount = rs.getBigDecimal("amount");
                    BigDecimal requestAmount = fitsNumeric19_2(request.amount()) ? request.amount() : null;
                    boolean amountMatches = requestAmount == null
                            ? storedAmount == null && Objects.equals(
                                    badAmountReason(request.amount()), rs.getString("error_reason"))
                            : storedAmount != null && requestAmount.compareTo(storedAmount) == 0;
                    boolean sameRequest = request.type().name().equals(rs.getString("type"))
                            && amountMatches
                            && Objects.equals(request.sourceAccountId(), rs.getString("source_account_id"))
                            && Objects.equals(request.destinationAccountId(),
                                    rs.getString("destination_account_id"));
                    if (!sameRequest) {
                        throw new InvalidTransactionException(
                                "transactionId was already used for a different request");
                    }
                    return new TransactionResponse(
                            rs.getString("transaction_id"),
                            existingStatus,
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
            return Outcome.rejected("INSUFFICIENT_BALANCE", "Available balance is insufficient");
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

        private static Outcome rejected(String category, String reason) {
            return new Outcome(TransactionStatus.REJECTED, category, reason);
        }
    }

    public record ExecutionResult(
            TransactionStatus status,
            String errorCategory,
            String reason,
            boolean duplicate
    ) {
    }
}
