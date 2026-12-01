package com.banking.frauddetectionservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class TransactionEventConsumer {

    private final FraudDetectionService fraudDetectionService;

    /**
     * Listens to transaction.initiated topic.
     * Failures propagate to DefaultErrorHandler for exponential retry and DLT routing.
     */
    @KafkaListener(
            topics = "transaction.initiated",
            groupId = "fraud-detection-group"
    )
    public void consumeTransactionInitiated(@Payload Map<String, Object> payload) {
        if (payload == null || payload.get("transactionId") == null) {
            throw new IllegalArgumentException("Missing transactionId in transaction.initiated event");
        }
        log.info("Received transaction for fraud check: {}", payload.get("transactionId"));
        fraudDetectionService.checkTransaction(payload);
    }
}
