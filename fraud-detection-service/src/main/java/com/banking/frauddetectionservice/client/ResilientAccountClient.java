package com.banking.frauddetectionservice.client;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

@Component
@RequiredArgsConstructor
public class ResilientAccountClient {

    private final AccountServiceClient accountServiceClient;

    @CircuitBreaker(name = "accountService")
    @Retry(name = "accountService")
    public BigDecimal getBalance(String accountNumber) {
        return accountServiceClient.getBalance(accountNumber);
    }
}
