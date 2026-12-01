package com.banking.paymentservice.service;

import com.banking.paymentservice.client.ResilientAccountClient;
import com.banking.paymentservice.dto.AccountOwnerResponse;
import com.banking.paymentservice.dto.CreatePaymentRequest;
import com.banking.paymentservice.dto.PaymentOrderResponse;
import com.banking.paymentservice.dto.PaymentResponse;
import com.banking.paymentservice.exception.GlobalExceptionHandler.ForbiddenException;
import com.banking.paymentservice.exception.GlobalExceptionHandler.ResourceNotFoundException;
import com.banking.paymentservice.model.Payment;
import com.banking.paymentservice.model.PaymentStatus;
import com.banking.paymentservice.repository.PaymentRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.razorpay.Order;
import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final OutboxService outboxService;
    private final IdempotencyService idempotencyService;
    private final ResilientAccountClient accountServiceClient;
    private final RazorpaySignatureVerifier signatureVerifier;
    private final ObjectMapper objectMapper;

    @Value("${razorpay.key-id}")
    private String keyId;

    @Value("${razorpay.key-secret}")
    private String keySecret;

    @Value("${razorpay.mock-enabled:false}")
    private boolean mockEnabled;

    private static final String PAYMENT_COMPLETED_TOPIC = "payment.completed";
    private static final String PAYMENT_FAILED_TOPIC = "payment.failed";

    @Transactional
    public PaymentOrderResponse createPaymentOrder(
            CreatePaymentRequest request,
            String idempotencyKey,
            String userId,
            String userRole) throws RazorpayException {

        verifyAccountOwnership(request.getAccountNumber(), userId, userRole);

        String requestHash = idempotencyService.computeHash(String.join("|",
                userId != null ? userId : "",
                request.getAccountNumber(),
                request.getAmount().stripTrailingZeros().toPlainString(),
                request.getDescription() != null ? request.getDescription() : ""
        ));

        Optional<PaymentOrderResponse> cached = idempotencyService.findExistingResponse(
                idempotencyKey, requestHash, PaymentOrderResponse.class);
        if (cached.isPresent()) {
            log.info("Idempotent replay for payment order key={}", idempotencyKey);
            return cached.get();
        }

        log.info("Creating payment order for account: {} amount: {} key: {} (mock={})",
                request.getAccountNumber(), request.getAmount(), idempotencyKey, mockEnabled);

        String orderId = createGatewayOrderId(request.getAmount());
        log.info("Razorpay order created: {}", orderId);

        Payment payment = new Payment();
        payment.setRazorpayOrderId(orderId);
        payment.setAccountNumber(request.getAccountNumber());
        payment.setAmount(request.getAmount());
        payment.setCurrency("INR");
        payment.setStatus(PaymentStatus.CREATED);
        payment.setDescription(request.getDescription());

        Payment saved = paymentRepository.save(payment);

        PaymentOrderResponse response = new PaymentOrderResponse(
                saved.getId(),
                orderId,
                request.getAmount(),
                "INR",
                keyId,
                "CREATED"
        );
        idempotencyService.saveResponse(idempotencyKey, userId, requestHash, response, HttpStatus.CREATED.value());
        return response;
    }

    public PaymentResponse getPayment(String paymentId, String userId, String userRole) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));
        verifyAccountOwnership(payment.getAccountNumber(), userId, userRole);
        return mapToResponse(payment);
    }

    public List<PaymentResponse> getPaymentsForAccount(String accountNumber, String userId, String userRole) {
        verifyAccountOwnership(accountNumber, userId, userRole);
        return paymentRepository.findByAccountNumberOrderByCreatedAtDesc(accountNumber)
                .stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    @Transactional
    public void handleSignedWebhook(String rawPayload, String signature) {
        signatureVerifier.verifyOrThrow(rawPayload, signature);
        try {
            Map<String, Object> payload = objectMapper.readValue(rawPayload, new TypeReference<>() {});
            handleWebhook(payload);
        } catch (ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Malformed Razorpay webhook JSON payload", e);
        }
    }

    @Transactional
    public void handleWebhook(Map<String, Object> payload) {
        log.info("Processing verified Razorpay webhook: {}", payload.get("event"));

        String event = (String) payload.get("event");

        if ("payment.captured".equals(event)) {
            handlePaymentSuccess(payload);
        } else if ("payment.failed".equals(event)) {
            handlePaymentFailure(payload);
        }
    }

    private String createGatewayOrderId(BigDecimal amount) throws RazorpayException {
        if (mockEnabled) {
            return "order_mock_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        }

        RazorpayClient razorpay = new RazorpayClient(keyId, keySecret);

        int amountInPaise = amount
                .multiply(BigDecimal.valueOf(100))
                .intValue();

        JSONObject orderRequest = new JSONObject();
        orderRequest.put("amount", amountInPaise);
        orderRequest.put("currency", "INR");
        orderRequest.put("receipt", "rcpt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 30));

        Order razorpayOrder = razorpay.orders.create(orderRequest);
        return razorpayOrder.get("id").toString();
    }

    private void handlePaymentSuccess(Map<String, Object> payload) {
        Map<String, Object> paymentData = extractPaymentData(payload);
        String orderId = (String) paymentData.get("order_id");
        String razorpayPaymentId = (String) paymentData.get("id");

        Payment payment = paymentRepository.findByRazorpayOrderIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found for order: " + orderId));

        if (payment.getStatus() == PaymentStatus.COMPLETED
                || (razorpayPaymentId != null && paymentRepository.existsByRazorpayPaymentId(razorpayPaymentId))) {
            log.info("Ignoring duplicate payment.captured webhook for order={} rzpPayId={}", orderId, razorpayPaymentId);
            return;
        }

        payment.setRazorpayPaymentId(razorpayPaymentId);
        payment.setStatus(PaymentStatus.COMPLETED);
        paymentRepository.save(payment);

        Map<String, Object> event = new HashMap<>();
        event.put("paymentId", payment.getId());
        event.put("accountNumber", payment.getAccountNumber());
        event.put("amount", payment.getAmount());
        event.put("razorpayPaymentId", razorpayPaymentId);
        event.put("description", payment.getDescription());

        outboxService.enqueue("PAYMENT", payment.getId(), PAYMENT_COMPLETED_TOPIC, payment.getId(), event);
        log.info("Payment completed & enqueued in outbox: {}", payment.getId());
    }

    private void handlePaymentFailure(Map<String, Object> payload) {
        Map<String, Object> paymentData = extractPaymentData(payload);
        String orderId = (String) paymentData.get("order_id");

        Payment payment = paymentRepository.findByRazorpayOrderIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found for order: " + orderId));

        if (payment.getStatus() == PaymentStatus.FAILED || payment.getStatus() == PaymentStatus.COMPLETED) {
            log.info("Ignoring duplicate payment.failed webhook for order: {}", orderId);
            return;
        }

        payment.setStatus(PaymentStatus.FAILED);
        payment.setFailureReason("Payment failed via Razorpay");
        paymentRepository.save(payment);

        Map<String, Object> event = new HashMap<>();
        event.put("paymentId", payment.getId());
        event.put("accountNumber", payment.getAccountNumber());
        event.put("amount", payment.getAmount());
        event.put("reason", "Payment failed via Razorpay");

        outboxService.enqueue("PAYMENT", payment.getId(), PAYMENT_FAILED_TOPIC, payment.getId(), event);
        log.warn("Payment failed & enqueued in outbox: {}", payment.getId());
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractPaymentData(Map<String, Object> payload) {
        Map<String, Object> entity = (Map<String, Object>) payload.get("payload");
        Map<String, Object> paymentWrapper = (Map<String, Object>) entity.get("payment");
        return (Map<String, Object>) paymentWrapper.get("entity");
    }

    private PaymentResponse mapToResponse(Payment payment) {
        return PaymentResponse.builder()
                .id(payment.getId())
                .razorpayOrderId(payment.getRazorpayOrderId())
                .razorpayPaymentId(payment.getRazorpayPaymentId())
                .accountNumber(payment.getAccountNumber())
                .amount(payment.getAmount())
                .currency(payment.getCurrency())
                .status(payment.getStatus())
                .description(payment.getDescription())
                .failureReason(payment.getFailureReason())
                .createdAt(payment.getCreatedAt())
                .updatedAt(payment.getUpdatedAt())
                .build();
    }
}
