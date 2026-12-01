package com.banking.paymentservice.service;

import com.banking.paymentservice.client.AccountServiceClient;
import com.banking.paymentservice.dto.AccountOwnerResponse;
import com.banking.paymentservice.dto.CreatePaymentRequest;
import com.banking.paymentservice.dto.PaymentOrderResponse;
import com.banking.paymentservice.dto.PaymentResponse;
import com.banking.paymentservice.exception.GlobalExceptionHandler.ConflictException;
import com.banking.paymentservice.exception.GlobalExceptionHandler.ForbiddenException;
import com.banking.paymentservice.exception.GlobalExceptionHandler.UnauthorizedException;
import com.banking.paymentservice.model.Payment;
import com.banking.paymentservice.model.PaymentStatus;
import com.banking.paymentservice.repository.IdempotencyRepository;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class RazorpayWebhookSecurityTest {

    private static final String WEBHOOK_SECRET = "test_webhook_secret_123";

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private IdempotencyRepository idempotencyRepository;

    @MockBean
    private AccountServiceClient accountServiceClient;

    @MockBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @BeforeEach
    void setUp() {
        idempotencyRepository.deleteAll();
        outboxEventRepository.deleteAll();
        paymentRepository.deleteAll();
        when(accountServiceClient.getAccountOwner("111111111111"))
                .thenReturn(new AccountOwnerResponse("111111111111", "user-owner", "ACTIVE"));
    }

    @Test
    void validHmacSignatureProcessesWebhookAndInvalidSignatureRejected() throws Exception {
        CreatePaymentRequest req = new CreatePaymentRequest();
        req.setAccountNumber("111111111111");
        req.setAmount(new BigDecimal("1500.00"));
        req.setDescription("Wallet deposit");

        PaymentOrderResponse order = paymentService.createPaymentOrder(req, "pay-idem-1", "user-owner", "ROLE_USER");
        String rawPayload = String.format(
                "{\"event\":\"payment.captured\",\"payload\":{\"payment\":{\"entity\":{\"id\":\"pay_rzp_001\",\"order_id\":\"%s\"}}}}",
                order.getRazorpayOrderId()
        );

        // Missing signature -> 401
        assertThatThrownBy(() -> paymentService.handleSignedWebhook(rawPayload, null))
                .isInstanceOf(UnauthorizedException.class);

        // Tampered signature -> 401
        assertThatThrownBy(() -> paymentService.handleSignedWebhook(rawPayload, "deadbeef"))
                .isInstanceOf(UnauthorizedException.class);

        assertThat(outboxEventRepository.count()).isZero();
        assertThat(paymentRepository.findById(order.getPaymentId()).orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.CREATED);

        // Valid HMAC-SHA256 signature -> succeeds & enqueues payment.completed
        String validSig = RazorpaySignatureVerifier.computeHmacSha256Hex(rawPayload, WEBHOOK_SECRET);
        paymentService.handleSignedWebhook(rawPayload, validSig);
        paymentService.handleSignedWebhook(rawPayload, validSig); // Idempotent replay

        Payment updated = paymentRepository.findById(order.getPaymentId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(updated.getRazorpayPaymentId()).isEqualTo("pay_rzp_001");
        assertThat(outboxEventRepository.count()).isEqualTo(1);
    }

    @Test
    void createOrderIdempotencyAndOwnershipChecksWork() throws Exception {
        CreatePaymentRequest req = new CreatePaymentRequest();
        req.setAccountNumber("111111111111");
        req.setAmount(new BigDecimal("500.00"));
        req.setDescription("Top-up");

        // Non-owner blocked with 403
        assertThatThrownBy(() -> paymentService.createPaymentOrder(req, "pay-idem-2", "other-user", "ROLE_USER"))
                .isInstanceOf(ForbiddenException.class);

        // Owner creates order & replays same idempotency key
        PaymentOrderResponse first = paymentService.createPaymentOrder(req, "pay-idem-2", "user-owner", "ROLE_USER");
        PaymentOrderResponse replay = paymentService.createPaymentOrder(req, "pay-idem-2", "user-owner", "ROLE_USER");
        assertThat(replay.getPaymentId()).isEqualTo(first.getPaymentId());
        assertThat(paymentRepository.count()).isEqualTo(1);

        // Different amount with same idempotency key -> 409 Conflict
        CreatePaymentRequest tampered = new CreatePaymentRequest();
        tampered.setAccountNumber("111111111111");
        tampered.setAmount(new BigDecimal("999.00"));
        assertThatThrownBy(() -> paymentService.createPaymentOrder(tampered, "pay-idem-2", "user-owner", "ROLE_USER"))
                .isInstanceOf(ConflictException.class);

        // Query endpoints enforce ownership
        List<PaymentResponse> list = paymentService.getPaymentsForAccount("111111111111", "user-owner", "ROLE_USER");
        assertThat(list).hasSize(1);
        assertThat(paymentService.getPayment(first.getPaymentId(), "user-owner", "ROLE_USER").getRazorpayOrderId())
                .isEqualTo(first.getRazorpayOrderId());

        assertThatThrownBy(() -> paymentService.getPayment(first.getPaymentId(), "other-user", "ROLE_USER"))
                .isInstanceOf(ForbiddenException.class);
    }
}
