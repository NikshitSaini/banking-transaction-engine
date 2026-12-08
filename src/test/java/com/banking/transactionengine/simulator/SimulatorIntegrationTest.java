package com.banking.transactionengine.simulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.banking.transactionengine.transaction.TransactionRequest;
import com.banking.transactionengine.transaction.TransactionType;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class SimulatorIntegrationTest {
    @Autowired
    private DataSeeder dataSeeder;

    @Autowired
    private WorkloadGenerator workloadGenerator;

    @Autowired
    private BatchProcessor batchProcessor;

    @Autowired
    private ReconciliationService reconciliationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void seederIsRepeatableAndProducesExpectedCounts() {
        BigDecimal firstTotal = dataSeeder.seed();
        BigDecimal secondTotal = dataSeeder.seed();

        assertEquals(0, firstTotal.compareTo(secondTotal));
        assertEquals(1000, count("SELECT count(*) FROM customer"));
        assertEquals(2000, count("SELECT count(*) FROM account WHERE status = 'ACTIVE'"));
        assertEquals(5, count("SELECT count(*) FROM account WHERE status = 'INACTIVE'"));
    }

    @Test
    void workloadGeneratorProducesExpectedDeterministicMix() {
        List<TransactionRequest> first = workloadGenerator.generate(10_000);
        List<TransactionRequest> second = workloadGenerator.generate(10_000);

        assertEquals(10_000, first.size());
        assertEquals(first, second);

        long deposits = first.stream().filter(r -> r.type() == TransactionType.DEPOSIT).count();
        long withdrawals = first.stream().filter(r -> r.type() == TransactionType.WITHDRAWAL).count();
        long transfers = first.stream().filter(r -> r.type() == TransactionType.TRANSFER).count();

        Set<String> uniqueIds = new HashSet<>();
        first.forEach(r -> uniqueIds.add(r.transactionId()));
        int duplicates = first.size() - uniqueIds.size();

        assertTrue(deposits > 3500 && deposits < 4500, "Unexpected deposit count: " + deposits);
        assertTrue(withdrawals > 2500 && withdrawals < 3500, "Unexpected withdrawal count: " + withdrawals);
        assertTrue(transfers > 2500 && transfers < 3500, "Unexpected transfer count: " + transfers);
        assertTrue(duplicates > 100 && duplicates < 350, "Unexpected duplicate count: " + duplicates);
    }

    @Test
    void batchProcessorAndSqlReconciliationPassEndToEnd() {
        BigDecimal openingTotal = dataSeeder.seed();
        List<TransactionRequest> workload = workloadGenerator.generate(1_000);

        BatchProcessor.BatchResult batch = batchProcessor.process(workload, 10);
        assertEquals(1_000, batch.total());
        assertEquals(10, batch.workers());
        assertEquals(0, batch.failedCount());
        assertEquals(0, batch.errorCount());
        assertTrue(batch.successCount() > 0);
        assertTrue(batch.rejectedCount() > 0);
        assertEquals(1_000, batch.successCount() + batch.rejectedCount() + batch.failedCount());
        assertTrue(batch.tps() > 0);

        ReconciliationService.ReconciliationReport report = reconciliationService.reconcile();
        assertTrue(report.passed());
        assertEquals(0, report.negativeBalanceCount());
        assertEquals(0, openingTotal.compareTo(report.openingTotal()));
        assertEquals(0, report.expectedTotal().compareTo(report.actualTotal()));
    }

    @Test
    void cliFlagsSupportBothEqualsAndSpaceSeparatedSyntax() {
        assertEquals(16, SimulatorRunner.parseIntFlag(
                new String[]{"--workers", "16", "--count", "25000"}, "workers", 10));
        assertEquals(25000, SimulatorRunner.parseIntFlag(
                new String[]{"--workers", "16", "--count", "25000"}, "count", 50000));
        assertEquals(8, SimulatorRunner.parseIntFlag(
                new String[]{"--workers=8", "--count=1200"}, "workers", 10));
        assertEquals(1200, SimulatorRunner.parseIntFlag(
                new String[]{"--workers=8", "--count=1200"}, "count", 50000));
        assertEquals(10, SimulatorRunner.parseIntFlag(new String[]{}, "workers", 10));
        assertEquals(50000, SimulatorRunner.parseIntFlag(new String[]{}, "count", 50000));
    }

    private int count(String sql) {
        return jdbcTemplate.queryForObject(sql, Integer.class);
    }
}
