package com.banking.transactionengine.transaction;

public record TransactionResponse(
        String transactionId,
        TransactionStatus status,
        String reason
) {
}
