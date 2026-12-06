package com.banking.transactionengine.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConcurrentDuplicateTest {
    @Autowired
    private TransactionService transactionService;

    @Autowired
    private MockMvc mockMvc;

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
    void twentyConcurrentDuplicatesChangeBalanceOnceAndReturnOriginalOutcome() throws Exception {
        TransactionRequest request = new TransactionRequest(
                "CONCURRENT-DUP-1", TransactionType.TRANSFER,
                "ACC-1", "ACC-2", new BigDecimal("150.00"));

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(20);
        List<Future<TransactionResponse>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return transactionService.process(request);
                }));
            }
            start.countDown();

            List<TransactionResponse> responses = new ArrayList<>();
            for (Future<TransactionResponse> future : futures) {
                responses.add(future.get());
            }

            assertEquals(20, responses.size());
            for (TransactionResponse response : responses) {
                assertEquals("CONCURRENT-DUP-1", response.transactionId());
                assertEquals(TransactionStatus.SUCCESS, response.status());
                assertNull(response.reason());
            }

            assertEquals(new BigDecimal("850.00"), balance("ACC-1"));
            assertEquals(new BigDecimal("650.00"), balance("ACC-2"));
            assertEquals(1, count("SELECT count(*) FROM bank_transaction WHERE transaction_id = 'CONCURRENT-DUP-1'"));
            assertEquals(1, count("SELECT count(*) FROM transaction_audit WHERE transaction_id = 'CONCURRENT-DUP-1'"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void existingOutcomeThrowsConflictWhenRowIsStillProcessing() throws Exception {
        jdbcTemplate.update("""
                INSERT INTO bank_transaction
                    (transaction_id, type, amount, source_account_id, destination_account_id, status)
                VALUES ('STUCK-PROCESSING', 'DEPOSIT', 10.00, NULL, 'ACC-2', 'PROCESSING')
                """);

        TransactionRequest request = new TransactionRequest(
                "STUCK-PROCESSING", TransactionType.DEPOSIT,
                null, "ACC-2", new BigDecimal("10.00"));

        assertThrows(TransactionConflictException.class, () -> transactionService.process(request));

        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "transactionId": "STUCK-PROCESSING",
                                  "type": "DEPOSIT",
                                  "destinationAccountId": "ACC-2",
                                  "amount": 10.00
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("TRANSACTION_CONFLICT"));
    }

    @Test
    void badAmountsArePersistedAsRejectedWhileMissingEnvelopeHasNoRecord() throws Exception {
        assertBadAmountRejected("BAD-ZERO", "0", false);
        assertBadAmountRejected("BAD-NEGATIVE", "-25.00", false);
        assertBadAmountRejected("BAD-DECIMALS", "12.345", true);
        assertBadAmountRejected("BAD-TOO-LARGE", "100000000000000000.00", true);

        // Duplicate submission of an unusable-amount transaction returns the original REJECTED outcome.
        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "transactionId": "BAD-DECIMALS",
                                  "type": "DEPOSIT",
                                  "destinationAccountId": "ACC-2",
                                  "amount": 12.345
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        assertEquals(1, count("SELECT count(*) FROM transaction_audit WHERE transaction_id = 'BAD-DECIMALS'"));

        // Missing transactionId or missing type still returns 400 with no database record.
        int beforeTxCount = count("SELECT count(*) FROM bank_transaction");
        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "type": "DEPOSIT",
                                  "destinationAccountId": "ACC-2",
                                  "amount": 10.00
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_TRANSACTION"));

        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "transactionId": "MISSING-TYPE",
                                  "destinationAccountId": "ACC-2",
                                  "amount": 10.00
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_TRANSACTION"));

        assertEquals(beforeTxCount, count("SELECT count(*) FROM bank_transaction"));
        assertEquals(0, count("SELECT count(*) FROM bank_transaction WHERE transaction_id = 'MISSING-TYPE'"));
    }

    private void assertBadAmountRejected(String transactionId, String rawAmount, boolean expectNullStoredAmount)
            throws Exception {
        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "transactionId": "%s",
                                  "type": "DEPOSIT",
                                  "destinationAccountId": "ACC-2",
                                  "amount": %s
                                }
                                """.formatted(transactionId, rawAmount)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.transactionId").value(transactionId))
                .andExpect(jsonPath("$.status").value("REJECTED"));

        String statusValue = jdbcTemplate.queryForObject(
                "SELECT status FROM bank_transaction WHERE transaction_id = ?",
                String.class, transactionId);
        assertEquals("REJECTED", statusValue);

        BigDecimal storedAmount = jdbcTemplate.queryForObject(
                "SELECT amount FROM bank_transaction WHERE transaction_id = ?",
                BigDecimal.class, transactionId);
        if (expectNullStoredAmount) {
            assertNull(storedAmount);
        }

        String failedReason = jdbcTemplate.queryForObject(
                "SELECT reason FROM failed_transaction WHERE transaction_id = ?",
                String.class, transactionId);
        assertTrue(failedReason != null && failedReason.contains(rawAmount),
                "Expected failed_transaction.reason to contain raw amount " + rawAmount + " but was: " + failedReason);
    }

    private BigDecimal balance(String accountId) {
        return jdbcTemplate.queryForObject(
                "SELECT balance FROM account WHERE account_id = ?", BigDecimal.class, accountId);
    }

    private int count(String sql) {
        return jdbcTemplate.queryForObject(sql, Integer.class);
    }
}
