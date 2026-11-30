package com.banking.transactionservice.service;

import com.banking.transactionservice.model.ProcessedEvent;
import com.banking.transactionservice.model.Transaction;
import com.banking.transactionservice.model.TransactionStatus;
import com.banking.transactionservice.repository.ProcessedEventRepository;
import com.banking.transactionservice.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
@RequiredArgsConstructor
public class TransactionEventConsumer {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final long OTP_EXPIRY_MINUTES = 5;
    private static final String TRANSACTION_OTP_GENERATED_TOPIC = "transaction.otp.generated";

    private final TransactionRepository transactionRepository;
    private final ProcessedEventRepository processedEventRepository;
    private final RedisTemplate<String, String> redisTemplate;
    private final TransactionService transactionService;
    private final OutboxService outboxService;

    @KafkaListener(topics = "verification.required")
    @Transactional
    public void consumeVerificationRequired(@Payload Map<String, Object> payload) {
        String transactionId = (String) payload.get("transactionId");
        String eventId = extractEventId(payload, "verification.required", transactionId);

        if (processedEventRepository.existsById(eventId)) {
            log.info("Skipping duplicate verification.required event: {}", eventId);
            return;
        }

        String accountNumber = (String) payload.get("accountNumber");
        String reason = (String) payload.get("reason");

        log.info("Verification required - transaction: {} reason: {}", transactionId, reason);

        Transaction transaction = transactionRepository.findByIdForUpdate(transactionId)
                .orElseThrow(() -> new RuntimeException("Transaction not found " + transactionId));

        if (transaction.getStatus() != TransactionStatus.PROCESSING) {
            log.warn("Transaction {} not PROCESSING - skipping", transactionId);
            processedEventRepository.save(new ProcessedEvent(eventId, "verification.required", LocalDateTime.now()));
            return;
        }

        String otp = String.format("%06d", 100000 + SECURE_RANDOM.nextInt(900000));
        String otpKey = TransactionService.OTP_KEY_PREFIX + transactionId;
        redisTemplate.opsForValue().set(otpKey, otp, OTP_EXPIRY_MINUTES, TimeUnit.MINUTES);

        transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
        transaction.setOtpExpiresAt(LocalDateTime.now().plusMinutes(OTP_EXPIRY_MINUTES));
        transaction.setOtpAttempts(0);
        transactionRepository.save(transaction);

        Map<String, Object> otpEvent = new HashMap<>();
        otpEvent.put("transactionId", transactionId);
        otpEvent.put("accountNumber", accountNumber);
        otpEvent.put("reason", reason);
        otpEvent.put("otp", otp);
        otpEvent.put("amount", payload.get("amount"));

        outboxService.enqueue("TRANSACTION", transactionId, TRANSACTION_OTP_GENERATED_TOPIC, transactionId, otpEvent);
        processedEventRepository.save(new ProcessedEvent(eventId, "verification.required", LocalDateTime.now()));

        log.info("Secure OTP generated and enqueued in outbox for transaction: {} expires in {} min",
                transactionId, OTP_EXPIRY_MINUTES);
    }

    @KafkaListener(topics = "fraud.check.clean")
    @Transactional
    public void consumeFraudCheckCleanResult(@Payload Map<String, Object> payload) {
        String transactionId = (String) payload.get("transactionId");
        String eventId = extractEventId(payload, "fraud.check.clean", transactionId);

        if (processedEventRepository.existsById(eventId)) {
            log.info("Skipping duplicate fraud.check.clean event: {}", eventId);
            return;
        }

        transactionService.processCleanResult(transactionId);
        processedEventRepository.save(new ProcessedEvent(eventId, "fraud.check.clean", LocalDateTime.now()));
    }

    private String extractEventId(Map<String, Object> payload, String topic, String fallbackId) {
        Object id = payload.get("eventId");
        if (id != null && !id.toString().isBlank()) {
            return id.toString();
        }
        return topic + ":" + fallbackId;
    }
}
