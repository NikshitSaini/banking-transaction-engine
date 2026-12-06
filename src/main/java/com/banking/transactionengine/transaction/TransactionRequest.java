package com.banking.transactionengine.transaction;

import java.math.BigDecimal;

public record TransactionRequest(
        String transactionId,
        TransactionType type,
        String sourceAccountId,
        String destinationAccountId,
        BigDecimal amount
) {
}
