package com.banking.transactionengine.simulator;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Executes the SQL balance reconciliation script and reports PASS or FAIL.
 */
@Component
public class ReconciliationService {
    private static final String RECONCILIATION_SCRIPT_PATH = "db/reconciliation/reconcile_balances.sql";

    private final JdbcTemplate jdbcTemplate;
    private final String reconciliationSql;

    public ReconciliationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.reconciliationSql = loadSql();
    }

    public ReconciliationReport reconcile() {
        ReconciliationReport report = jdbcTemplate.queryForObject(reconciliationSql, (rs, rowNum) ->
                new ReconciliationReport(
                        rs.getLong("negative_balance_count"),
                        rs.getBigDecimal("opening_total"),
                        rs.getBigDecimal("successful_deposits"),
                        rs.getBigDecimal("successful_withdrawals"),
                        rs.getBigDecimal("expected_total"),
                        rs.getBigDecimal("actual_total"),
                        "PASS".equals(rs.getString("reconciliation_status"))));

        if (report == null) {
            throw new IllegalStateException("Reconciliation query returned no rows");
        }
        System.out.printf(
                "Reconciliation: negativeAccounts=%d opening=%s deposits=%s withdrawals=%s expected=%s actual=%s -> %s%n",
                report.negativeBalanceCount(), report.openingTotal(), report.successfulDeposits(),
                report.successfulWithdrawals(), report.expectedTotal(), report.actualTotal(),
                report.passed() ? "PASS" : "FAIL");
        return report;
    }

    private String loadSql() {
        try {
            return new ClassPathResource(RECONCILIATION_SCRIPT_PATH)
                    .getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to read " + RECONCILIATION_SCRIPT_PATH, exception);
        }
    }

    public record ReconciliationReport(
            long negativeBalanceCount,
            BigDecimal openingTotal,
            BigDecimal successfulDeposits,
            BigDecimal successfulWithdrawals,
            BigDecimal expectedTotal,
            BigDecimal actualTotal,
            boolean passed
    ) {
    }
}
