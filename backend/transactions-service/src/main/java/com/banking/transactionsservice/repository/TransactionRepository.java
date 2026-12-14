package com.banking.transactionsservice.repository;

import com.banking.transactionsservice.entity.Transaction;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface TransactionRepository extends JpaRepository<Transaction, Long>, JpaSpecificationExecutor<Transaction> {
    
    @Query("SELECT t FROM Transaction t WHERE t.userId = :userId ORDER BY t.createdAt DESC, t.id DESC")
    List<Transaction> findByUserIdOrderByCreatedAtDesc(@Param("userId") Long userId);
    
    List<Transaction> findByFromAccountIdOrToAccountIdOrderByCreatedAtDesc(Long fromAccountId, Long toAccountId);
    
    @Query("SELECT t FROM Transaction t WHERE t.userId = :userId AND (t.fromAccountId = :accountId OR t.toAccountId = :accountId) ORDER BY t.createdAt DESC")
    List<Transaction> findByUserIdAndAccountIdOrderByCreatedAtDesc(@Param("userId") Long userId, @Param("accountId") Long accountId);
    
    Optional<Transaction> findByIdAndUserId(Long id, Long userId);

    Optional<Transaction> findByUserIdAndIdempotencyKey(Long userId, String idempotencyKey);

    interface SummaryCount {
        Transaction.TransactionType getType();
        Transaction.TransactionStatus getStatus();
        long getTotal();
    }

    @Query("""
            SELECT t.type AS type, t.status AS status, COUNT(t) AS total
            FROM Transaction t WHERE t.userId = :userId
            AND (:accountId IS NULL OR t.fromAccountId = :accountId OR t.toAccountId = :accountId)
            GROUP BY t.type, t.status
            """)
    List<SummaryCount> summarize(@Param("userId") Long userId, @Param("accountId") Long accountId);

    interface CategoryAggregate {
        Transaction.TransactionCategory getCategory();
        String getSourceCurrency();
        /** With {@link #getToAccountId()}, the account whose currency a row without a source currency is in. */
        Long getFromAccountId();
        Long getToAccountId();
        Transaction.TransactionType getType();
        long getTotal();
        BigDecimal getAmount();
    }

    @Query("""
            SELECT t.category AS category, t.sourceCurrency AS sourceCurrency, t.type AS type,
                   t.fromAccountId AS fromAccountId, t.toAccountId AS toAccountId,
                   COUNT(t) AS total, SUM(t.amount) AS amount
            FROM Transaction t
            WHERE t.userId = :userId
            AND t.status = com.banking.transactionsservice.entity.Transaction.TransactionStatus.COMPLETED
            AND t.createdAt >= :start AND t.createdAt < :end
            AND (:accountId IS NULL OR t.fromAccountId = :accountId OR t.toAccountId = :accountId)
            GROUP BY t.category, t.sourceCurrency, t.type, t.fromAccountId, t.toAccountId
            """)
    List<CategoryAggregate> spending(@Param("userId") Long userId, @Param("accountId") Long accountId,
                                     @Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Transaction t SET t.status = :cancelled, t.processedAt = :processedAt
            WHERE t.id = :id AND t.userId = :userId AND t.status = :pending AND t.movementPosting = false
            """)
    int cancelPending(@Param("id") Long id, @Param("userId") Long userId,
                      @Param("pending") Transaction.TransactionStatus pending,
                      @Param("cancelled") Transaction.TransactionStatus cancelled,
                      @Param("processedAt") LocalDateTime processedAt);
    
    /**
     * Claims a HELD transaction for release. It also sets movement_posting, the flag that
     * {@link #cancelPending} refuses to cancel through, so a customer cancel cannot race the release.
     * Returns 1 only for the single winner.
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Transaction t SET t.status = :pending, t.movementPosting = true, t.resolvedBy = :admin
            WHERE t.id = :id AND t.status = :held AND t.movementPosting = false
            """)
    int claimHeld(@Param("id") Long id, @Param("admin") Long admin,
                  @Param("held") Transaction.TransactionStatus held,
                  @Param("pending") Transaction.TransactionStatus pending);

    /** Undoes {@link #claimHeld} when the release never reached the ledger tables. */
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Transaction t SET t.status = :held, t.movementPosting = false, t.resolvedBy = NULL
            WHERE t.id = :id AND t.status = :pending AND t.movementPosting = true
            """)
    int revertClaim(@Param("id") Long id, @Param("held") Transaction.TransactionStatus held,
                    @Param("pending") Transaction.TransactionStatus pending);

    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Transaction t SET t.status = :cancelled, t.processedAt = :processedAt, t.resolvedBy = :admin
            WHERE t.id = :id AND t.status = :held AND t.movementPosting = false
            """)
    int rejectHeld(@Param("id") Long id, @Param("admin") Long admin,
                   @Param("held") Transaction.TransactionStatus held,
                   @Param("cancelled") Transaction.TransactionStatus cancelled,
                   @Param("processedAt") LocalDateTime processedAt);

    @Query("SELECT t FROM Transaction t WHERE t.userId = :userId AND t.status = :status ORDER BY t.createdAt DESC")
    List<Transaction> findByUserIdAndStatus(@Param("userId") Long userId, @Param("status") Transaction.TransactionStatus status);
    
    @Query("SELECT t FROM Transaction t WHERE t.userId = :userId AND t.type = :type ORDER BY t.createdAt DESC")
    List<Transaction> findByUserIdAndType(@Param("userId") Long userId, @Param("type") Transaction.TransactionType type);
}