package com.banking.accountservice.service;

import com.banking.accountservice.dto.AccountResponse;
import com.banking.accountservice.dto.BalanceChangeResponse;
import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.exception.BusinessValidationException;
import com.banking.accountservice.model.AccountType;
import com.banking.accountservice.model.LedgerEntry;
import com.banking.accountservice.model.LedgerEntryType;
import com.banking.accountservice.model.LedgerReferenceType;
import com.banking.accountservice.repository.AccountRepository;
import com.banking.accountservice.repository.LedgerEntryRepository;
import com.banking.accountservice.security.UserPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
class AccountLedgerConcurrencyTest {

    @Autowired
    private AccountService accountService;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private LedgerEntryRepository ledgerEntryRepository;

    @MockBean
    private StringRedisTemplate redisTemplate;

    private UserPrincipal user;

    @BeforeEach
    void setUp() {
        ledgerEntryRepository.deleteAll();
        accountRepository.deleteAll();
        user = new UserPrincipal("user-ledger-1", "ledger@example.com", "ROLE_USER");
    }

    @Test
    void createAccountWritesInitialLedgerEntryAndDebitIsIdempotent() {
        AccountResponse acc = accountService.createAccount(
                new CreateAccountRequest("Alice", "alice@example.com", "9999999999",
                        AccountType.SAVINGS, new BigDecimal("5000.00")),
                user
        );

        BalanceChangeResponse first = accountService.deductBalance(
                acc.getAccountNumber(), new BigDecimal("1200.00"), "tx-100",
                LedgerReferenceType.TRANSFER, "Rent");
        BalanceChangeResponse replay = accountService.deductBalance(
                acc.getAccountNumber(), new BigDecimal("1200.00"), "tx-100",
                LedgerReferenceType.TRANSFER, "Rent");

        assertThat(first.isIdempotentReplay()).isFalse();
        assertThat(first.getBalanceBefore()).isEqualByComparingTo("5000.00");
        assertThat(first.getBalanceAfter()).isEqualByComparingTo("3800.00");

        assertThat(replay.isIdempotentReplay()).isTrue();
        assertThat(replay.getBalanceAfter()).isEqualByComparingTo("3800.00");
        assertThat(accountService.getBalance(acc.getAccountNumber(), user))
                .isEqualByComparingTo("3800.00");
        assertThat(ledgerEntryRepository.findByAccountNumberOrderByCreatedAtAsc(acc.getAccountNumber()))
                .hasSize(2);
    }

    @Test
    void dailyTransactionLimitIsEnforced() {
        AccountResponse acc = accountService.createAccount(
                new CreateAccountRequest("Bob", "bob@example.com", "8888888888",
                        AccountType.SAVINGS, new BigDecimal("250000.00")),
                user
        );

        // SAVINGS daily limit is 100,000
        accountService.deductBalance(acc.getAccountNumber(), new BigDecimal("80000.00"),
                "tx-daily-1", LedgerReferenceType.TRANSFER, "Transfer 1");

        assertThatThrownBy(() -> accountService.deductBalance(
                acc.getAccountNumber(), new BigDecimal("25000.00"),
                "tx-daily-2", LedgerReferenceType.TRANSFER, "Transfer 2"))
                .isInstanceOf(BusinessValidationException.class)
                .hasMessageContaining("Daily transaction limit");
    }

    @Test
    void concurrentDebitsHaveZeroLostUpdatesAndMatchLedgerSum() throws Exception {
        // Start with 10,000 and run 20 concurrent debits of 1,000 -> exactly 10 succeed, 10 fail
        AccountResponse acc = accountService.createAccount(
                new CreateAccountRequest("Carol", "carol@example.com", "7777777777",
                        AccountType.CURRENT, new BigDecimal("10000.00")),
                user
        );

        int threadCount = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            final String refId = "concurrent-tx-" + i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    accountService.deductBalance(
                            acc.getAccountNumber(),
                            new BigDecimal("1000.00"),
                            refId,
                            LedgerReferenceType.TRANSFER,
                            "Concurrent transfer"
                    );
                    successes.incrementAndGet();
                } catch (BusinessValidationException e) {
                    failures.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }

        ready.await(5, TimeUnit.SECONDS);
        start.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(successes.get()).isEqualTo(10);
        assertThat(failures.get()).isEqualTo(10);

        BigDecimal finalBalance = accountService.getBalance(acc.getAccountNumber(), user);
        assertThat(finalBalance).isEqualByComparingTo("0.00");

        List<LedgerEntry> entries = ledgerEntryRepository
                .findByAccountNumberOrderByCreatedAtAsc(acc.getAccountNumber());
        // 1 initial credit + 10 debits = 11 ledger entries
        assertThat(entries).hasSize(11);

        BigDecimal ledgerNet = entries.stream()
                .map(e -> e.getEntryType() == LedgerEntryType.CREDIT ? e.getAmount() : e.getAmount().negate())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(ledgerNet).isEqualByComparingTo(finalBalance);
    }

    @Test
    void razorpayPaymentCompletedCreditsAccountIdempotentlyWithDepositLedgerEntry() {
        AccountResponse acc = accountService.createAccount(
                new CreateAccountRequest("Dave", "dave@example.com", "6666666666",
                        AccountType.SAVINGS, new BigDecimal("1000.00")),
                user
        );

        Map<String, Object> paymentEvent = Map.of(
                "eventId", "evt-pay-1",
                "paymentId", "pay-db-1",
                "accountNumber", acc.getAccountNumber(),
                "amount", new BigDecimal("2500.00"),
                "razorpayPaymentId", "pay_rzp_777",
                "description", "Razorpay wallet top-up"
        );

        accountService.consumePaymentCompleted(paymentEvent);
        accountService.consumePaymentCompleted(paymentEvent); // Duplicate delivery

        assertThat(accountService.getBalance(acc.getAccountNumber(), user))
                .isEqualByComparingTo("3500.00");

        List<LedgerEntry> entries = ledgerEntryRepository
                .findByAccountNumberOrderByCreatedAtAsc(acc.getAccountNumber());
        assertThat(entries).hasSize(2);
        assertThat(entries.get(1).getReferenceType()).isEqualTo(LedgerReferenceType.RAZORPAY_DEPOSIT);
        assertThat(entries.get(1).getEntryType()).isEqualTo(LedgerEntryType.CREDIT);
        assertThat(entries.get(1).getAmount()).isEqualByComparingTo("2500.00");
    }
}
