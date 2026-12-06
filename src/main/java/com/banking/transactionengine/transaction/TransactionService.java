package com.banking.transactionengine.transaction;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

@Service
public class TransactionService {
    private static final Logger log = LoggerFactory.getLogger(TransactionService.class);

    private final TransactionExecutor transactionExecutor;
    private final TransactionOutcomeRecorder transactionOutcomeRecorder;

    public TransactionService(
            TransactionExecutor transactionExecutor,
            TransactionOutcomeRecorder transactionOutcomeRecorder
    ) {
        this.transactionExecutor = transactionExecutor;
        this.transactionOutcomeRecorder = transactionOutcomeRecorder;
    }

    public TransactionResponse process(TransactionRequest request) {
        long startedAt = System.nanoTime();
        validateRequestEnvelope(request);

        try {
            TransactionExecutor.ExecutionResult result = transactionExecutor.execute(request);

            // Measure post-commit duration and timestamp only after TransactionExecutor returns.
            Instant occurredAt = Instant.now();
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000;
            String threadName = Thread.currentThread().getName();
            String maskedSource = maskAccountId(request.sourceAccountId());
            String maskedDestination = maskAccountId(request.destinationAccountId());

            if (result.duplicate()) {
                log.info("Banking transaction completed timestamp={} thread={} transactionId={} sourceAccountId={} destinationAccountId={} result=DUPLICATE originalStatus={} durationMs={}",
                        occurredAt, threadName, request.transactionId(),
                        maskedSource, maskedDestination, result.status(), durationMs);
            } else {
                transactionOutcomeRecorder.recordAudit(
                        request, result.status(), result.errorCategory(), result.reason(),
                        threadName, durationMs, occurredAt);
                if (result.status() != TransactionStatus.SUCCESS) {
                    log.warn("Banking transaction completed timestamp={} thread={} transactionId={} sourceAccountId={} destinationAccountId={} operation={} result={} errorCategory={} durationMs={}",
                            occurredAt, threadName, request.transactionId(),
                            maskedSource, maskedDestination,
                            request.type(), result.status(), result.errorCategory(), durationMs);
                } else {
                    log.info("Banking transaction completed timestamp={} thread={} transactionId={} sourceAccountId={} destinationAccountId={} operation={} result={} durationMs={}",
                            occurredAt, threadName, request.transactionId(),
                            maskedSource, maskedDestination,
                            request.type(), result.status(), durationMs);
                }
            }
            return new TransactionResponse(request.transactionId(), result.status(), result.reason());
        } catch (InvalidTransactionException | TransactionConflictException exception) {
            throw exception;
        } catch (DataAccessException exception) {
            return recordSystemFailure(request, "DATABASE_ERROR", exception, startedAt);
        } catch (RuntimeException exception) {
            return recordSystemFailure(request, "SYSTEM_ERROR", exception, startedAt);
        }
    }

    private TransactionResponse recordSystemFailure(
            TransactionRequest request,
            String category,
            RuntimeException exception,
            long startedAt
    ) {
        Instant occurredAt = Instant.now();
        long durationMs = (System.nanoTime() - startedAt) / 1_000_000;
        String threadName = Thread.currentThread().getName();
        String maskedSource = maskAccountId(request.sourceAccountId());
        String maskedDestination = maskAccountId(request.destinationAccountId());
        String reason = (exception.getMessage() != null && !exception.getMessage().isBlank())
                ? exception.getMessage()
                : exception.getClass().getSimpleName();
        TransactionResponse recorded = transactionOutcomeRecorder.recordFailure(
                request, category, reason, threadName, durationMs, occurredAt);
        if (recorded.status() == TransactionStatus.FAILED) {
            log.error("Banking transaction failed timestamp={} thread={} transactionId={} sourceAccountId={} destinationAccountId={} operation={} result={} errorCategory={} durationMs={}",
                    occurredAt, threadName, request.transactionId(),
                    maskedSource, maskedDestination,
                    request.type(), recorded.status(), category, durationMs, exception);
        } else {
            log.info("Banking transaction completed timestamp={} thread={} transactionId={} sourceAccountId={} destinationAccountId={} result=DUPLICATE originalStatus={} durationMs={}",
                    occurredAt, threadName, request.transactionId(),
                    maskedSource, maskedDestination, recorded.status(), durationMs);
        }
        return recorded;
    }

    private String maskAccountId(String accountId) {
        if (accountId == null) {
            return "null";
        }
        if (accountId.length() <= 4) {
            return "****";
        }
        int visibleSuffixLength = Math.min(4, accountId.length() - 3);
        return "***" + accountId.substring(accountId.length() - visibleSuffixLength);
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
    }

    private boolean exceedsAccountIdLimit(String accountId) {
        return accountId != null && accountId.length() > 64;
    }
}
