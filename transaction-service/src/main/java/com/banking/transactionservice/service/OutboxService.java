package com.banking.transactionservice.service;

import com.banking.transactionservice.model.OutboxEvent;
import com.banking.transactionservice.model.OutboxStatus;
import com.banking.transactionservice.repository.OutboxEventRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class OutboxService {

    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    @Transactional(propagation = Propagation.MANDATORY)
    public OutboxEvent enqueue(
            String aggregateType,
            String aggregateId,
            String topic,
            String eventKey,
            Object payload) {
        String eventId = UUID.randomUUID().toString();
        try {
            Map<String, Object> envelope = objectMapper.convertValue(
                    payload, new TypeReference<LinkedHashMap<String, Object>>() {});
            envelope.putIfAbsent("eventId", eventId);
            String json = objectMapper.writeValueAsString(envelope);

            OutboxEvent event = OutboxEvent.builder()
                    .id(eventId)
                    .aggregateType(aggregateType)
                    .aggregateId(aggregateId)
                    .topic(topic)
                    .eventKey(eventKey)
                    .payload(json)
                    .status(OutboxStatus.PENDING)
                    .retryCount(0)
                    .createdAt(LocalDateTime.now())
                    .build();

            return outboxEventRepository.save(event);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize outbox event for topic " + topic, e);
        }
    }
}
