package com.banking.transactionservice.service;

import com.banking.transactionservice.client.ResilientAccountClient;
import com.banking.transactionservice.dto.AccountOwnerResponse;
import com.banking.transactionservice.dto.BalanceChangeResponse;
import com.banking.transactionservice.dto.TransactionResponse;
import com.banking.transactionservice.dto.TransferRequest;
import com.banking.transactionservice.event.TransactionCompletedEvent;
import com.banking.transactionservice.exception.GlobalExceptionHandler.BusinessValidationException;
import com.banking.transactionservice.exception.GlobalExceptionHandler.ConflictException;
import com.banking.transactionservice.exception.GlobalExceptionHandler.ForbiddenException;
import com.banking.transactionservice.exception.GlobalExceptionHandler.ResourceNotFoundException;
import com.banking.transactionservice.model.Transaction;
import com.banking.transactionservice.model.TransactionStatus;
import com.banking.transactionservice.model.TransactionType;
import com.banking.transactionservice.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class TransactionService {

    public static final String OTP_KEY_PREFIX = "verification:otp:";
    public static final int MAX_OTP_ATTEMPTS = 3;

    private final TransactionRepository transactionRepository;
    private final ResilientAccountClient accountServiceClient;
    private final OutboxService outboxService;
    private final IdempotencyService idempotencyService;
    private final RedisTemplate<String, String> redisTemplate;

    private static final String TRANSACTION_INITIATED_TOPIC = "transaction.initiated";
    private static final String TRANSACTION_COMPLETED_TOPIC = "transaction.completed";
    private static final String TRANSACTION_REFUNDED_TOPIC = "transaction.refunded";
    private static final String FRAUD_DETECTED_TOPIC = "fraud.detected";

    @Transactional
    public TransactionResponse transfer(
            TransferRequest request,
            String idempotencyKey,
            String userId,
            String userRole) {

        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new BusinessValidationException("Idempotency-Key header is required");
        }

        if (request.getSenderAccountNumber().equals(request.getReceiverAccountNumber())) {
            throw new BusinessValidationException("Sender and receiver accounts must be different");
        }

        verifyAccountOwnership(request.getSenderAccountNumber(), userId, userRole);

        String requestHash = idempotencyService.computeHash(String.join("|",
                userId != null ? userId : "",
                request.getSenderAccountNumber(),
                request.getReceiverAccountNumber(),
                request.getAmount().stripTrailingZeros().toPlainString(),
                request.getDescription() != null ? request.getDescription() : ""
        ));

        Optional<TransactionResponse> cached = idempotencyService.findExistingResponse(
                idempotencyKey, requestHash, TransactionResponse.class);
        if (cached.isPresent()) {
            log.info("Idempotent replay for transfer key={}", idempotencyKey);
            return cached.get();
        }

        log.info("SAGA START - Transfer: {} -> {} amount: {} key: {}",
                request.getSenderAccountNumber(),
                request.getReceiverAccountNumber(),
                request.getAmount(),
                idempotencyKey);

        String referenceNumber = UUID.randomUUID().toString();

        // SAGA STEP 1: Deduct from sender (idempotent via idempotencyKey)
        BalanceChangeResponse debitResult = accountServiceClient.deductBalance(
                request.getSenderAccountNumber(),
                request.getAmount(),
                idempotencyKey,
                "TRANSFER",
                request.getDescription());

        Transaction transaction = new Transaction();
        transaction.setSenderAccountNumber(request.getSenderAccountNumber());
        transaction.setReceiverAccountNumber(request.getReceiverAccountNumber());
        transaction.setAmount(request.getAmount());
        transaction.setType(TransactionType.TRANSFER);
        transaction.setStatus(TransactionStatus.PROCESSING);
        transaction.setDescription(request.getDescription());
        transaction.setReferenceNumber(referenceNumber);
        transaction.setOtpAttempts(0);

        Transaction savedTransaction = transactionRepository.save(transaction);
        log.info("Transaction saved as PROCESSING: {}", savedTransaction.getId());

        // SAGA STEP 2: Enqueue outbox event atomically within the same DB transaction
        Map<String, Object> initiatedPayload = new HashMap<>();
        initiatedPayload.put("transactionId", savedTransaction.getId());
        initiatedPayload.put("senderAccountNumber", savedTransaction.getSenderAccountNumber());
        initiatedPayload.put("receiverAccountNumber", savedTransaction.getReceiverAccountNumber());
        initiatedPayload.put("amount", savedTransaction.getAmount());
        initiatedPayload.put("description", savedTransaction.getDescription());
        if (debitResult != null && debitResult.getBalanceBefore() != null) {
            initiatedPayload.put("senderBalanceBeforeDebit", debitResult.getBalanceBefore());
        }

        outboxService.enqueue(
                "TRANSACTION",
                savedTransaction.getId(),
                TRANSACTION_INITIATED_TOPIC,
                savedTransaction.getId(),
                initiatedPayload
        );
        log.info("SAGA STEP 2 - TransactionInitiatedEvent enqueued in outbox: {}", savedTransaction.getId());

        TransactionResponse response = mapToResponse(savedTransaction);
        idempotencyService.saveResponse(idempotencyKey, userId, requestHash, response, HttpStatus.CREATED.value());
        return response;
    }

    public TransactionResponse getTransaction(String transactionId, String userId, String userRole) {
        Transaction transaction = transactionRepository
                .findById(transactionId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Transaction not found: " + transactionId
                ));
        verifyAccountOwnership(transaction.getSenderAccountNumber(), userId, userRole);
        return mapToResponse(transaction);
    }

    public List<TransactionResponse> getTransactionHistory(String accountNumber, String userId, String userRole) {
        verifyAccountOwnership(accountNumber, userId, userRole);
        return transactionRepository
                .findBySenderAccountNumberOrderByCreatedAtDesc(accountNumber)
                .stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    @Transactional(noRollbackFor = BusinessValidationException.class)
    public TransactionResponse verifyOTP(String transactionID, String otp, String userId, String userRole) {
        log.info("OTP verification for transaction: {}", transactionID);

        Transaction transaction = transactionRepository.findByIdForUpdate(transactionID)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Transaction not found " + transactionID
                ));

        verifyAccountOwnership(transaction.getSenderAccountNumber(), userId, userRole);

        // State machine guard: prevent re-entry on COMPLETED, REFUNDED, PROCESSING, etc.
        if (transaction.getStatus() != TransactionStatus.PENDING_VERIFICATION) {
            throw new ConflictException(
                    "Transaction " + transactionID + " is not pending OTP verification (status: "
                            + transaction.getStatus() + ")");
        }

        String otpKey = OTP_KEY_PREFIX + transactionID;
        String storedOtp = redisTemplate.opsForValue().get(otpKey);
        boolean isExpired = storedOtp == null
                || (transaction.getOtpExpiresAt() != null && LocalDateTime.now().isAfter(transaction.getOtpExpiresAt()));

        if (isExpired) {
            log.warn("OTP expired for transaction: {}", transactionID);
            redisTemplate.delete(otpKey);
            compensateTransaction(transaction, "OTP expired - transaction cancelled and amount refunded");
            return mapToResponse(transaction);
        }

        if (otp == null || !constantTimeEquals(storedOtp, otp.trim())) {
            int attempts = transaction.getOtpAttempts() + 1;
            transaction.setOtpAttempts(attempts);

            if (attempts >= MAX_OTP_ATTEMPTS) {
                log.warn("Max OTP attempts ({}) reached - blocking account and refunding: {}",
                        MAX_OTP_ATTEMPTS, transactionID);
                redisTemplate.delete(otpKey);
                blockAccountAndCompensate(transaction,
                        "Maximum OTP attempts exceeded - transaction cancelled, account blocked for security");
                return mapToResponse(transaction);
            }

            transactionRepository.save(transaction);
            int remaining = MAX_OTP_ATTEMPTS - attempts;
            log.warn("Invalid OTP for transaction {} (attempt {}/{})", transactionID, attempts, MAX_OTP_ATTEMPTS);
            throw new BusinessValidationException("Invalid OTP. Remaining attempts: " + remaining);
        }

        log.info("OTP verified - completing transaction: {}", transactionID);
        redisTemplate.delete(otpKey);
        completeTransaction(transaction);
        return mapToResponse(transaction);
    }

    @Transactional
    public boolean compensateExpiredOtp(String transactionId) {
        Transaction transaction = transactionRepository.findByIdForUpdate(transactionId)
                .orElse(null);
        if (transaction == null || transaction.getStatus() != TransactionStatus.PENDING_VERIFICATION) {
            return false;
        }
        if (transaction.getOtpExpiresAt() != null && LocalDateTime.now().isBefore(transaction.getOtpExpiresAt())) {
            return false;
        }

        redisTemplate.delete(OTP_KEY_PREFIX + transactionId);
        compensateTransaction(transaction, "OTP verification window expired - auto-refunded by sweeper");
        return true;
    }

    private void compensateTransaction(Transaction transaction, String reason) {
        log.warn("SAGA COMPENSATION - refunding: {} amount: {}",
                transaction.getSenderAccountNumber(),
                transaction.getAmount());

        transaction.setStatus(TransactionStatus.COMPENSATING);
        transactionRepository.save(transaction);

        accountServiceClient.creditBalance(
                transaction.getSenderAccountNumber(),
                transaction.getAmount(),
                transaction.getId(),
                "SAGA_REFUND",
                reason);

        transaction.setStatus(TransactionStatus.REFUNDED);
        transaction.setFailureReason(reason +
                " - SAGA Compensation executed, amount refunded at " + LocalDateTime.now());
        transactionRepository.save(transaction);

        Map<String, Object> refundEvent = new HashMap<>();
        refundEvent.put("transactionId", transaction.getId());
        refundEvent.put("senderAccountNumber", transaction.getSenderAccountNumber());
        refundEvent.put("amount", transaction.getAmount());
        refundEvent.put("reason", reason);

        outboxService.enqueue(
                "TRANSACTION",
                transaction.getId(),
                TRANSACTION_REFUNDED_TOPIC,
                transaction.getId(),
                refundEvent
        );

        log.info("SAGA COMPENSATION COMPLETE - {} refunded to {}",
                transaction.getAmount(), transaction.getSenderAccountNumber());
    }

    private void blockAccountAndCompensate(Transaction transaction, String reason) {
        Map<String, Object> fraudEvent = new HashMap<>();
        fraudEvent.put("transactionId", transaction.getId());
        fraudEvent.put("accountNumber", transaction.getSenderAccountNumber());
        fraudEvent.put("reason", reason);

        outboxService.enqueue(
                "TRANSACTION",
                transaction.getId(),
                FRAUD_DETECTED_TOPIC,
                transaction.getSenderAccountNumber(),
                fraudEvent
        );
        log.warn("fraud.detected enqueued in outbox - account: {} will be blocked",
                transaction.getSenderAccountNumber());

        compensateTransaction(transaction, reason);
    }

    private void completeTransaction(Transaction transaction) {
        transaction.setStatus(TransactionStatus.COMPLETED);
        transaction.setCompletedAt(LocalDateTime.now());
        transactionRepository.save(transaction);

        TransactionCompletedEvent completedEvent = new TransactionCompletedEvent(
                transaction.getId(),
                transaction.getSenderAccountNumber(),
                transaction.getReceiverAccountNumber(),
                transaction.getAmount(),
                transaction.getDescription()
        );

        outboxService.enqueue(
                "TRANSACTION",
                transaction.getId(),
                TRANSACTION_COMPLETED_TOPIC,
                transaction.getId(),
                completedEvent
        );

        log.info("SAGA COMPLETE - Transaction {} completed & enqueued in outbox", transaction.getId());
    }

    @Transactional
    public void processCleanResult(String transactionID) {
        Transaction transaction = transactionRepository.findByIdForUpdate(transactionID)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Transaction not found " + transactionID
                ));

        if (transaction.getStatus() != TransactionStatus.PROCESSING) {
            log.warn("Transaction {} not PROCESSING - skipping", transactionID);
            return;
        }

        completeTransaction(transaction);
    }

    private boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    private void verifyAccountOwnership(String accountNumber, String userId, String userRole) {
        if ("ROLE_ADMIN".equals(userRole)) {
            return;
        }
        if (userId == null || userId.isBlank()) {
            throw new ForbiddenException("Missing authenticated user context");
        }
        AccountOwnerResponse owner = accountServiceClient.getAccountOwner(accountNumber);
        if (owner == null || !userId.equals(owner.getUserId())) {
            throw new ForbiddenException("You do not own account: " + accountNumber);
        }
    }

    private TransactionResponse mapToResponse(Transaction transaction) {
        TransactionResponse response = new TransactionResponse();
        response.setId(transaction.getId());
        response.setSenderAccountNumber(transaction.getSenderAccountNumber());
        response.setReceiverAccountNumber(transaction.getReceiverAccountNumber());
        response.setAmount(transaction.getAmount());
        response.setType(transaction.getType());
        response.setStatus(transaction.getStatus());
        response.setDescription(transaction.getDescription());
        response.setReferenceNumber(transaction.getReferenceNumber());
        response.setFailureReason(transaction.getFailureReason());
        response.setCreatedAt(transaction.getCreatedAt());
        response.setCompletedAt(transaction.getCompletedAt());
        return response;
    }
}
