package com.banking.paymentservice.service;

import com.banking.paymentservice.model.OutboxEvent;
import com.banking.paymentservice.model.OutboxStatus;
import com.banking.paymentservice.repository.OutboxEventRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxRelay {

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final ObjectMapper objectMapper;

    @Value("${outbox.relay.enabled:true}")
    private boolean relayEnabled;

    @Value("${outbox.relay.max-retries:10}")
    private int maxRetries;

    @Scheduled(fixedDelayString = "${outbox.relay.interval-ms:2000}")
    public void scheduledRelay() {
        if (!relayEnabled) {
            return;
        }
        relayPendingEvents();
    }

    @Transactional
    public int relayPendingEvents() {
        List<OutboxEvent> pending = outboxEventRepository.findTop50ByStatusOrderByCreatedAtAsc(OutboxStatus.PENDING);
        int publishedCount = 0;

        for (OutboxEvent event : pending) {
            try {
                Map<String, Object> payloadMap = objectMapper.readValue(
                        event.getPayload(), new TypeReference<>() {});
                kafkaTemplate.send(event.getTopic(), event.getEventKey(), payloadMap)
                        .get(5, TimeUnit.SECONDS);

                event.setStatus(OutboxStatus.PUBLISHED);
                event.setPublishedAt(LocalDateTime.now());
                event.setLastError(null);
                outboxEventRepository.save(event);
                publishedCount++;
            } catch (Exception e) {
                int attempts = event.getRetryCount() + 1;
                event.setRetryCount(attempts);
                event.setLastError(e.getMessage() != null && e.getMessage().length() > 500
                        ? e.getMessage().substring(0, 500) : e.getMessage());
                if (attempts >= maxRetries) {
                    event.setStatus(OutboxStatus.FAILED);
                    log.error("Payment outbox event {} permanently failed after {} attempts", event.getId(), attempts);
                } else {
                    log.warn("Payment outbox event {} publish failed (attempt {}/{})", event.getId(), attempts, maxRetries);
                }
                outboxEventRepository.save(event);
            }
        }
        return publishedCount;
    }
}
