package com.banking.transactionservice.service;

import com.banking.transactionservice.model.Transaction;
import com.banking.transactionservice.model.TransactionStatus;
import com.banking.transactionservice.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class OtpTimeoutSweeper {

    private final TransactionRepository transactionRepository;
    private final TransactionService transactionService;

    @Value("${saga.otp.sweeper-enabled:true}")
    private boolean sweeperEnabled;

    @Scheduled(fixedDelayString = "${saga.otp.sweeper-interval-ms:30000}")
    public void sweepScheduled() {
        if (!sweeperEnabled) {
            return;
        }
        sweepExpiredPendingTransactions();
    }

    public int sweepExpiredPendingTransactions() {
        List<Transaction> expired = transactionRepository.findByStatusAndOtpExpiresAtBefore(
                TransactionStatus.PENDING_VERIFICATION, LocalDateTime.now());
        int compensated = 0;
        for (Transaction tx : expired) {
            try {
                if (transactionService.compensateExpiredOtp(tx.getId())) {
                    compensated++;
                }
            } catch (Exception e) {
                log.error("Failed to compensate expired OTP transaction {}: {}", tx.getId(), e.getMessage());
            }
        }
        if (compensated > 0) {
            log.info("OTP Timeout Sweeper compensated {} expired transactions", compensated);
        }
        return compensated;
    }
}
