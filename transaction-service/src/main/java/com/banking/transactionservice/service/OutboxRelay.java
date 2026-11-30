package com.banking.transactionservice.service;

import com.banking.transactionservice.model.OutboxEvent;
import com.banking.transactionservice.model.OutboxStatus;
import com.banking.transactionservice.repository.OutboxEventRepository;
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
                log.debug("Outbox event {} published to topic {}", event.getId(), event.getTopic());
            } catch (Exception e) {
                int attempts = event.getRetryCount() + 1;
                event.setRetryCount(attempts);
                event.setLastError(truncate(e.getMessage(), 500));
                if (attempts >= maxRetries) {
                    event.setStatus(OutboxStatus.FAILED);
                    log.error("Outbox event {} permanently failed after {} attempts: {}",
                            event.getId(), attempts, e.getMessage());
                } else {
                    log.warn("Outbox event {} publish failed (attempt {}/{}): {}",
                            event.getId(), attempts, maxRetries, e.getMessage());
                }
                outboxEventRepository.save(event);
            }
        }
        return publishedCount;
    }

    private String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
