package com.banking.paymentservice.controller;

import com.banking.paymentservice.client.AccountServiceClient;
import com.banking.paymentservice.dto.AccountOwnerResponse;
import com.banking.paymentservice.dto.CreatePaymentRequest;
import com.banking.paymentservice.model.Payment;
import com.banking.paymentservice.model.PaymentStatus;
import com.banking.paymentservice.repository.IdempotencyRepository;
import com.banking.paymentservice.repository.OutboxEventRepository;
import com.banking.paymentservice.repository.PaymentRepository;
import com.banking.paymentservice.service.RazorpaySignatureVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PaymentWebhookWebTest {

    private static final String WEBHOOK_SECRET = "test_webhook_secret_123";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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
                .thenReturn(new AccountOwnerResponse("111111111111", "user-1", "ACTIVE"));
    }

    @Test
    void missingIdempotencyKeyReturns400BadRequest() throws Exception {
        CreatePaymentRequest req = new CreatePaymentRequest();
        req.setAccountNumber("111111111111");
        req.setAmount(new BigDecimal("100.00"));
        req.setDescription("Deposit");

        mockMvc.perform(post("/api/v1/payments/create-order")
                        .header("X-User-Id", "user-1")
                        .header("X-User-Role", "ROLE_USER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Missing Required Header"));
    }

    @Test
    void webhookEndpointEnforcesHmacSignatureOverHttp() throws Exception {
        Payment payment = new Payment();
        payment.setRazorpayOrderId("order_http_123");
        payment.setAccountNumber("111111111111");
        payment.setAmount(new BigDecimal("750.00"));
        payment.setCurrency("INR");
        payment.setStatus(PaymentStatus.CREATED);
        paymentRepository.save(payment);

        String rawJson = "{\"event\":\"payment.captured\",\"payload\":{\"payment\":{\"entity\":{\"id\":\"pay_http_999\",\"order_id\":\"order_http_123\"}}}}";

        // Invalid signature -> 401
        mockMvc.perform(post("/api/v1/payments/webhook")
                        .header("X-Razorpay-Signature", "invalid-sig")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawJson))
                .andExpect(status().isUnauthorized());

        // Valid signature -> 200
        String validSig = RazorpaySignatureVerifier.computeHmacSha256Hex(rawJson, WEBHOOK_SECRET);
        mockMvc.perform(post("/api/v1/payments/webhook")
                        .header("X-Razorpay-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawJson))
                .andExpect(status().isOk());

        assertThat(paymentRepository.findByRazorpayOrderId("order_http_123").orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.COMPLETED);
    }
}
