package com.banking.transactionengine.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class TransferDeadlockTest {
    private static final int THREADS = 50;
    private static final int ROUNDS = 100;

    @Autowired
    private TransactionService transactionService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("""
                TRUNCATE TABLE failed_transaction, transaction_audit,
                    bank_transaction, account, customer RESTART IDENTITY CASCADE
                """);
        jdbcTemplate.update("INSERT INTO customer(customer_id, full_name) VALUES (?, ?)",
                "CUST-A", "Customer A");
        jdbcTemplate.update("INSERT INTO customer(customer_id, full_name) VALUES (?, ?)",
                "CUST-B", "Customer B");
        jdbcTemplate.update("""
                INSERT INTO account(account_id, customer_id, balance) VALUES
                    ('ACC-A', 'CUST-A', 1000000.00),
                    ('ACC-B', 'CUST-B', 1000000.00)
                """);
    }

    @Test
    void fiftyThreadsDoingBidirectionalTransfersFor100RoundsNeverDeadlock() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                CountDownLatch ready = new CountDownLatch(THREADS);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<TransactionResponse>> futures = new ArrayList<>(THREADS);
                int currentRound = round;

                for (int t = 0; t < THREADS; t++) {
                    int threadIdx = t;
                    boolean forward = (threadIdx % 2) == 0;
                    String source = forward ? "ACC-A" : "ACC-B";
                    String destination = forward ? "ACC-B" : "ACC-A";
                    futures.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        return transactionService.process(new TransactionRequest(
                                "DEADLOCK-R" + currentRound + "-T" + threadIdx,
                                TransactionType.TRANSFER,
                                source,
                                destination,
                                new BigDecimal("10.00")));
                    }));
                }

                ready.await();
                start.countDown();

                for (Future<TransactionResponse> future : futures) {
                    TransactionResponse response = future.get();
                    assertNotEquals(TransactionStatus.FAILED, response.status(),
                            "Unexpected FAILED outcome in round " + round + ": " + response.reason());
                    assertEquals(TransactionStatus.SUCCESS, response.status(),
                            "Expected SUCCESS in round " + round + " but got " + response);
                }
            }
        } finally {
            executor.shutdownNow();
        }

        BigDecimal balanceA = balance("ACC-A");
        BigDecimal balanceB = balance("ACC-B");
        assertEquals(0, new BigDecimal("2000000.00").compareTo(balanceA.add(balanceB)),
                "Total balance changed: ACC-A=" + balanceA + ", ACC-B=" + balanceB);
        Integer failedCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM failed_transaction", Integer.class);
        assertEquals(0, failedCount);
    }

    private BigDecimal balance(String accountId) {
        return jdbcTemplate.queryForObject(
                "SELECT balance FROM account WHERE account_id = ?", BigDecimal.class, accountId);
    }
}
