package com.banking.paymentservice.client;

import com.banking.paymentservice.dto.AccountOwnerResponse;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ResilientAccountClient {

    private final AccountServiceClient accountServiceClient;

    @CircuitBreaker(name = "accountService")
    @Retry(name = "accountService")
    public AccountOwnerResponse getAccountOwner(String accountNumber) {
        return accountServiceClient.getAccountOwner(accountNumber);
    }
}
