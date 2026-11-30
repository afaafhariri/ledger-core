package com.banking.transactionservice.service;

import com.banking.transactionservice.exception.GlobalExceptionHandler.ConflictException;
import com.banking.transactionservice.model.IdempotencyRecord;
import com.banking.transactionservice.repository.IdempotencyRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class IdempotencyService {

    private final IdempotencyRepository idempotencyRepository;
    private final ObjectMapper objectMapper;

    public <T> Optional<T> findExistingResponse(
            String idempotencyKey,
            String requestHash,
            Class<T> responseType) {
        return idempotencyRepository.findById(idempotencyKey).map(record -> {
            if (!record.getRequestHash().equals(requestHash)) {
                throw new ConflictException(
                        "Idempotency-Key '" + idempotencyKey + "' was already used with a different request payload");
            }
            try {
                return objectMapper.readValue(record.getResponseBody(), responseType);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to deserialize cached idempotent response", e);
            }
        });
    }

    public void saveResponse(
            String idempotencyKey,
            String userId,
            String requestHash,
            Object response,
            int httpStatus) {
        try {
            String body = objectMapper.writeValueAsString(response);
            IdempotencyRecord record = IdempotencyRecord.builder()
                    .idempotencyKey(idempotencyKey)
                    .userId(userId != null ? userId : "system")
                    .requestHash(requestHash)
                    .responseBody(body)
                    .httpStatus(httpStatus)
                    .createdAt(LocalDateTime.now())
                    .build();
            idempotencyRepository.save(record);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to persist idempotency record", e);
        }
    }

    public String computeHash(String canonicalPayload) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute request hash", e);
        }
    }
}
