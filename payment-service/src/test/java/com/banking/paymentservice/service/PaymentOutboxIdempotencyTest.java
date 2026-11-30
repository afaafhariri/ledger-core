package com.banking.paymentservice.service;

import com.banking.paymentservice.client.AccountServiceClient;
import com.banking.paymentservice.model.OutboxEvent;
import com.banking.paymentservice.model.OutboxStatus;
import com.banking.paymentservice.model.Payment;
import com.banking.paymentservice.model.PaymentStatus;
import com.banking.paymentservice.repository.OutboxEventRepository;
import com.banking.paymentservice.repository.PaymentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class PaymentOutboxIdempotencyTest {

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @MockBean
    private AccountServiceClient accountServiceClient;

    @MockBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @BeforeEach
    void setUp() {
        outboxEventRepository.deleteAll();
        paymentRepository.deleteAll();
    }

    @Test
    void paymentCapturedWebhookEnqueuesOutboxOnceAndIgnoresDuplicate() {
        Payment payment = new Payment();
        payment.setRazorpayOrderId("order_test_123");
        payment.setAccountNumber("111111111111");
        payment.setAmount(new BigDecimal("2500.00"));
        payment.setCurrency("INR");
        payment.setStatus(PaymentStatus.CREATED);
        payment.setDescription("Wallet top-up");
        paymentRepository.save(payment);

        Map<String, Object> webhookPayload = Map.of(
                "event", "payment.captured",
                "payload", Map.of(
                        "payment", Map.of(
                                "entity", Map.of(
                                        "id", "pay_test_999",
                                        "order_id", "order_test_123"
                                )
                        )
                )
        );

        paymentService.handleWebhook(webhookPayload);
        paymentService.handleWebhook(webhookPayload); // Duplicate delivery

        Payment updated = paymentRepository.findByRazorpayOrderId("order_test_123").orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(updated.getRazorpayPaymentId()).isEqualTo("pay_test_999");

        List<OutboxEvent> outbox = outboxEventRepository.findAll();
        assertThat(outbox).hasSize(1);
        assertThat(outbox.get(0).getTopic()).isEqualTo("payment.completed");
        assertThat(outbox.get(0).getStatus()).isEqualTo(OutboxStatus.PENDING);

        when(kafkaTemplate.send(eq("payment.completed"), eq(updated.getId()), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThat(outboxRelay.relayPendingEvents()).isEqualTo(1);
        assertThat(outboxEventRepository.findAll().get(0).getStatus()).isEqualTo(OutboxStatus.PUBLISHED);
    }
}
