package com.banking.accountservice.controller;

import com.banking.accountservice.dto.AccountOwnerResponse;
import com.banking.accountservice.dto.AccountResponse;
import com.banking.accountservice.dto.BalanceChangeResponse;
import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.dto.LedgerEntryResponse;
import com.banking.accountservice.model.LedgerReferenceType;
import com.banking.accountservice.security.UserPrincipal;
import com.banking.accountservice.service.AccountService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;

@RestController
@RequestMapping("/api/v1/accounts")
@RequiredArgsConstructor
@Slf4j
public class AccountController {

    private final AccountService accountService;

    @PostMapping
    public ResponseEntity<AccountResponse> createAccount(
            @Valid @RequestBody CreateAccountRequest request,
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(accountService.createAccount(request, principal));
    }

    @GetMapping("/me")
    public ResponseEntity<List<AccountResponse>> getMyAccounts(
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseEntity.ok(accountService.getMyAccounts(principal));
    }

    @GetMapping("/{accountNumber}")
    public ResponseEntity<AccountResponse> getAccount(
            @PathVariable String accountNumber,
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseEntity.ok(accountService.getAccount(accountNumber, principal));
    }

    @GetMapping("/{accountNumber}/balance")
    public ResponseEntity<BigDecimal> getBalance(
            @PathVariable String accountNumber,
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseEntity.ok(accountService.getBalance(accountNumber, principal));
    }

    @GetMapping("/{accountNumber}/ledger")
    public ResponseEntity<Page<LedgerEntryResponse>> getLedgerStatement(
            @PathVariable String accountNumber,
            @PageableDefault(size = 20) Pageable pageable,
            @AuthenticationPrincipal UserPrincipal principal) {
        return ResponseEntity.ok(accountService.getLedgerStatement(accountNumber, pageable, principal));
    }

    @GetMapping("/{accountNumber}/owner")
    public ResponseEntity<AccountOwnerResponse> getAccountOwner(
            @PathVariable String accountNumber) {
        return ResponseEntity.ok(accountService.getAccountOwner(accountNumber));
    }

    @PutMapping("/{accountNumber}/block")
    public ResponseEntity<String> blockAccount(
            @PathVariable String accountNumber) {
        accountService.blockAccount(accountNumber);
        return ResponseEntity.ok("Account blocked successfully");
    }

    @PutMapping("/{accountNumber}/deduct")
    public ResponseEntity<BalanceChangeResponse> deductBalance(
            @PathVariable String accountNumber,
            @RequestParam BigDecimal amount,
            @RequestParam(required = false) String referenceId,
            @RequestParam(required = false, defaultValue = "TRANSFER") LedgerReferenceType referenceType,
            @RequestParam(required = false) String description) {
        return ResponseEntity.ok(accountService.deductBalance(
                accountNumber, amount, referenceId, referenceType, description));
    }

    @PutMapping("/{accountNumber}/credit")
    public ResponseEntity<BalanceChangeResponse> creditBalance(
            @PathVariable String accountNumber,
            @RequestParam BigDecimal amount,
            @RequestParam(required = false) String referenceId,
            @RequestParam(required = false, defaultValue = "SAGA_REFUND") LedgerReferenceType referenceType,
            @RequestParam(required = false) String description) {
        return ResponseEntity.ok(accountService.creditBalance(
                accountNumber, amount, referenceId, referenceType, description));
    }
}
