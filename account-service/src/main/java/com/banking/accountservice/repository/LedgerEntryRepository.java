package com.banking.accountservice.repository;

import com.banking.accountservice.model.LedgerEntry;
import com.banking.accountservice.model.LedgerEntryType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, String> {

    Page<LedgerEntry> findByAccountNumberOrderByCreatedAtDesc(String accountNumber, Pageable pageable);

    List<LedgerEntry> findByAccountNumberOrderByCreatedAtAsc(String accountNumber);

    Optional<LedgerEntry> findByReferenceIdAndAccountNumberAndEntryType(
            String referenceId,
            String accountNumber,
            LedgerEntryType entryType
    );

    @Query("SELECT COALESCE(SUM(l.amount), 0) FROM LedgerEntry l " +
            "WHERE l.accountNumber = :accountNumber " +
            "AND l.entryType = com.banking.accountservice.model.LedgerEntryType.DEBIT " +
            "AND l.createdAt >= :startOfDay")
    BigDecimal sumDailyDebits(
            @Param("accountNumber") String accountNumber,
            @Param("startOfDay") LocalDateTime startOfDay
    );
}
