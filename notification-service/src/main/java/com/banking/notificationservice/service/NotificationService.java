package com.banking.notificationservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
@Slf4j
public class NotificationService {

    private final Set<String> processedEventIds = ConcurrentHashMap.newKeySet();

    @KafkaListener(topics = "transaction.completed")
    public void consumeTransactionCompleted(@Payload Map<String, Object> payload) {
        if (isDuplicate(payload, "transaction.completed")) {
            return;
        }
        String senderAccount = requireString(payload, "senderAccountNumber");
        String receiverAccount = requireString(payload, "receiverAccountNumber");
        String amount = requireString(payload, "amount");

        sendAlert(senderAccount, "DEBIT ALERT",
                String.format("₹%s debited from account %s", amount, senderAccount));
        sendAlert(receiverAccount, "CREDIT ALERT",
                String.format("₹%s credited to account %s", amount, receiverAccount));
    }

    @KafkaListener(topics = "fraud.detected")
    public void consumeFraudDetected(@Payload Map<String, Object> payload) {
        if (isDuplicate(payload, "fraud.detected")) {
            return;
        }
        String accountNumber = requireString(payload, "accountNumber");
        String reason = requireString(payload, "reason");

        sendAlert(accountNumber,
                "ACCOUNT BLOCKED",
                String.format("Your account %s has been blocked. Reason: %s. Please contact your bank immediately.",
                        accountNumber, reason));
    }

    @KafkaListener(topics = "transaction.otp.generated")
    public void consumeOtpGenerated(@Payload Map<String, Object> payload) {
        if (isDuplicate(payload, "transaction.otp.generated")) {
            return;
        }
        String accountNumber = requireString(payload, "accountNumber");
        String otp = requireString(payload, "otp");
        String amount = requireString(payload, "amount");
        String reason = requireString(payload, "reason");

        sendAlert(accountNumber,
                "TRANSACTION VERIFICATION REQUIRED",
                String.format(
                        "Suspicious activity detected (%s). A transaction of ₹%s is pending verification. " +
                                "Your OTP is: %s (valid for 5 minutes). Ignore if this wasn't you to auto-refund.",
                        reason, amount, otp));
    }

    @KafkaListener(topics = "transaction.refunded")
    public void consumeTransactionRefunded(@Payload Map<String, Object> payload) {
        if (isDuplicate(payload, "transaction.refunded")) {
            return;
        }
        String senderAccount = requireString(payload, "senderAccountNumber");
        String amount = requireString(payload, "amount");
        String reason = requireString(payload, "reason");

        sendAlert(senderAccount, "REFUND PROCESSED",
                String.format("Your transaction of ₹%s was cancelled (%s). ₹%s has been refunded to account %s.",
                        amount, reason, amount, senderAccount));
    }

    @KafkaListener(topics = "payment.completed")
    public void consumePaymentCompleted(@Payload Map<String, Object> payload) {
        if (isDuplicate(payload, "payment.completed")) {
            return;
        }
        String accountNumber = requireString(payload, "accountNumber");
        String amount = requireString(payload, "amount");

        sendAlert(accountNumber, "PAYMENT SUCCESSFUL",
                String.format("Payment of ₹%s completed. Razorpay ID: %s",
                        amount, payload.get("razorpayPaymentId")));
    }

    @KafkaListener(topics = "payment.failed")
    public void consumePaymentFailed(@Payload Map<String, Object> payload) {
        if (isDuplicate(payload, "payment.failed")) {
            return;
        }
        String accountNumber = requireString(payload, "accountNumber");
        String amount = requireString(payload, "amount");

        sendAlert(accountNumber, "PAYMENT FAILED",
                String.format("Your payment of ₹%s could not be processed. Please try again or contact support.",
                        amount));
    }

    private boolean isDuplicate(Map<String, Object> payload, String topic) {
        Object eventId = payload != null ? payload.get("eventId") : null;
        if (eventId != null && !eventId.toString().isBlank()) {
            String key = topic + ":" + eventId;
            if (!processedEventIds.add(key)) {
                log.info("Skipping duplicate notification event {}", key);
                return true;
            }
        }
        return false;
    }

    private String requireString(Map<String, Object> payload, String key) {
        if (payload == null || payload.get(key) == null) {
            throw new IllegalArgumentException("Missing required field '" + key + "' in notification payload");
        }
        return payload.get(key).toString();
    }

    private void sendAlert(String accountNumber, String subject, String message) {
        log.info("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━");
        log.info("NOTIFICATION SENT");
        log.info("Account : {}", accountNumber);
        log.info("Subject : {}", subject);
        log.info("Message : {}", message);
        log.info("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━");
    }
}
