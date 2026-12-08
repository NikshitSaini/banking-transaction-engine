package com.banking.transactionengine.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class ManyAccountsConsistencyTest {
    private static final int ACCOUNT_COUNT = 10;
    private static final int THREAD_COUNT = 20;
    private static final int TRANSFER_COUNT = 5000;
    private static final BigDecimal INITIAL_BALANCE = new BigDecimal("1000.00");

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
        for (int i = 0; i < ACCOUNT_COUNT; i++) {
            jdbcTemplate.update("INSERT INTO customer(customer_id, full_name) VALUES (?, ?)",
                    "CUST-" + i, "Customer " + i);
            jdbcTemplate.update(
                    "INSERT INTO account(account_id, customer_id, balance) VALUES (?, ?, ?)",
                    "ACC-" + i, "CUST-" + i, INITIAL_BALANCE);
        }
    }

    @Test
    void fiveThousandRandomTransfersAcrossTenAccountsPreserveTotalMoney() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(THREAD_COUNT);
        List<Future<TransactionResponse>> futures = new ArrayList<>(TRANSFER_COUNT);
        try {
            for (int i = 0; i < TRANSFER_COUNT; i++) {
                int index = i;
                futures.add(executor.submit(() -> {
                    start.await();
                    ThreadLocalRandom random = ThreadLocalRandom.current();
                    int from = random.nextInt(ACCOUNT_COUNT);
                    int to = (from + 1 + random.nextInt(ACCOUNT_COUNT - 1)) % ACCOUNT_COUNT;
                    BigDecimal amount = BigDecimal.valueOf(random.nextInt(1, 30001), 2);
                    return transactionService.process(new TransactionRequest(
                            "RAND-TX-" + index,
                            TransactionType.TRANSFER,
                            "ACC-" + from,
                            "ACC-" + to,
                            amount));
                }));
            }
            start.countDown();

            for (Future<TransactionResponse> future : futures) {
                TransactionResponse response = future.get();
                assertNotEquals(TransactionStatus.FAILED, response.status(),
                        "Unexpected FAILED outcome: " + response.reason());
            }
        } finally {
            executor.shutdownNow();
        }

        List<BigDecimal> balances = jdbcTemplate.queryForList(
                "SELECT balance FROM account ORDER BY account_id", BigDecimal.class);
        assertEquals(ACCOUNT_COUNT, balances.size());

        BigDecimal total = BigDecimal.ZERO;
        for (BigDecimal balance : balances) {
            assertTrue(balance.compareTo(BigDecimal.ZERO) >= 0,
                    "Account balance fell below zero: " + balance);
            total = total.add(balance);
        }

        BigDecimal expectedTotal = INITIAL_BALANCE.multiply(BigDecimal.valueOf(ACCOUNT_COUNT));
        assertEquals(0, expectedTotal.compareTo(total),
                "Total balance mismatch: expected=" + expectedTotal + ", actual=" + total);
        assertEquals(TRANSFER_COUNT,
                jdbcTemplate.queryForObject("SELECT count(*) FROM bank_transaction", Integer.class));
        assertEquals(TRANSFER_COUNT,
                jdbcTemplate.queryForObject("SELECT count(*) FROM transaction_audit", Integer.class));
    }
}
