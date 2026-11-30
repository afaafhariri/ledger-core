package com.banking.transactionservice.model;

public enum OutboxStatus {
    PENDING,
    PUBLISHED,
    FAILED
}
