package com.banking.frauddetectionservice.service;

import com.banking.frauddetectionservice.client.ResilientAccountClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FraudDetectionServiceTest {

    @Mock
    private ResilientAccountClient accountServiceClient;
    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;
    @Mock
    private RedisTemplate<String, String> redisTemplate;
    @Mock
    private ZSetOperations<String, String> zSetOperations;
    @Mock
    private ValueOperations<String, String> valueOperations;

    private FraudDetectionService fraudDetectionService;

    @BeforeEach
    void setUp() {
        fraudDetectionService = new FraudDetectionService(accountServiceClient, kafkaTemplate, redisTemplate);
        ReflectionTestUtils.setField(fraudDetectionService, "maxTransactionsPerMinute", 5);
        ReflectionTestUtils.setField(fraudDetectionService, "suspiciousAmountMultiplier", 3.0);
        ReflectionTestUtils.setField(fraudDetectionService, "maxBalancePercentage", 0.90);

        when(redisTemplate.opsForZSet()).thenReturn(zSetOperations);
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void slidingWindowVelocityExceededFlagsTransaction() {
        when(zSetOperations.zCard("fraud:velocity:111111111111")).thenReturn(6L);

        fraudDetectionService.checkTransaction(Map.of(
                "transactionId", "tx-vel-1",
                "senderAccountNumber", "111111111111",
                "amount", new BigDecimal("100.00"),
                "senderBalanceBeforeDebit", new BigDecimal("10000.00")
        ));

        verify(kafkaTemplate).send(eq("verification.required"), eq("tx-vel-1"), any());
        verify(accountServiceClient, never()).getBalance(any());
    }

    @Test
    void preDebitBalanceCheckFlagsOnlyWhenExceeding90Percent() {
        when(zSetOperations.zCard("fraud:velocity:111111111111")).thenReturn(1L);
        when(valueOperations.get("fraud:avg_sum:111111111111")).thenReturn(null);

        // 8,000 out of 10,000 pre-debit = 80% -> CLEAN (even though post-debit balance is 2,000!)
        fraudDetectionService.checkTransaction(Map.of(
                "transactionId", "tx-clean-1",
                "senderAccountNumber", "111111111111",
                "amount", new BigDecimal("8000.00"),
                "senderBalanceBeforeDebit", new BigDecimal("10000.00")
        ));

        verify(kafkaTemplate).send(eq("fraud.check.clean"), eq("tx-clean-1"), any());

        // 9,500 out of 10,000 pre-debit = 95% -> FLAGGED
        when(valueOperations.get("fraud:avg_sum:111111111111")).thenReturn("8000.00");
        when(valueOperations.get("fraud:avg_count:111111111111")).thenReturn("1");

        fraudDetectionService.checkTransaction(Map.of(
                "transactionId", "tx-drain-1",
                "senderAccountNumber", "111111111111",
                "amount", new BigDecimal("9500.00"),
                "senderBalanceBeforeDebit", new BigDecimal("10000.00")
        ));

        verify(kafkaTemplate).send(eq("verification.required"), eq("tx-drain-1"), any());
    }

    @Test
    void anomalousAmountFlagsWithoutPoisoningBaseline() {
        when(zSetOperations.zCard("fraud:velocity:111111111111")).thenReturn(1L);
        // True historical average = 2000 / 4 = 500 -> threshold = 1500
        when(valueOperations.get("fraud:avg_sum:111111111111")).thenReturn("2000.00");
        when(valueOperations.get("fraud:avg_count:111111111111")).thenReturn("4");

        fraudDetectionService.checkTransaction(Map.of(
                "transactionId", "tx-anom-1",
                "senderAccountNumber", "111111111111",
                "amount", new BigDecimal("2000.00"),
                "senderBalanceBeforeDebit", new BigDecimal("50000.00")
        ));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("verification.required"), eq("tx-anom-1"), captor.capture());
        assertThat(captor.getValue().get("eventId")).isNotNull();
        // Baseline must NOT be updated on suspicious transactions
        verify(valueOperations, never()).set(eq("fraud:avg_sum:111111111111"), anyString());
    }
}
