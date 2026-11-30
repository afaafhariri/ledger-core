package com.banking.transactionservice.client;

import com.banking.transactionservice.dto.AccountOwnerResponse;
import com.banking.transactionservice.dto.BalanceChangeResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.math.BigDecimal;

@FeignClient(name = "account-service", url = "${account.service.url}")
public interface AccountServiceClient {

    @PutMapping("/api/v1/accounts/{accountNumber}/deduct")
    BalanceChangeResponse deductBalance(
            @PathVariable String accountNumber,
            @RequestParam BigDecimal amount,
            @RequestParam(required = false) String referenceId,
            @RequestParam(required = false) String referenceType,
            @RequestParam(required = false) String description);

    @PutMapping("/api/v1/accounts/{accountNumber}/credit")
    BalanceChangeResponse creditBalance(
            @PathVariable String accountNumber,
            @RequestParam BigDecimal amount,
            @RequestParam(required = false) String referenceId,
            @RequestParam(required = false) String referenceType,
            @RequestParam(required = false) String description);

    @GetMapping("/api/v1/accounts/{accountNumber}/balance")
    BigDecimal getBalance(@PathVariable String accountNumber);

    @GetMapping("/api/v1/accounts/{accountNumber}/owner")
    AccountOwnerResponse getAccountOwner(@PathVariable String accountNumber);
}
