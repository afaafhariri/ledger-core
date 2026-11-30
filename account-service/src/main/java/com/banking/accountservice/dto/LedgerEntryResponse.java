package com.banking.accountservice.dto;

import com.banking.accountservice.model.LedgerEntryType;
import com.banking.accountservice.model.LedgerReferenceType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class LedgerEntryResponse {
    private String id;
    private String referenceId;
    private LedgerReferenceType referenceType;
    private String accountNumber;
    private LedgerEntryType entryType;
    private BigDecimal amount;
    private BigDecimal balanceBefore;
    private BigDecimal balanceAfter;
    private String description;
    private LocalDateTime createdAt;
}
