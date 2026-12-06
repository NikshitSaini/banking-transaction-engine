package com.banking.transactionengine.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RollbackTest {
    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TransactionOutcomeRecorder transactionOutcomeRecorder;

    @MockitoSpyBean
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        reset(jdbcTemplate);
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
    void databaseErrorAfterDebitRollsBackBalancesAndPersistsFailedOutcome() throws Exception {
        doThrow(new DataAccessResourceFailureException("Simulated DB failure before credit"))
                .when(jdbcTemplate)
                .update(eq("UPDATE account SET balance = balance + ? WHERE account_id = ?"),
                        eq(new BigDecimal("200.00")), eq("ACC-2"));

        String payload = """
                {
                  "transactionId": "FAIL-AFTER-DEBIT",
                  "type": "TRANSFER",
                  "sourceAccountId": "ACC-1",
                  "destinationAccountId": "ACC-2",
                  "amount": 200.00
                }
                """;

        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.transactionId").value("FAIL-AFTER-DEBIT"))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.reason").value("Simulated DB failure before credit"));

        // Confirm the debit SQL actually executed inside the rolled-back transaction before the fault.
        verify(jdbcTemplate).update(
                "UPDATE account SET balance = balance - ? WHERE account_id = ?",
                new BigDecimal("200.00"), "ACC-1");

        // Actual PostgreSQL balances must remain unchanged after rollback.
        assertEquals(new BigDecimal("1000.00"), balance("ACC-1"));
        assertEquals(new BigDecimal("500.00"), balance("ACC-2"));

        String persistedStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM bank_transaction WHERE transaction_id = 'FAIL-AFTER-DEBIT'",
                String.class);
        assertEquals("FAILED", persistedStatus);

        String failedReason = jdbcTemplate.queryForObject(
                "SELECT reason FROM failed_transaction WHERE transaction_id = 'FAIL-AFTER-DEBIT'",
                String.class);
        assertEquals("Simulated DB failure before credit", failedReason);

        String failedCategory = jdbcTemplate.queryForObject(
                "SELECT error_category FROM failed_transaction WHERE transaction_id = 'FAIL-AFTER-DEBIT'",
                String.class);
        assertEquals("DATABASE_ERROR", failedCategory);

        Integer auditCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM transaction_audit WHERE transaction_id = 'FAIL-AFTER-DEBIT' AND result = 'FAILED'",
                Integer.class);
        assertEquals(1, auditCount);

        // Duplicate submission returns the original stored FAILED outcome with HTTP 500.
        reset(jdbcTemplate);
        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.transactionId").value("FAIL-AFTER-DEBIT"))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.reason").value("Simulated DB failure before credit"));
    }

    @Test
    void recorderNeverOverwritesExistingSuccessOrRejectedStatusAndMapsHttpStatuses() throws Exception {
        String successPayload = """
                {
                  "transactionId": "TX-SUCCESS-FINAL",
                  "type": "TRANSFER",
                  "sourceAccountId": "ACC-1",
                  "destinationAccountId": "ACC-2",
                  "amount": 100.00
                }
                """;
        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(successPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        String rejectedPayload = """
                {
                  "transactionId": "TX-REJECTED-FINAL",
                  "type": "WITHDRAWAL",
                  "sourceAccountId": "ACC-1",
                  "amount": 5000.00
                }
                """;
        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rejectedPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        TransactionResponse afterSuccessAttempt = transactionOutcomeRecorder.recordFailure(
                new TransactionRequest("TX-SUCCESS-FINAL", TransactionType.TRANSFER,
                        "ACC-1", "ACC-2", new BigDecimal("100.00")),
                "DATABASE_ERROR", "Should not overwrite SUCCESS", "test-thread", 5L);
        assertEquals(TransactionStatus.SUCCESS, afterSuccessAttempt.status());

        TransactionResponse afterRejectedAttempt = transactionOutcomeRecorder.recordFailure(
                new TransactionRequest("TX-REJECTED-FINAL", TransactionType.WITHDRAWAL,
                        "ACC-1", null, new BigDecimal("5000.00")),
                "DATABASE_ERROR", "Should not overwrite REJECTED", "test-thread", 5L);
        assertEquals(TransactionStatus.REJECTED, afterRejectedAttempt.status());
        assertNotNull(afterRejectedAttempt.reason());

        assertEquals("SUCCESS", jdbcTemplate.queryForObject(
                "SELECT status FROM bank_transaction WHERE transaction_id = 'TX-SUCCESS-FINAL'",
                String.class));
        assertEquals("REJECTED", jdbcTemplate.queryForObject(
                "SELECT status FROM bank_transaction WHERE transaction_id = 'TX-REJECTED-FINAL'",
                String.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM failed_transaction WHERE transaction_id = 'TX-SUCCESS-FINAL'",
                Integer.class));
        assertEquals("INSUFFICIENT_BALANCE", jdbcTemplate.queryForObject(
                "SELECT error_category FROM failed_transaction WHERE transaction_id = 'TX-REJECTED-FINAL'",
                String.class));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM transaction_audit WHERE transaction_id = 'TX-SUCCESS-FINAL'",
                Integer.class));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM transaction_audit WHERE transaction_id = 'TX-REJECTED-FINAL'",
                Integer.class));

        // Duplicate requests return the original stored outcome and HTTP status.
        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(successPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        mockMvc.perform(post("/api/v1/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rejectedPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("REJECTED"));
    }

    private BigDecimal balance(String accountId) {
        return jdbcTemplate.queryForObject(
                "SELECT balance FROM account WHERE account_id = ?", BigDecimal.class, accountId);
    }
}
