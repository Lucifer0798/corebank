package com.corebank.account.dto;

import com.corebank.account.domain.Account;
import com.corebank.account.domain.AccountStatus;
import com.corebank.account.domain.AccountType;
import com.corebank.common.Money;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record AccountResponse(
        UUID id,
        String accountNumber,
        UUID customerId,
        AccountType accountType,
        String currency,
        BigDecimal balance,
        BigDecimal availableBalance,

        @io.swagger.v3.oas.annotations.media.Schema(
                description = "Reserved by outstanding authorisation holds, and already subtracted "
                        + "from availableBalance. Shown separately so the gap between the two figures "
                        + "has a visible reason.")
        BigDecimal heldAmount,

        BigDecimal overdraftLimit,

        @io.swagger.v3.oas.annotations.media.Schema(
                description = "Interest earned but not yet paid. Carried at four decimal places, and "
                        + "not part of the balance until it is capitalised.")
        BigDecimal accruedInterest,

        AccountStatus status,
        Instant openedAt,
        Instant closedAt) {

    public static AccountResponse from(Account account) {
        return from(account, Money.normalize(account.getBalance()));
    }

    /**
     * With the balance given rather than read off the row: an internal account's balance is its
     * ledger, summed by {@code AccountService.balanceOf}, since postings no longer write its row.
     */
    public static AccountResponse from(Account account, BigDecimal balance) {
        return new AccountResponse(
                account.getId(),
                account.getAccountNumber(),
                account.getCustomer() == null ? null : account.getCustomer().getId(),
                account.getAccountType(),
                account.getCurrency(),
                balance,
                Money.normalize(balance.add(account.getOverdraftLimit()).subtract(account.getHeldAmount())),
                Money.normalize(account.getHeldAmount()),
                Money.normalize(account.getOverdraftLimit()),
                // Not normalised to two places: the whole point of the column is the fraction a
                // customer has earned but cannot spend yet, and rounding it here would hide it.
                account.getAccruedInterest(),
                account.getStatus(),
                account.getOpenedAt(),
                account.getClosedAt());
    }
}
