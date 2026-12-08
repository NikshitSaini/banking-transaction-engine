package com.banking.transactionengine.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class TransactionValidationIntegrationTest {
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
                INSERT INTO account(account_id, customer_id, balance, status) VALUES
                    ('ACC-1', 'CUST-1', 1000.00, 'ACTIVE'),
                    ('ACC-INACTIVE', 'CUST-2', 500.00, 'INACTIVE')
                """);
    }

    @Test
    void invalidAmountCreatesRejectedAuditAndFailedRows() {
        TransactionResponse response = transactionService.process(new TransactionRequest(
                "VAL-INVALID-AMOUNT", TransactionType.DEPOSIT,
                null, "ACC-1", new BigDecimal("-50.00")));

        assertRejectedPersistence("VAL-INVALID-AMOUNT", "INVALID_AMOUNT", response);
        assertEquals(new BigDecimal("1000.00"), balance("ACC-1"));
    }

    @Test
    void inactiveAccountCreatesRejectedAuditAndFailedRows() {
        TransactionResponse response = transactionService.process(new TransactionRequest(
                "VAL-INACTIVE-ACCOUNT", TransactionType.WITHDRAWAL,
                "ACC-INACTIVE", null, new BigDecimal("50.00")));

        assertRejectedPersistence("VAL-INACTIVE-ACCOUNT", "ACCOUNT_INACTIVE", response);
        assertEquals(new BigDecimal("500.00"), balance("ACC-INACTIVE"));
    }

    @Test
    void accountNotFoundCreatesRejectedAuditAndFailedRows() {
        TransactionResponse response = transactionService.process(new TransactionRequest(
                "VAL-NOT-FOUND", TransactionType.WITHDRAWAL,
                "ACC-MISSING", null, new BigDecimal("50.00")));

        assertRejectedPersistence("VAL-NOT-FOUND", "ACCOUNT_NOT_FOUND", response);
    }

    @Test
    void insufficientBalanceCreatesRejectedAuditAndFailedRows() {
        TransactionResponse response = transactionService.process(new TransactionRequest(
                "VAL-INSUFFICIENT", TransactionType.WITHDRAWAL,
                "ACC-1", null, new BigDecimal("1500.00")));

        assertRejectedPersistence("VAL-INSUFFICIENT", "INSUFFICIENT_BALANCE", response);
        assertEquals(new BigDecimal("1000.00"), balance("ACC-1"));
    }

    @Test
    void sameSourceAndDestinationTransferCreatesRejectedAuditAndFailedRows() {
        TransactionResponse response = transactionService.process(new TransactionRequest(
                "VAL-SAME-ACCOUNT", TransactionType.TRANSFER,
                "ACC-1", "ACC-1", new BigDecimal("100.00")));

        assertRejectedPersistence("VAL-SAME-ACCOUNT", "INVALID_ACCOUNTS", response);
        assertEquals(new BigDecimal("1000.00"), balance("ACC-1"));
    }

    private void assertRejectedPersistence(
            String transactionId,
            String expectedCategory,
            TransactionResponse response
    ) {
        assertEquals(TransactionStatus.REJECTED, response.status());
        assertNotNull(response.reason());
        assertFalse(response.reason().isBlank());

        String txStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM bank_transaction WHERE transaction_id = ?",
                String.class, transactionId);
        assertEquals("REJECTED", txStatus);

        Integer auditCount = jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM transaction_audit
                WHERE transaction_id = ? AND result = 'REJECTED' AND error_category = ?
                """,
                Integer.class, transactionId, expectedCategory);
        assertEquals(1, auditCount);

        Integer failedCount = jdbcTemplate.queryForObject(
                """
                SELECT count(*) FROM failed_transaction
                WHERE transaction_id = ? AND error_category = ?
                """,
                Integer.class, transactionId, expectedCategory);
        assertEquals(1, failedCount);
    }

    private BigDecimal balance(String accountId) {
        return jdbcTemplate.queryForObject(
                "SELECT balance FROM account WHERE account_id = ?", BigDecimal.class, accountId);
    }
}
