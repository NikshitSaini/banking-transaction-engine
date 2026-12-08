package com.banking.transactionengine.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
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
class WithdrawalRaceTest {
    private static final int ROUNDS = 200;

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
                "CUST-1", "Customer One");
        jdbcTemplate.update("""
                INSERT INTO account(account_id, customer_id, balance)
                VALUES ('ACC-1', 'CUST-1', 10000.00)
                """);
    }

    @Test
    void concurrent7000And5000WithdrawalsNeverOverdrawAcross200Rounds() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                jdbcTemplate.update("UPDATE account SET balance = 10000.00 WHERE account_id = 'ACC-1'");

                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);
                int currentRound = round;

                Future<TransactionResponse> withdraw7000 = executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return transactionService.process(new TransactionRequest(
                            "RACE-" + currentRound + "-7000", TransactionType.WITHDRAWAL,
                            "ACC-1", null, new BigDecimal("7000.00")));
                });
                Future<TransactionResponse> withdraw5000 = executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return transactionService.process(new TransactionRequest(
                            "RACE-" + currentRound + "-5000", TransactionType.WITHDRAWAL,
                            "ACC-1", null, new BigDecimal("5000.00")));
                });

                ready.await();
                start.countDown();

                List<TransactionResponse> responses = List.of(withdraw7000.get(), withdraw5000.get());
                long successCount = responses.stream()
                        .filter(r -> r.status() == TransactionStatus.SUCCESS).count();
                long rejectedCount = responses.stream()
                        .filter(r -> r.status() == TransactionStatus.REJECTED).count();

                assertEquals(1, successCount, "Expected exactly 1 SUCCESS in round " + round);
                assertEquals(1, rejectedCount, "Expected exactly 1 REJECTED in round " + round);

                BigDecimal remaining = jdbcTemplate.queryForObject(
                        "SELECT balance FROM account WHERE account_id = 'ACC-1'",
                        BigDecimal.class);
                assertTrue(remaining != null && remaining.compareTo(BigDecimal.ZERO) >= 0,
                        "Balance went negative in round " + round + ": " + remaining);
                assertTrue(
                        remaining.compareTo(new BigDecimal("3000.00")) == 0
                                || remaining.compareTo(new BigDecimal("5000.00")) == 0,
                        "Unexpected balance in round " + round + ": " + remaining);
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
