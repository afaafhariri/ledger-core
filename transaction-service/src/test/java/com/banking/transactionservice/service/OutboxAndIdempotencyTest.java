package com.banking.transactionservice.service;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.dto.AccountOwnerResponse;
import com.banking.transactionservice.dto.BalanceChangeResponse;
import com.banking.transactionservice.dto.TransactionResponse;
import com.banking.transactionservice.dto.TransferRequest;
import com.banking.transactionservice.exception.GlobalExceptionHandler.ConflictException;
import com.banking.transactionservice.model.OutboxEvent;
import com.banking.transactionservice.model.OutboxStatus;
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
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
class OutboxAndIdempotencyTest {

    @Autowired
    private TransactionService transactionService;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private TransactionEventConsumer eventConsumer;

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

    @BeforeEach
    void setUp() {
        processedEventRepository.deleteAll();
        idempotencyRepository.deleteAll();
        outboxEventRepository.deleteAll();
        transactionRepository.deleteAll();
    }

    @Test
    void transferEnqueuesOutboxEventAndIdempotentlyReplaysDuplicateKey() {
        when(accountServiceClient.getAccountOwner("111111111111"))
                .thenReturn(new AccountOwnerResponse("111111111111", "user-1", "ACTIVE"));
        when(accountServiceClient.deductBalance(eq("111111111111"), any(), eq("idem-key-1"), eq("TRANSFER"), any()))
                .thenReturn(new BalanceChangeResponse(
                        "111111111111", "idem-key-1", new BigDecimal("500.00"),
                        new BigDecimal("10000.00"), new BigDecimal("9500.00"), false));

        TransferRequest req = new TransferRequest();
        req.setSenderAccountNumber("111111111111");
        req.setReceiverAccountNumber("222222222222");
        req.setAmount(new BigDecimal("500.00"));
        req.setDescription("Rent split");

        TransactionResponse first = transactionService.transfer(req, "idem-key-1", "user-1", "ROLE_USER");
        TransactionResponse replay = transactionService.transfer(req, "idem-key-1", "user-1", "ROLE_USER");

        assertThat(replay.getId()).isEqualTo(first.getId());
        assertThat(transactionRepository.count()).isEqualTo(1);
        verify(accountServiceClient, times(1)).deductBalance(any(), any(), any(), any(), any());

        List<OutboxEvent> outbox = outboxEventRepository.findAll();
        assertThat(outbox).hasSize(1);
        assertThat(outbox.get(0).getTopic()).isEqualTo("transaction.initiated");
        assertThat(outbox.get(0).getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(outbox.get(0).getPayload()).contains("\"senderBalanceBeforeDebit\":10000.00");

        // Relay publishes pending outbox event to Kafka
        CompletableFuture<SendResult<String, Object>> okFuture = CompletableFuture.completedFuture(null);
        when(kafkaTemplate.send(eq("transaction.initiated"), eq(first.getId()), any())).thenReturn(okFuture);

        int published = outboxRelay.relayPendingEvents();
        assertThat(published).isEqualTo(1);
        assertThat(outboxEventRepository.findById(outbox.get(0).getId()).orElseThrow().getStatus())
                .isEqualTo(OutboxStatus.PUBLISHED);
    }

    @Test
    void sameIdempotencyKeyWithDifferentPayloadThrowsConflict() {
        when(accountServiceClient.getAccountOwner("111111111111"))
                .thenReturn(new AccountOwnerResponse("111111111111", "user-1", "ACTIVE"));
        when(accountServiceClient.deductBalance(any(), any(), any(), any(), any()))
                .thenReturn(new BalanceChangeResponse(
                        "111111111111", "idem-key-2", new BigDecimal("500.00"),
                        new BigDecimal("10000.00"), new BigDecimal("9500.00"), false));

        TransferRequest req1 = new TransferRequest();
        req1.setSenderAccountNumber("111111111111");
        req1.setReceiverAccountNumber("222222222222");
        req1.setAmount(new BigDecimal("500.00"));
        transactionService.transfer(req1, "idem-key-2", "user-1", "ROLE_USER");

        TransferRequest req2 = new TransferRequest();
        req2.setSenderAccountNumber("111111111111");
        req2.setReceiverAccountNumber("222222222222");
        req2.setAmount(new BigDecimal("999.00"));

        assertThatThrownBy(() -> transactionService.transfer(req2, "idem-key-2", "user-1", "ROLE_USER"))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void duplicateFraudCleanEventIsDeduplicated() {
        when(accountServiceClient.getAccountOwner("111111111111"))
                .thenReturn(new AccountOwnerResponse("111111111111", "user-1", "ACTIVE"));
        when(accountServiceClient.deductBalance(any(), any(), any(), any(), any()))
                .thenReturn(new BalanceChangeResponse(
                        "111111111111", "idem-key-3", new BigDecimal("200.00"),
                        new BigDecimal("5000.00"), new BigDecimal("4800.00"), false));

        TransferRequest req = new TransferRequest();
        req.setSenderAccountNumber("111111111111");
        req.setReceiverAccountNumber("222222222222");
        req.setAmount(new BigDecimal("200.00"));
        TransactionResponse tx = transactionService.transfer(req, "idem-key-3", "user-1", "ROLE_USER");

        Map<String, Object> cleanEvent = Map.of("eventId", "evt-clean-1", "transactionId", tx.getId());
        eventConsumer.consumeFraudCheckCleanResult(cleanEvent);
        eventConsumer.consumeFraudCheckCleanResult(cleanEvent);

        // Only 2 outbox events total: 1 initiated + 1 completed (not 2 completed!)
        assertThat(outboxEventRepository.count()).isEqualTo(2);
        assertThat(processedEventRepository.existsById("evt-clean-1")).isTrue();
    }
}
