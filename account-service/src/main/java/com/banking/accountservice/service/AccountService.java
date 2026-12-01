package com.banking.accountservice.service;

import com.banking.accountservice.dto.AccountOwnerResponse;
import com.banking.accountservice.dto.AccountResponse;
import com.banking.accountservice.dto.BalanceChangeResponse;
import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.dto.LedgerEntryResponse;
import com.banking.accountservice.exception.BusinessValidationException;
import com.banking.accountservice.exception.ResourceNotFoundException;
import com.banking.accountservice.model.*;
import com.banking.accountservice.repository.AccountRepository;
import com.banking.accountservice.repository.LedgerEntryRepository;
import com.banking.accountservice.repository.ProcessedEventRepository;
import com.banking.accountservice.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class AccountService {

    private final AccountRepository accountRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final ProcessedEventRepository processedEventRepository;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    @Transactional
    public AccountResponse createAccount(CreateAccountRequest request, UserPrincipal principal) {
        log.info("Creating account for user {} ({})", principal.getUserId(), request.getEmail());

        Account account = new Account();
        account.setUserId(principal.getUserId());
        account.setAccountHolderName(request.getAccountHolderName());
        account.setEmail(request.getEmail().trim().toLowerCase());
        account.setPhone(request.getPhone());
        account.setAccountType(request.getAccountType());
        account.setStatus(AccountStatus.ACTIVE);
        account.setBalance(request.getInitialDeposit());
        account.setAccountNumber(generateAccountNumber());
        account.setDailyTransactionLimit(
                request.getAccountType() == AccountType.SAVINGS
                        ? new BigDecimal("100000.00")
                        : new BigDecimal("500000.00")
        );

        Account saved = accountRepository.save(account);

        LedgerEntry initialEntry = LedgerEntry.builder()
                .referenceId(saved.getId())
                .referenceType(LedgerReferenceType.INITIAL_DEPOSIT)
                .accountNumber(saved.getAccountNumber())
                .entryType(LedgerEntryType.CREDIT)
                .amount(saved.getBalance())
                .balanceBefore(BigDecimal.ZERO)
                .balanceAfter(saved.getBalance())
                .description("Account opening initial deposit")
                .build();
        ledgerEntryRepository.save(initialEntry);

        log.info("Account created: {} for user {}", saved.getAccountNumber(), saved.getUserId());
        return mapToResponse(saved);
    }

    public List<AccountResponse> getMyAccounts(UserPrincipal principal) {
        return accountRepository.findByUserId(principal.getUserId())
                .stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    public AccountResponse getAccount(String accountNumber, UserPrincipal principal) {
        Account account = findByAccountNumber(accountNumber);
        verifyOwnershipOrPrivileged(account, principal);
        return mapToResponse(account);
    }

    public BigDecimal getBalance(String accountNumber, UserPrincipal principal) {
        Account account = findByAccountNumber(accountNumber);
        verifyOwnershipOrPrivileged(account, principal);
        return account.getBalance();
    }

    public Page<LedgerEntryResponse> getLedgerStatement(
            String accountNumber, Pageable pageable, UserPrincipal principal) {
        Account account = findByAccountNumber(accountNumber);
        verifyOwnershipOrPrivileged(account, principal);
        return ledgerEntryRepository
                .findByAccountNumberOrderByCreatedAtDesc(accountNumber, pageable)
                .map(this::mapLedgerToResponse);
    }

    public AccountOwnerResponse getAccountOwner(String accountNumber) {
        Account account = findByAccountNumber(accountNumber);
        return new AccountOwnerResponse(account.getAccountNumber(), account.getUserId(), account.getStatus());
    }

    @Transactional
    public void blockAccount(String accountNumber) {
        log.info("Blocking account: {}", accountNumber);
        Account account = findByAccountNumberForUpdate(accountNumber);
        account.setStatus(AccountStatus.BLOCKED);
        accountRepository.save(account);
        log.info("Account blocked: {}", accountNumber);
    }

    @Transactional
    public BalanceChangeResponse deductBalance(
            String accountNumber,
            BigDecimal amount,
            String referenceId,
            LedgerReferenceType referenceType,
            String description) {

        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessValidationException("Deduction amount must be positive");
        }

        String effectiveRefId = (referenceId != null && !referenceId.isBlank())
                ? referenceId
                : UUID.randomUUID().toString();
        LedgerReferenceType effectiveRefType = referenceType != null
                ? referenceType
                : LedgerReferenceType.TRANSFER;

        log.info("Deducting {} from account: {} (ref: {})", amount, accountNumber, effectiveRefId);
        Account account = findByAccountNumberForUpdate(accountNumber);

        // Idempotency check via immutable ledger unique key
        Optional<LedgerEntry> existing = ledgerEntryRepository
                .findByReferenceIdAndAccountNumberAndEntryType(effectiveRefId, accountNumber, LedgerEntryType.DEBIT);
        if (existing.isPresent()) {
            LedgerEntry entry = existing.get();
            log.info("Idempotent replay for DEBIT ref={} account={}", effectiveRefId, accountNumber);
            return BalanceChangeResponse.builder()
                    .accountNumber(accountNumber)
                    .referenceId(effectiveRefId)
                    .amount(entry.getAmount())
                    .balanceBefore(entry.getBalanceBefore())
                    .balanceAfter(entry.getBalanceAfter())
                    .idempotentReplay(true)
                    .build();
        }

        if (account.getStatus() != AccountStatus.ACTIVE) {
            throw new BusinessValidationException("Account is not active: " + accountNumber);
        }

        if (account.getBalance().compareTo(amount) < 0) {
            throw new BusinessValidationException("Insufficient balance");
        }

        // Enforce daily transaction limit
        LocalDateTime startOfDay = LocalDate.now().atStartOfDay();
        BigDecimal dailyDebits = ledgerEntryRepository.sumDailyDebits(accountNumber, startOfDay);
        if (dailyDebits.add(amount).compareTo(account.getDailyTransactionLimit()) > 0) {
            throw new BusinessValidationException(
                    "Daily transaction limit of " + account.getDailyTransactionLimit() + " exceeded");
        }

        BigDecimal balanceBefore = account.getBalance();
        BigDecimal balanceAfter = balanceBefore.subtract(amount);

        account.setBalance(balanceAfter);
        accountRepository.save(account);

        LedgerEntry entry = LedgerEntry.builder()
                .referenceId(effectiveRefId)
                .referenceType(effectiveRefType)
                .accountNumber(accountNumber)
                .entryType(LedgerEntryType.DEBIT)
                .amount(amount)
                .balanceBefore(balanceBefore)
                .balanceAfter(balanceAfter)
                .description(description != null ? description : "Account debit")
                .build();
        ledgerEntryRepository.save(entry);

        log.info("Balance deducted. Account: {} {} -> {}", accountNumber, balanceBefore, balanceAfter);
        return BalanceChangeResponse.builder()
                .accountNumber(accountNumber)
                .referenceId(effectiveRefId)
                .amount(amount)
                .balanceBefore(balanceBefore)
                .balanceAfter(balanceAfter)
                .idempotentReplay(false)
                .build();
    }

    @Transactional
    public BalanceChangeResponse creditBalance(
            String accountNumber,
            BigDecimal amount,
            String referenceId,
            LedgerReferenceType referenceType,
            String description) {

        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessValidationException("Credit amount must be positive");
        }

        String effectiveRefId = (referenceId != null && !referenceId.isBlank())
                ? referenceId
                : UUID.randomUUID().toString();
        LedgerReferenceType effectiveRefType = referenceType != null
                ? referenceType
                : LedgerReferenceType.TRANSFER;

        log.info("Crediting {} to account: {} (ref: {})", amount, accountNumber, effectiveRefId);
        Account account = findByAccountNumberForUpdate(accountNumber);

        // Idempotency check via immutable ledger unique key
        Optional<LedgerEntry> existing = ledgerEntryRepository
                .findByReferenceIdAndAccountNumberAndEntryType(effectiveRefId, accountNumber, LedgerEntryType.CREDIT);
        if (existing.isPresent()) {
            LedgerEntry entry = existing.get();
            log.info("Idempotent replay for CREDIT ref={} account={}", effectiveRefId, accountNumber);
            return BalanceChangeResponse.builder()
                    .accountNumber(accountNumber)
                    .referenceId(effectiveRefId)
                    .amount(entry.getAmount())
                    .balanceBefore(entry.getBalanceBefore())
                    .balanceAfter(entry.getBalanceAfter())
                    .idempotentReplay(true)
                    .build();
        }

        BigDecimal balanceBefore = account.getBalance();
        BigDecimal balanceAfter = balanceBefore.add(amount);

        account.setBalance(balanceAfter);
        accountRepository.save(account);

        LedgerEntry entry = LedgerEntry.builder()
                .referenceId(effectiveRefId)
                .referenceType(effectiveRefType)
                .accountNumber(accountNumber)
                .entryType(LedgerEntryType.CREDIT)
                .amount(amount)
                .balanceBefore(balanceBefore)
                .balanceAfter(balanceAfter)
                .description(description != null ? description : "Account credit")
                .build();
        ledgerEntryRepository.save(entry);

        log.info("Balance credited. Account: {} {} -> {}", accountNumber, balanceBefore, balanceAfter);
        return BalanceChangeResponse.builder()
                .accountNumber(accountNumber)
                .referenceId(effectiveRefId)
                .amount(amount)
                .balanceBefore(balanceBefore)
                .balanceAfter(balanceAfter)
                .idempotentReplay(false)
                .build();
    }

    @KafkaListener(topics = "transaction.completed")
    @Transactional
    public void consumeTransactionCompleted(@Payload Map<String, Object> payload) {
        String transactionId = (String) payload.get("transactionId");
        String eventId = extractEventId(payload, "transaction.completed", transactionId);

        if (processedEventRepository.existsById(eventId)) {
            log.info("Skipping duplicate transaction.completed event: {}", eventId);
            return;
        }

        String receiverAccount = (String) payload.get("receiverAccountNumber");
        BigDecimal amount = new BigDecimal(payload.get("amount").toString());
        String description = payload.get("description") != null
                ? payload.get("description").toString()
                : "Transfer received";

        log.info("Crediting account: {} amount: {} tx: {}", receiverAccount, amount, transactionId);
        creditBalance(receiverAccount, amount, transactionId, LedgerReferenceType.TRANSFER, description);
        processedEventRepository.save(new ProcessedEvent(eventId, "transaction.completed", LocalDateTime.now()));
    }

    @KafkaListener(topics = "fraud.detected")
    @Transactional
    public void consumeFraudDetected(@Payload Map<String, Object> payload) {
        String accountNumber = (String) payload.get("accountNumber");
        String fallbackId = payload.get("transactionId") != null
                ? payload.get("transactionId").toString()
                : accountNumber;
        String eventId = extractEventId(payload, "fraud.detected", fallbackId);

        if (processedEventRepository.existsById(eventId)) {
            log.info("Skipping duplicate fraud.detected event: {}", eventId);
            return;
        }

        log.info("Fraud detected — blocking account: {}", accountNumber);
        blockAccount(accountNumber);
        processedEventRepository.save(new ProcessedEvent(eventId, "fraud.detected", LocalDateTime.now()));
    }

    @KafkaListener(topics = "payment.completed")
    @Transactional
    public void consumePaymentCompleted(@Payload Map<String, Object> payload) {
        String paymentId = (String) payload.get("paymentId");
        String eventId = extractEventId(payload, "payment.completed", paymentId);

        if (processedEventRepository.existsById(eventId)) {
            log.info("Skipping duplicate payment.completed event: {}", eventId);
            return;
        }

        String accountNumber = (String) payload.get("accountNumber");
        BigDecimal amount = new BigDecimal(payload.get("amount").toString());
        String razorpayPaymentId = payload.get("razorpayPaymentId") != null
                ? payload.get("razorpayPaymentId").toString()
                : "";
        String description = payload.get("description") != null
                ? payload.get("description").toString()
                : "Razorpay deposit (" + razorpayPaymentId + ")";

        log.info("Crediting Razorpay deposit: account={} amount={} paymentId={}", accountNumber, amount, paymentId);
        creditBalance(accountNumber, amount, paymentId, LedgerReferenceType.RAZORPAY_DEPOSIT, description);
        processedEventRepository.save(new ProcessedEvent(eventId, "payment.completed", LocalDateTime.now()));
    }

    private String extractEventId(Map<String, Object> payload, String topic, String fallbackId) {
        Object id = payload.get("eventId");
        if (id != null && !id.toString().isBlank()) {
            return id.toString();
        }
        return topic + ":" + fallbackId;
    }

    private void verifyOwnershipOrPrivileged(Account account, UserPrincipal principal) {
        if (principal == null) {
            throw new AccessDeniedException("Authentication required");
        }
        if (principal.isAdmin() || principal.isInternal()) {
            return;
        }
        if (!account.getUserId().equals(principal.getUserId())) {
            throw new AccessDeniedException("You do not have permission to access account " + account.getAccountNumber());
        }
    }

    private String generateAccountNumber() {
        String accountNumber;
        do {
            long number = SECURE_RANDOM.nextLong(1_000_000_000_000L);
            accountNumber = String.format("%012d", number);
        } while (accountRepository.existsByAccountNumber(accountNumber));
        return accountNumber;
    }

    private Account findByAccountNumber(String accountNumber) {
        return accountRepository.findByAccountNumber(accountNumber)
                .orElseThrow(() -> new ResourceNotFoundException("Account not found: " + accountNumber));
    }

    private Account findByAccountNumberForUpdate(String accountNumber) {
        return accountRepository.findByAccountNumberForUpdate(accountNumber)
                .orElseThrow(() -> new ResourceNotFoundException("Account not found: " + accountNumber));
    }

    private AccountResponse mapToResponse(Account account) {
        AccountResponse response = new AccountResponse();
        response.setId(account.getId());
        response.setUserId(account.getUserId());
        response.setAccountNumber(account.getAccountNumber());
        response.setAccountHolderName(account.getAccountHolderName());
        response.setEmail(account.getEmail());
        response.setPhone(account.getPhone());
        response.setAccountType(account.getAccountType());
        response.setStatus(account.getStatus());
        response.setBalance(account.getBalance());
        response.setDailyTransactionLimit(account.getDailyTransactionLimit());
        response.setCreatedAt(account.getCreatedAt());
        return response;
    }

    private LedgerEntryResponse mapLedgerToResponse(LedgerEntry entry) {
        return LedgerEntryResponse.builder()
                .id(entry.getId())
                .referenceId(entry.getReferenceId())
                .referenceType(entry.getReferenceType())
                .accountNumber(entry.getAccountNumber())
                .entryType(entry.getEntryType())
                .amount(entry.getAmount())
                .balanceBefore(entry.getBalanceBefore())
                .balanceAfter(entry.getBalanceAfter())
                .description(entry.getDescription())
                .createdAt(entry.getCreatedAt())
                .build();
    }
}
