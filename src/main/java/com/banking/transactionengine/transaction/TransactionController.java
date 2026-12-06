package com.banking.transactionengine.transaction;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/transactions")
public class TransactionController {
    private final TransactionService transactionService;

    public TransactionController(TransactionService transactionService) {
        this.transactionService = transactionService;
    }

    @PostMapping
    public ResponseEntity<TransactionResponse> process(@RequestBody TransactionRequest request) {
        TransactionResponse response = transactionService.process(request);
        HttpStatus status = switch (response.status()) {
            case SUCCESS -> HttpStatus.OK;
            case REJECTED -> HttpStatus.BAD_REQUEST;
            case FAILED, PROCESSING -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        return ResponseEntity.status(status).body(response);
    }
}
