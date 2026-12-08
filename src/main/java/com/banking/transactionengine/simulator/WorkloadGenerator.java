package com.banking.transactionengine.simulator;

import com.banking.transactionengine.transaction.TransactionRequest;
import com.banking.transactionengine.transaction.TransactionType;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.springframework.stereotype.Component;

/**
 * Generates deterministic, realistic transaction workloads with mixed operations, duplicate IDs,
 * invalid/inactive accounts, oversized withdrawals, and hot-account contention.
 */
@Component
public class WorkloadGenerator {
    public static final int DEFAULT_COUNT = 50_000;
    public static final long DEFAULT_SEED = 42L;

    private static final int ACTIVE_ACCOUNTS = 2000;
    private static final int HOT_ACCOUNTS = 5;
    private static final int INACTIVE_START = 2001;
    private static final int INACTIVE_COUNT = 5;

    public List<TransactionRequest> generate() {
        return generate(DEFAULT_COUNT, DEFAULT_SEED);
    }

    public List<TransactionRequest> generate(int count) {
        return generate(count, DEFAULT_SEED);
    }

    public List<TransactionRequest> generate(int count, long seed) {
        if (count < 0) {
            throw new IllegalArgumentException("count must be non-negative");
        }
        Random random = new Random(seed);
        List<TransactionRequest> requests = new ArrayList<>(count);
        List<TransactionRequest> uniqueRequests = new ArrayList<>(count);

        for (int i = 0; i < count; i++) {
            if (!uniqueRequests.isEmpty() && random.nextDouble() < 0.02) {
                TransactionRequest original = uniqueRequests.get(random.nextInt(uniqueRequests.size()));
                requests.add(new TransactionRequest(
                        original.transactionId(),
                        original.type(),
                        original.sourceAccountId(),
                        original.destinationAccountId(),
                        original.amount()));
                continue;
            }

            String transactionId = "SIM-" + i;
            int typeRoll = random.nextInt(100);
            TransactionType type;
            if (typeRoll < 40) {
                type = TransactionType.DEPOSIT;
            } else if (typeRoll < 70) {
                type = TransactionType.WITHDRAWAL;
            } else {
                type = TransactionType.TRANSFER;
            }

            boolean invalidAccount = random.nextDouble() < 0.02;
            TransactionRequest request = switch (type) {
                case DEPOSIT -> new TransactionRequest(
                        transactionId,
                        TransactionType.DEPOSIT,
                        null,
                        invalidAccount ? pickInvalidOrInactiveAccount(random) : pickActiveAccount(random),
                        normalAmount(random));
                case WITHDRAWAL -> new TransactionRequest(
                        transactionId,
                        TransactionType.WITHDRAWAL,
                        invalidAccount ? pickInvalidOrInactiveAccount(random) : pickActiveAccount(random),
                        null,
                        (!invalidAccount && random.nextDouble() < 0.05)
                                ? oversizedAmount(random)
                                : normalAmount(random));
                case TRANSFER -> {
                    String source = invalidAccount
                            ? pickInvalidOrInactiveAccount(random)
                            : pickActiveAccount(random);
                    String destination = pickDistinctActiveAccount(random, source);
                    yield new TransactionRequest(
                            transactionId,
                            TransactionType.TRANSFER,
                            source,
                            destination,
                            normalAmount(random));
                }
            };
            uniqueRequests.add(request);
            requests.add(request);
        }
        return requests;
    }

    private String pickActiveAccount(Random random) {
        int accountNum = random.nextDouble() < 0.25
                ? 1 + random.nextInt(HOT_ACCOUNTS)
                : 1 + random.nextInt(ACTIVE_ACCOUNTS);
        return formatAccountId(accountNum);
    }

    private String pickDistinctActiveAccount(Random random, String source) {
        String candidate;
        do {
            candidate = pickActiveAccount(random);
        } while (candidate.equals(source));
        return candidate;
    }

    private String pickInvalidOrInactiveAccount(Random random) {
        if (random.nextBoolean()) {
            return formatAccountId(INACTIVE_START + random.nextInt(INACTIVE_COUNT));
        }
        return "ACC-MISSING-" + random.nextInt(10);
    }

    private String formatAccountId(int number) {
        return "ACC-" + String.format("%04d", number);
    }

    private BigDecimal normalAmount(Random random) {
        int cents = 1000 + random.nextInt(24_001); // 10.00 .. 250.00
        return BigDecimal.valueOf(cents, 2);
    }

    private BigDecimal oversizedAmount(Random random) {
        int cents = 5_000_000 + random.nextInt(5_000_001); // 50,000.00 .. 100,000.00
        return BigDecimal.valueOf(cents, 2);
    }
}
