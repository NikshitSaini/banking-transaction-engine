package com.banking.transactionengine.simulator;

import java.math.BigDecimal;
import javax.sql.DataSource;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

/**
 * Loads the repeatable banking seed dataset (1,000 customers, 2,000 ACTIVE accounts, and INACTIVE accounts).
 */
@Component
public class DataSeeder {
    private static final String SEED_SCRIPT_PATH = "db/seed/seed_banking_data.sql";

    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;

    public DataSeeder(DataSource dataSource, JdbcTemplate jdbcTemplate) {
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Resets and populates customer and account tables, returning the seeded opening balance total.
     */
    public BigDecimal seed() {
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(new ClassPathResource(SEED_SCRIPT_PATH));
        populator.execute(dataSource);
        BigDecimal openingTotal = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(balance), 0) FROM account", BigDecimal.class);
        return openingTotal != null ? openingTotal : BigDecimal.ZERO;
    }

    @Component
    @Profile("seed")
    static class SeedProfileRunner implements ApplicationRunner {
        private final DataSeeder dataSeeder;

        SeedProfileRunner(DataSeeder dataSeeder) {
            this.dataSeeder = dataSeeder;
        }

        @Override
        public void run(ApplicationArguments args) {
            BigDecimal openingTotal = dataSeeder.seed();
            System.out.printf("Seed complete. openingTotal=%s%n", openingTotal);
        }
    }
}
