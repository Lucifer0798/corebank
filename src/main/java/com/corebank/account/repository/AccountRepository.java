package com.corebank.account.repository;

import com.corebank.account.domain.Account;
import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends JpaRepository<Account, UUID> {

    Optional<Account> findByAccountNumber(String accountNumber);

    Page<Account> findByCustomerId(UUID customerId, Pageable pageable);

    boolean existsByAccountNumber(String accountNumber);

    /**
     * Takes a row lock for the duration of a posting. Every money-moving path loads its
     * accounts through this method, so two concurrent postings on the same account serialise
     * at the database instead of racing on a stale in-memory balance.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :id")
    Optional<Account> findByIdForUpdate(@Param("id") UUID id);

    /**
     * An account's currency, without loading the account.
     *
     * <p>A scalar on purpose. A posting that loaded the entity unlocked before
     * {@link #findByIdForUpdate} would get that same stale instance back from the lock -- the
     * persistence context hands out the copy it already holds -- and its version check would then
     * refuse the posting whenever another one had landed in between.
     */
    @Query("select a.currency from Account a where a.id = :id")
    Optional<String> findCurrencyById(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.accountNumber = :accountNumber")
    Optional<Account> findByAccountNumberForUpdate(@Param("accountNumber") String accountNumber);

    /**
     * Whether the bank keeps an internal account of a type in a currency. Unlocked, unlike
     * {@link #findInternal}: opening an account only needs to know the currency is
     * supported, and row-locking the bank's cash account to answer that would serialise every
     * account opening behind every deposit for no reason.
     */
    boolean existsByAccountClassAndAccountTypeAndCurrency(
            com.corebank.account.domain.AccountClass accountClass,
            com.corebank.account.domain.AccountType accountType,
            String currency);

    /**
     * The bank's internal account of one type in one currency. Not locked: a posting writes nothing to
     * an internal account's row (its balance is its ledger entries), so there is nothing to protect,
     * and locking it queued every deposit and withdrawal in the currency behind one row.
     *
     * <p>A list rather than an Optional on purpose. There should be exactly one, and the caller
     * refuses anything else by name -- an Optional over a query that matched two rows would throw a
     * framework exception about result sizes, which is accurate and tells an operator nothing about
     * which account is duplicated.
     */
    @Query("""
            select a from Account a
             where a.accountClass = com.corebank.account.domain.AccountClass.INTERNAL
               and a.accountType = :type
               and a.currency = :currency
            """)
    List<Account> findInternal(@Param("type") com.corebank.account.domain.AccountType type,
                               @Param("currency") String currency);

    @Query("select count(a) from Account a where a.customer.id = :customerId and a.status <> com.corebank.account.domain.AccountStatus.CLOSED")
    long countOpenAccounts(@Param("customerId") UUID customerId);

    /** The numbers of a customer's accounts that are not closed: what stops the customer closing. */
    @Query("""
            select a.accountNumber from Account a
             where a.customer.id = :customerId
               and a.status <> com.corebank.account.domain.AccountStatus.CLOSED
             order by a.accountNumber asc
            """)
    List<String> findOpenAccountNumbers(@Param("customerId") UUID customerId);

    /**
     * Savings accounts that have not yet been accrued for {@code day}.
     *
     * <p>Ids only, and no lock: this is the run deciding what to look at, and each account is then
     * re-read and locked in its own transaction so one failure cannot roll back the batch -- the
     * same shape the scheduled-transfer and hold runners use.
     *
     * <p>{@code interestAccruedThrough IS NULL} catches accounts opened since the last run, which
     * would otherwise never be picked up at all.
     *
     * <p>A page of the accounts after {@code after}, in id order, rather than always the first page:
     * an account whose accrual fails is still due, so a first-page query hands it back on every
     * fetch. Starting after the last id seen is what lets a run move past it.
     */
    @Query("""
            select a.id from Account a
             where a.accountType = com.corebank.account.domain.AccountType.SAVINGS
               and a.status = com.corebank.account.domain.AccountStatus.ACTIVE
               and (a.interestAccruedThrough is null or a.interestAccruedThrough < :day)
               and a.id > :after
             order by a.id asc
            """)
    List<UUID> findSavingsNotAccruedThrough(@Param("day") LocalDate day, @Param("after") UUID after,
                                            Pageable pageable);

    /**
     * Savings accounts holding accrued interest worth paying out. The threshold is one paisa
     * rather than zero, because anything below it rounds down to nothing and capitalising it
     * would write a zero-amount posting the ledger refuses.
     *
     * <p>Never a closed account. Crediting one leaves money in an account nothing can withdraw
     * from -- which is what happened to interest left on accounts closed before closure checked
     * for it. Frozen accounts are still paid: money in still lands on a frozen account.
     *
     * <p>Paged after {@code after} for the same reason as {@link #findSavingsNotAccruedThrough}: an
     * account whose capitalisation fails keeps its interest, so it would head every first page.
     *
     * <p>Only accounts not yet paid this month -- {@code monthStart} is its 1st -- and open since
     * before it began. The first is what lets every tick run this, so a 1st the run never reached is
     * paid on the next one rather than a month later; the second keeps an account opened mid-month
     * waiting for the next 1st, as it always has.
     */
    @Query("""
            select a.id from Account a
             where a.accountType = com.corebank.account.domain.AccountType.SAVINGS
               and a.status <> com.corebank.account.domain.AccountStatus.CLOSED
               and a.accruedInterest >= 0.01
               and (a.interestCapitalisedOn is null or a.interestCapitalisedOn < :monthStart)
               and a.openedAt < :monthBegan
               and a.id > :after
             order by a.id asc
            """)
    List<UUID> findSavingsWithAccruedInterest(@Param("monthStart") LocalDate monthStart,
                                              @Param("monthBegan") java.time.Instant monthBegan,
                                              @Param("after") UUID after, Pageable pageable);
}
