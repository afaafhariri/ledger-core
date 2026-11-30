package com.banking.transactionservice.service;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.dto.AccountOwnerResponse;
import com.banking.transactionservice.dto.BalanceChangeResponse;
import com.banking.transactionservice.dto.TransactionResponse;
import com.banking.transactionservice.dto.TransferRequest;
import com.banking.transactionservice.exception.GlobalExceptionHandler.BusinessValidationException;
import com.banking.transactionservice.exception.GlobalExceptionHandler.ConflictException;
import com.banking.transactionservice.model.OutboxEvent;
import com.banking.transactionservice.model.Transaction;
import com.banking.transactionservice.model.TransactionStatus;
import com.banking.transactionservice.repository.IdempotencyRepository;
import com.banking.transactionservice.repository.OutboxEventRepository;
import com.banking.transactionservice.repository.ProcessedEventRepository;
import com.banking.transactionservice.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
class SagaOtpHardeningTest {

    @Autowired
    private TransactionService transactionService;

    @Autowired
    private TransactionEventConsumer eventConsumer;

    @Autowired
    private OtpTimeoutSweeper otpTimeoutSweeper;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private IdempotencyRepository idempotencyRepository;

    @Autowired
    private ProcessedEventRepository processedEventRepository;

    @MockBean
    private AccountServiceClient accountServiceClient;

    @MockBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @MockBean(name = "redisTemplate")
    private RedisTemplate<String, String> redisTemplate;

    @MockBean
    private ValueOperations<String, String> valueOperations;

    @BeforeEach
    void setUp() {
        processedEventRepository.deleteAll();
        idempotencyRepository.deleteAll();
        outboxEventRepository.deleteAll();
        transactionRepository.deleteAll();
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(accountServiceClient.getAccountOwner("111111111111"))
                .thenReturn(new AccountOwnerResponse("111111111111", "user-1", "ACTIVE"));
    }

    private TransactionResponse createPendingVerificationTx(String idemKey, String expectedOtp) {
        when(accountServiceClient.deductBalance(eq("111111111111"), any(), eq(idemKey), eq("TRANSFER"), any()))
                .thenReturn(new BalanceChangeResponse(
                        "111111111111", idemKey, new BigDecimal("9500.00"),
                        new BigDecimal("10000.00"), new BigDecimal("500.00"), false));

        TransferRequest req = new TransferRequest();
        req.setSenderAccountNumber("111111111111");
        req.setReceiverAccountNumber("222222222222");
        req.setAmount(new BigDecimal("9500.00"));
        req.setDescription("High value transfer");

        TransactionResponse tx = transactionService.transfer(req, idemKey, "user-1", "ROLE_USER");

        eventConsumer.consumeVerificationRequired(Map.of(
                "eventId", "evt-verify-" + idemKey,
                "transactionId", tx.getId(),
                "accountNumber", "111111111111",
                "amount", new BigDecimal("9500.00"),
                "reason", "Exceeds 90% balance"
        ));

        when(valueOperations.get(TransactionService.OTP_KEY_PREFIX + tx.getId())).thenReturn(expectedOtp);
        return tx;
    }

    @Test
    void wrongOtpAllowsThreeAttemptsThenBlocksAndRefunds() {
        TransactionResponse tx = createPendingVerificationTx("otp-key-1", "654321");

        // Attempt 1 fails with remaining attempts = 2
        assertThatThrownBy(() -> transactionService.verifyOTP(tx.getId(), "000001", "user-1", "ROLE_USER"))
                .isInstanceOf(BusinessValidationException.class)
                .hasMessageContaining("Remaining attempts: 2");
        assertThat(transactionRepository.findById(tx.getId()).orElseThrow().getOtpAttempts()).isEqualTo(1);

        // Attempt 2 fails with remaining attempts = 1
        assertThatThrownBy(() -> transactionService.verifyOTP(tx.getId(), "000002", "user-1", "ROLE_USER"))
                .isInstanceOf(BusinessValidationException.class)
                .hasMessageContaining("Remaining attempts: 1");
        assertThat(transactionRepository.findById(tx.getId()).orElseThrow().getOtpAttempts()).isEqualTo(2);

        // Attempt 3 triggers account block + SAGA compensation refund
        TransactionResponse result = transactionService.verifyOTP(tx.getId(), "000003", "user-1", "ROLE_USER");
        assertThat(result.getStatus()).isEqualTo(TransactionStatus.REFUNDED);

        verify(accountServiceClient, times(1)).creditBalance(
                eq("111111111111"), eq(new BigDecimal("9500.00")), eq(tx.getId()), eq("SAGA_REFUND"), anyString());

        List<String> topics = outboxEventRepository.findAll().stream().map(OutboxEvent::getTopic).toList();
        assertThat(topics).contains("fraud.detected", "transaction.refunded");

        // Subsequent verify attempt is rejected by state guard (409 Conflict)
        assertThatThrownBy(() -> transactionService.verifyOTP(tx.getId(), "654321", "user-1", "ROLE_USER"))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void validOtpCompletesTransactionAndPreventsReentry() {
        TransactionResponse tx = createPendingVerificationTx("otp-key-2", "123456");

        TransactionResponse completed = transactionService.verifyOTP(tx.getId(), "123456", "user-1", "ROLE_USER");
        assertThat(completed.getStatus()).isEqualTo(TransactionStatus.COMPLETED);

        List<String> topics = outboxEventRepository.findAll().stream().map(OutboxEvent::getTopic).toList();
        assertThat(topics).contains("transaction.completed");

        // Re-verifying a completed transaction throws ConflictException (no double credit/refund!)
        assertThatThrownBy(() -> transactionService.verifyOTP(tx.getId(), "123456", "user-1", "ROLE_USER"))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void expiredOtpSweeperAutoCompensatesPendingTransactions() {
        TransactionResponse tx = createPendingVerificationTx("otp-key-3", "777777");

        // Simulate OTP expiry in the past
        Transaction entity = transactionRepository.findById(tx.getId()).orElseThrow();
        entity.setOtpExpiresAt(LocalDateTime.now().minusMinutes(2));
        transactionRepository.save(entity);

        int swept = otpTimeoutSweeper.sweepExpiredPendingTransactions();
        assertThat(swept).isEqualTo(1);

        Transaction updated = transactionRepository.findById(tx.getId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(TransactionStatus.REFUNDED);
        verify(accountServiceClient, times(1)).creditBalance(
                eq("111111111111"), eq(new BigDecimal("9500.00")), eq(tx.getId()), eq("SAGA_REFUND"), anyString());
    }
}
