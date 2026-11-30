package com.banking.transactionservice.model;

public enum TransactionStatus {
    INITIATED,
    PENDING,
    PROCESSING,
    PENDING_VERIFICATION,
    COMPLETED,
    COMPENSATING,
    REFUNDED,
    FAILED,
    FLAGGED
}
