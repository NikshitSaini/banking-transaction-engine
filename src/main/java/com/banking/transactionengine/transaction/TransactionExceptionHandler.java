package com.banking.transactionengine.transaction;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class TransactionExceptionHandler {
    @ExceptionHandler(InvalidTransactionException.class)
    public ResponseEntity<Map<String, String>> handleInvalidTransaction(InvalidTransactionException exception) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", "INVALID_TRANSACTION", "message", exception.getMessage()));
    }

    @ExceptionHandler(TransactionConflictException.class)
    public ResponseEntity<Map<String, String>> handleTransactionConflict(TransactionConflictException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", "TRANSACTION_CONFLICT", "message", exception.getMessage()));
    }
}
