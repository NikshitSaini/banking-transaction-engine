package com.banking.transactionengine.simulator;

import com.banking.transactionengine.transaction.TransactionRequest;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * CLI entrypoint for the simulator profile supporting --workers N and --count N flags.
 */
@Component
@Profile("simulator")
public class SimulatorRunner implements ApplicationRunner {
    private static final int DEFAULT_WORKERS = 10;

    private final DataSeeder dataSeeder;
    private final WorkloadGenerator workloadGenerator;
    private final BatchProcessor batchProcessor;
    private final ReconciliationService reconciliationService;

    public SimulatorRunner(
            DataSeeder dataSeeder,
            WorkloadGenerator workloadGenerator,
            BatchProcessor batchProcessor,
            ReconciliationService reconciliationService
    ) {
        this.dataSeeder = dataSeeder;
        this.workloadGenerator = workloadGenerator;
        this.batchProcessor = batchProcessor;
        this.reconciliationService = reconciliationService;
    }

    @Override
    public void run(ApplicationArguments args) {
        int workers = parseIntFlag(args.getSourceArgs(), "workers", DEFAULT_WORKERS);
        int count = parseIntFlag(args.getSourceArgs(), "count", WorkloadGenerator.DEFAULT_COUNT);

        dataSeeder.seed();
        List<TransactionRequest> workload = workloadGenerator.generate(count);
        batchProcessor.process(workload, workers);
        ReconciliationService.ReconciliationReport report = reconciliationService.reconcile();
        if (!report.passed()) {
            throw new IllegalStateException("Balance reconciliation FAILED");
        }
    }

    static int parseIntFlag(String[] sourceArgs, String flagName, int defaultValue) {
        String longFlag = "--" + flagName;
        String prefix = longFlag + "=";
        for (int i = 0; i < sourceArgs.length; i++) {
            String arg = sourceArgs[i];
            if (arg.startsWith(prefix)) {
                return Integer.parseInt(arg.substring(prefix.length()));
            }
            if (arg.equals(longFlag) && i + 1 < sourceArgs.length) {
                return Integer.parseInt(sourceArgs[i + 1]);
            }
        }
        return defaultValue;
    }
}
