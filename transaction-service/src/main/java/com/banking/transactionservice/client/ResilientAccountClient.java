package com.banking.transactionservice.client;

import com.banking.transactionservice.dto.AccountOwnerResponse;
import com.banking.transactionservice.dto.BalanceChangeResponse;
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
    public BalanceChangeResponse deductBalance(
            String accountNumber,
            BigDecimal amount,
            String referenceId,
            String referenceType,
            String description) {
        return accountServiceClient.deductBalance(accountNumber, amount, referenceId, referenceType, description);
    }

    @CircuitBreaker(name = "accountService")
    @Retry(name = "accountService")
    public BalanceChangeResponse creditBalance(
            String accountNumber,
            BigDecimal amount,
            String referenceId,
            String referenceType,
            String description) {
        return accountServiceClient.creditBalance(accountNumber, amount, referenceId, referenceType, description);
    }

    @CircuitBreaker(name = "accountService")
    @Retry(name = "accountService")
    public AccountOwnerResponse getAccountOwner(String accountNumber) {
        return accountServiceClient.getAccountOwner(accountNumber);
    }
}
