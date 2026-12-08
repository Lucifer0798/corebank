package com.corebank.account;

import static org.assertj.core.api.Assertions.assertThat;

import com.corebank.account.domain.Account;
import com.corebank.account.domain.AccountType;
import com.corebank.account.dto.OpenAccountRequest;
import com.corebank.account.repository.AccountRepository;
import com.corebank.account.service.AccountService;
import com.corebank.common.security.Actor;
import com.corebank.common.security.Actors;
import com.corebank.config.TestDeciders;
import com.corebank.customer.domain.KycStatus;
import com.corebank.customer.dto.CreateCustomerRequest;
import com.corebank.customer.service.CustomerService;
import com.corebank.transaction.dto.AmountRequest;
import com.corebank.transaction.dto.TransactionResponse;
import com.corebank.transaction.service.TransactionService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The bank's internal accounts keep no running balance: their ledger entries are their balance.
 *
 * <p>Every deposit and withdrawal used to lock the one cash account in its currency, and add to its
 * balance, until commit. At 60 load-test users, 87% of the lock waits in money movement were queued
 * on that single row.
 */
@SpringBootTest
class InternalAccountBalanceTest {

    private static final Actor TELLER = Actor.system("internal-account-balance-test");

    @Autowired private AccountService accountService;
    @Autowired private AccountRepository accounts;
    @Autowired private CustomerService customerService;
    @Autowired private TransactionService transactionService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private final ExecutorService other = Executors.newSingleThreadExecutor();

    @AfterEach
    void stop() {
        other.shutdownNow();
    }

    private UUID fundedAccount() {
        UUID customer = customerService.create(new CreateCustomerRequest("Ledger", "Holder",
                "ledger." + UUID.randomUUID() + "@example.com", null, LocalDate.of(1990, 1, 1))).id();
        customerService.updateKyc(customer, KycStatus.VERIFIED, null, TestDeciders.STAFF);
        UUID account = accountService.open(new OpenAccountRequest(customer, AccountType.SAVINGS, "INR", BigDecimal.ZERO)).id();
        deposit(account, "1000.00");
        return account;
    }

    private TransactionResponse deposit(UUID account, String amount) {
        return transactionService.deposit(account, new AmountRequest(new BigDecimal(amount), "INR", "Ledger test"),
                "ledger-" + UUID.randomUUID());
    }

    private Account cash() {
        return accounts.findByAccountNumber("GL0000000001").orElseThrow();
    }

    @Test
    @DisplayName("a deposit does not wait for another deposit's transaction to commit")
    void depositsDoNotQueueOnTheCashAccount() throws Exception {
        UUID first = fundedAccount();
        UUID second = fundedAccount();

        // The first deposit is posted and its transaction left open. Both post a leg against the same
        // rupee cash account, so the second used to wait on that account's row lock until this commit.
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            deposit(first, "10.00");
            Future<TransactionResponse> meanwhile = other.submit(() -> {
                TransactionResponse[] posted = new TransactionResponse[1];
                Actors.runAs(TELLER, () -> posted[0] = deposit(second, "20.00"));
                return posted[0];
            });
            try {
                assertThat(meanwhile.get(10, TimeUnit.SECONDS).reference()).isNotBlank();
            } catch (Exception ex) {
                throw new AssertionError("the second deposit waited for the first one's transaction", ex);
            }
        });

        assertThat(accountService.get(first).balance()).isEqualByComparingTo("1010.00");
        assertThat(accountService.get(second).balance()).isEqualByComparingTo("1020.00");
    }

    @Test
    @DisplayName("the cash account's balance is its ledger: debits raise it, credits lower it")
    void theBalanceIsTheLedger() {
        UUID account = fundedAccount();
        BigDecimal before = accountService.balanceOf(cash());

        deposit(account, "250.00");
        transactionService.withdraw(account, new AmountRequest(new BigDecimal("100.00"), "INR", "Ledger test"),
                "ledger-" + UUID.randomUUID());

        // A deposit debits cash, which is an asset, so its balance rises; a withdrawal credits it.
        assertThat(accountService.balanceOf(cash())).isEqualByComparingTo(before.add(new BigDecimal("150.00")));
        // And that is what reading the account says, through the same path as the API.
        assertThat(accountService.get(cash().getId()).balance()).isEqualByComparingTo(accountService.balanceOf(cash()));
    }

    @Test
    @DisplayName("a posting writes nothing to the cash account's row, and its leg records no balance after it")
    void theCashRowIsNotWritten() {
        UUID account = fundedAccount();
        BigDecimal columnBefore = jdbc.queryForObject(
                "select balance from account where account_number = 'GL0000000001'", BigDecimal.class);
        Long versionBefore = jdbc.queryForObject(
                "select version from account where account_number = 'GL0000000001'", Long.class);

        TransactionResponse posted = deposit(account, "75.00");

        assertThat(jdbc.queryForObject("select balance from account where account_number = 'GL0000000001'", BigDecimal.class))
                .isEqualByComparingTo(columnBefore);
        assertThat(jdbc.queryForObject("select version from account where account_number = 'GL0000000001'", Long.class))
                .isEqualTo(versionBefore);
        assertThat(posted.legs()).anySatisfy(leg -> {
            assertThat(leg.accountNumber()).isEqualTo("GL0000000001");
            assertThat(leg.balanceAfter()).isNull();
        });
        assertThat(posted.legs()).anySatisfy(leg -> {
            assertThat(leg.accountNumber()).isNotEqualTo("GL0000000001");
            assertThat(leg.balanceAfter()).isEqualByComparingTo("1075.00");
        });
    }
}
