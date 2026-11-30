package com.banking.paymentservice.client;

import com.banking.paymentservice.dto.AccountOwnerResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(name = "account-service", url = "${account.service.url}")
public interface AccountServiceClient {

    @GetMapping("/api/v1/accounts/{accountNumber}/owner")
    AccountOwnerResponse getAccountOwner(@PathVariable String accountNumber);
}
