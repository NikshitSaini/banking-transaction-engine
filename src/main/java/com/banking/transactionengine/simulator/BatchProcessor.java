package com.banking.transactionengine.simulator;

import com.banking.transactionengine.transaction.TransactionResponse;
import com.banking.transactionengine.transaction.TransactionRequest;
import com.banking.transactionengine.transaction.TransactionService;
import com.banking.transactionengine.transaction.TransactionStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.stereotype.Component;

/**
 * Dispatches generated transaction workloads directly to TransactionService using a bounded pool.
 */
@Component
public class BatchProcessor {
    private final TransactionService transactionService;

    public BatchProcessor(TransactionService transactionService) {
        this.transactionService = transactionService;
    }

    public BatchResult process(List<TransactionRequest> requests, int workers) {
        if (workers < 1) {
            throw new IllegalArgumentException("workers must be at least 1");
        }
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        long startedAt = System.nanoTime();
        long successCount = 0;
        long rejectedCount = 0;
        long failedCount = 0;
        long errorCount = 0;

        try {
            List<Future<TransactionResponse>> futures = new ArrayList<>(requests.size());
            for (TransactionRequest request : requests) {
                Callable<TransactionResponse> task = () -> transactionService.process(request);
                futures.add(executor.submit(task));
            }
            for (Future<TransactionResponse> future : futures) {
                try {
                    TransactionResponse response = future.get();
                    if (response.status() == TransactionStatus.SUCCESS) {
                        successCount++;
                    } else if (response.status() == TransactionStatus.REJECTED) {
                        rejectedCount++;
                    } else {
                        failedCount++;
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    errorCount++;
                } catch (ExecutionException exception) {
                    errorCount++;
                }
            }
        } finally {
            executor.shutdownNow();
        }

        long durationMs = Math.max(1L, (System.nanoTime() - startedAt) / 1_000_000);
        double tps = (requests.size() * 1000.0) / durationMs;
        BatchResult result = new BatchResult(
                requests.size(), workers, successCount, rejectedCount, failedCount, errorCount, durationMs, tps);

        System.out.printf(
                "Batch completed: total=%d workers=%d SUCCESS=%d REJECTED=%d FAILED=%d errors=%d timeMs=%d TPS=%.2f%n",
                result.total(), result.workers(), result.successCount(), result.rejectedCount(),
                result.failedCount(), result.errorCount(), result.durationMs(), result.tps());
        return result;
    }

    public record BatchResult(
            int total,
            int workers,
            long successCount,
            long rejectedCount,
            long failedCount,
            long errorCount,
            long durationMs,
            double tps
    ) {
    }
}
