package com.banking.frauddetectionservice.service;

import com.banking.frauddetectionservice.client.ResilientAccountClient;
import com.banking.frauddetectionservice.model.FraudCheckResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
@RequiredArgsConstructor
public class FraudDetectionService {

    private static final long VELOCITY_WINDOW_MS = 60_000L;
    private static final String VERIFICATION_REQUIRED_TOPIC = "verification.required";
    private static final String FRAUD_CHECK_CLEAN_RESULT_TOPIC = "fraud.check.clean";

    private final ResilientAccountClient accountServiceClient;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final RedisTemplate<String, String> redisTemplate;

    @Value("${fraud.max-transactions-per-minute:5}")
    private int maxTransactionsPerMinute;

    @Value("${fraud.suspicious-amount-multiplier:3.0}")
    private double suspiciousAmountMultiplier;

    @Value("${fraud.max-balance-percentage:0.90}")
    private double maxBalancePercentage;

    public void checkTransaction(Map<String, Object> payload) {
        String transactionId = (String) payload.get("transactionId");
        String accountNumber = (String) payload.get("senderAccountNumber");
        BigDecimal amount = new BigDecimal(payload.get("amount").toString());

        // Use true pre-deduction balance if supplied by Transaction Service; fallback to post-debit + amount
        BigDecimal preDebitBalance = resolvePreDebitBalance(payload, accountNumber, amount);

        log.info("Checking transaction: {} account: {} amount: {} preDebitBalance: {}",
                transactionId, accountNumber, amount, preDebitBalance);

        FraudCheckResult result = performFraudChecks(transactionId, accountNumber, amount, preDebitBalance);

        String eventId = UUID.randomUUID().toString();
        if (result.isFraud()) {
            log.info("Suspicious activity detected - account: {} reason: {} - requesting OTP verification",
                    accountNumber, result.getReason());

            Map<String, Object> verificationEvent = new HashMap<>();
            verificationEvent.put("eventId", eventId);
            verificationEvent.put("transactionId", transactionId);
            verificationEvent.put("accountNumber", accountNumber);
            verificationEvent.put("amount", amount);
            verificationEvent.put("reason", result.getReason());

            kafkaTemplate.send(VERIFICATION_REQUIRED_TOPIC, transactionId, verificationEvent);
        } else {
            log.info("Transaction {} clean", transactionId);

            Map<String, Object> transactionCleanEvent = new HashMap<>();
            transactionCleanEvent.put("eventId", eventId);
            transactionCleanEvent.put("transactionId", transactionId);
            transactionCleanEvent.put("isFraud", false);
            transactionCleanEvent.put("reason", null);

            kafkaTemplate.send(FRAUD_CHECK_CLEAN_RESULT_TOPIC, transactionId, transactionCleanEvent);
        }
    }

    private BigDecimal resolvePreDebitBalance(Map<String, Object> payload, String accountNumber, BigDecimal amount) {
        Object preBalanceObj = payload.get("senderBalanceBeforeDebit");
        if (preBalanceObj != null) {
            return new BigDecimal(preBalanceObj.toString());
        }
        BigDecimal currentBalance = accountServiceClient.getBalance(accountNumber);
        return currentBalance != null ? currentBalance.add(amount) : BigDecimal.ZERO;
    }

    FraudCheckResult performFraudChecks(
            String transactionId,
            String accountNumber,
            BigDecimal amount,
            BigDecimal preDebitBalance) {

        // Pattern 1: Redis Sliding Window Velocity Check (60s window)
        if (isVelocityExceeded(transactionId, accountNumber)) {
            return new FraudCheckResult(
                    true, "Too many transactions in 60 seconds - Velocity limit exceeded");
        }

        // Pattern 2: True Running Average Anomaly Check (> 3x historical average)
        if (isAmountSuspicious(accountNumber, amount)) {
            return new FraudCheckResult(
                    true, "Unusual transaction amount - exceeds " + suspiciousAmountMultiplier + "x your average");
        }

        // Pattern 3: Pre-Deduction Balance Drain Check (> 90% of balance before debit)
        if (preDebitBalance.compareTo(BigDecimal.ZERO) > 0
                && isBalanceCheckFailed(preDebitBalance, amount)) {
            return new FraudCheckResult(
                    true, "Transaction exceeds 90% of account balance");
        }

        return new FraudCheckResult(false, null);
    }

    private boolean isVelocityExceeded(String transactionId, String accountNumber) {
        String key = "fraud:velocity:" + accountNumber;
        long nowMs = System.currentTimeMillis();
        long windowStart = nowMs - VELOCITY_WINDOW_MS;

        ZSetOperations<String, String> zSet = redisTemplate.opsForZSet();
        zSet.removeRangeByScore(key, 0, windowStart);
        zSet.add(key, (transactionId != null ? transactionId : UUID.randomUUID().toString()) + ":" + nowMs, nowMs);
        redisTemplate.expire(key, 120, TimeUnit.SECONDS);

        Long count = zSet.zCard(key);
        log.info("Sliding-window velocity check - account: {} count: {}/{}",
                accountNumber, count, maxTransactionsPerMinute);

        return count != null && count > maxTransactionsPerMinute;
    }

    private boolean isAmountSuspicious(String accountNumber, BigDecimal amount) {
        String sumKey = "fraud:avg_sum:" + accountNumber;
        String countKey = "fraud:avg_count:" + accountNumber;

        String sumStr = redisTemplate.opsForValue().get(sumKey);
        String countStr = redisTemplate.opsForValue().get(countKey);

        if (sumStr == null || countStr == null || Long.parseLong(countStr) == 0L) {
            redisTemplate.opsForValue().set(sumKey, amount.toPlainString());
            redisTemplate.opsForValue().set(countKey, "1");
            return false;
        }

        BigDecimal runningSum = new BigDecimal(sumStr);
        long runningCount = Long.parseLong(countStr);
        BigDecimal avgAmount = runningSum.divide(BigDecimal.valueOf(runningCount), 2, RoundingMode.HALF_UP);
        BigDecimal threshold = avgAmount.multiply(BigDecimal.valueOf(suspiciousAmountMultiplier));

        boolean suspicious = amount.compareTo(threshold) > 0;
        log.info("Amount check - amount: {} avg: {} threshold: {} suspicious: {}",
                amount, avgAmount, threshold, suspicious);

        // Only update historical baseline on non-suspicious transactions to prevent baseline poisoning
        if (!suspicious) {
            redisTemplate.opsForValue().set(sumKey, runningSum.add(amount).toPlainString());
            redisTemplate.opsForValue().set(countKey, String.valueOf(runningCount + 1));
        }

        return suspicious;
    }

    private boolean isBalanceCheckFailed(BigDecimal preDebitBalance, BigDecimal amount) {
        BigDecimal maxAllowed = preDebitBalance.multiply(BigDecimal.valueOf(maxBalancePercentage));
        boolean failed = amount.compareTo(maxAllowed) > 0;
        log.info("Balance check - amount: {} preDebitBalance: {} maxAllowed: {} suspicious: {}",
                amount, preDebitBalance, maxAllowed, failed);
        return failed;
    }
}
