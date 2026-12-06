package com.banking.transactionengine.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
class TransactionServiceIntegrationTest {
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
        jdbcTemplate.update("INSERT INTO customer(customer_id, full_name) VALUES (?, ?)",
                "CUST-2", "Customer Two");
        jdbcTemplate.update("""
                INSERT INTO account(account_id, customer_id, balance) VALUES
                    ('ACC-1', 'CUST-1', 1000.00),
                    ('ACC-2', 'CUST-2', 500.00)
                """);
    }

    @Test
    void transferIsIdempotentAndRejectsChangedPayload() {
        TransactionRequest request = new TransactionRequest(
                "TRANSFER-1", TransactionType.TRANSFER,
                "ACC-1", "ACC-2", new BigDecimal("250.00"));

        assertEquals(TransactionStatus.SUCCESS, transactionService.process(request).status());
        assertEquals(TransactionStatus.SUCCESS, transactionService.process(request).status());
        assertEquals(new BigDecimal("750.00"), balance("ACC-1"));
        assertEquals(new BigDecimal("750.00"), balance("ACC-2"));
        assertEquals(1, count("SELECT count(*) FROM transaction_audit"));
        assertThrows(InvalidTransactionException.class, () -> transactionService.process(
                new TransactionRequest("TRANSFER-1", TransactionType.TRANSFER,
                        "ACC-1", "ACC-2", new BigDecimal("200.00"))));
    }

    @Test
    void depositCreditsTheDestinationAccount() {
        TransactionResponse response = transactionService.process(new TransactionRequest(
                "DEPOSIT-1", TransactionType.DEPOSIT,
                null, "ACC-2", new BigDecimal("75.00")));

        assertEquals(TransactionStatus.SUCCESS, response.status());
        assertEquals(new BigDecimal("575.00"), balance("ACC-2"));
    }

    @Test
    void concurrentWithdrawalsCannotOverdrawAnAccount() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(20);
        List<Future<TransactionResponse>> requests = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                int requestNumber = i;
                requests.add(executor.submit(() -> {
                    start.await();
                    return transactionService.process(new TransactionRequest(
                            "WITHDRAW-" + requestNumber, TransactionType.WITHDRAWAL,
                            "ACC-1", null, new BigDecimal("100.00")));
                }));
            }
            start.countDown();
            List<TransactionResponse> responses = new ArrayList<>();
            for (Future<TransactionResponse> request : requests) {
                responses.add(request.get());
            }

            assertEquals(10, responses.stream()
                    .filter(response -> response.status() == TransactionStatus.SUCCESS).count());
            assertEquals(10, responses.stream()
                    .filter(response -> response.status() == TransactionStatus.FAILED).count());
            assertEquals(new BigDecimal("0.00"), balance("ACC-1"));
            assertEquals(20, count("SELECT count(*) FROM bank_transaction"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void nonexistentAccountRejectionIsPersisted() {
        TransactionResponse response = transactionService.process(new TransactionRequest(
                "UNKNOWN-ACCOUNT", TransactionType.WITHDRAWAL,
                "MISSING", null, new BigDecimal("1.00")));

        assertEquals(TransactionStatus.REJECTED, response.status());
        assertEquals(1, count("SELECT count(*) FROM failed_transaction WHERE transaction_id = 'UNKNOWN-ACCOUNT'"));
        assertEquals(1, count("SELECT count(*) FROM transaction_audit WHERE transaction_id = 'UNKNOWN-ACCOUNT'"));
    }

    private BigDecimal balance(String accountId) {
        return jdbcTemplate.queryForObject(
                "SELECT balance FROM account WHERE account_id = ?", BigDecimal.class, accountId);
    }

    private int count(String sql) {
        return jdbcTemplate.queryForObject(sql, Integer.class);
    }
}
