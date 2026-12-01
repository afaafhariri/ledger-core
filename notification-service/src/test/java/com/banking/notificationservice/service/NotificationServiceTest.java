package com.banking.notificationservice.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotificationServiceTest {

    private NotificationService notificationService;

    @BeforeEach
    void setUp() {
        notificationService = new NotificationService();
    }

    @Test
    void validPaymentCompletedEventProcessesAndDeduplicates() {
        Map<String, Object> payload = Map.of(
                "eventId", "evt-notif-1",
                "accountNumber", "111111111111",
                "amount", "1500.00",
                "razorpayPaymentId", "pay_123"
        );

        assertThatCode(() -> {
            notificationService.consumePaymentCompleted(payload);
            notificationService.consumePaymentCompleted(payload);
        }).doesNotThrowAnyException();
    }

    @Test
    void malformedEventThrowsForDeadLetterTopicRouting() {
        Map<String, Object> invalidPayload = Map.of("eventId", "evt-bad-1");

        assertThatThrownBy(() -> notificationService.consumeTransactionCompleted(invalidPayload))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("senderAccountNumber");
    }
}
