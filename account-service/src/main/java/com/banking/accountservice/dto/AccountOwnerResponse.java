package com.banking.accountservice.dto;

import com.banking.accountservice.model.AccountStatus;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class AccountOwnerResponse {
    private String accountNumber;
    private String userId;
    private AccountStatus status;
}
