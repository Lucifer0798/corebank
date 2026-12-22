package com.corebank.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.corebank.account.dto.AccountResponse;
import com.corebank.account.dto.OpenAccountRequest;
import com.corebank.account.domain.AccountType;
import com.corebank.account.service.AccountService;
import com.corebank.customer.domain.KycStatus;
import com.corebank.customer.dto.CreateCustomerRequest;
import com.corebank.customer.dto.CustomerResponse;
import com.corebank.customer.service.CustomerService;
import com.corebank.outbox.domain.OutboxAggregateType;
import com.corebank.outbox.domain.OutboxEvent;
import com.corebank.outbox.repository.OutboxEventRepository;
import com.corebank.transaction.dto.AmountRequest;
import com.corebank.transaction.dto.TransactionResponse;
import com.corebank.transaction.messaging.TransactionEventPublisher;
import com.corebank.transaction.service.TransactionService;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The proof this whole feature exists for: an event written while Kafka is unreachable is not
 * lost, and needs no restart or manual intervention to reach the broker once it comes back.
 *
 * <p>A dedicated class rather than another method on {@code CoreBankTestcontainersIT}, which
 * shares one Kafka container across every test in the class -- stopping it here would disrupt
 * whichever of those tests happens to run around the same time. No {@code @PreAuthorize} lives on
 * the service layer (only on the controllers), so this calls {@code CustomerService}/
 * {@code AccountService}/{@code TransactionService} directly and needs no Keycloak container at
 * all: the thing under test is Kafka delivery, not authentication.
 *
 * <p>{@code WebEnvironment.MOCK} (the default), not {@code NONE}: {@code SecurityConfig}'s
 * {@code apiFilterChain} bean autowires {@code HttpSecurity}, which only exists in a web
 * application context. {@code MOCK} satisfies that without binding a real port -- this test never
 * makes an HTTP call either way.
 */
@Testcontainers
@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxRelayIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("corebank")
            .withUsername("corebank")
            .withPassword("corebank");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.3.1"));

    // Same PER_CLASS/@Testcontainers ordering race documented at length in
    // CoreBankTestcontainersIT -- see that class for why this has to be a static initializer.
    static {
        Startables.deepStart(POSTGRES, KAFKA).join();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");

        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);

        // The mocked-JWT suite's default (src/test/resources/application.yml) is false, since
        // that suite has no broker for the relay to reach. This test's entire point needs it on.
        registry.add("corebank.outbox.relay-enabled", () -> "true");
        // Shorter than the 2s default purely so the test doesn't spend longer than it has to
        // waiting on ticks -- it changes how long the proof takes, not what it proves.
        registry.add("corebank.outbox.relay-interval", () -> "1s");
    }

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private TransactionService transactionService;

    @Autowired
    private OutboxEventRepository outboxRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transactions;

    /** Writes {@code count} waiting events in one transaction, so the relay sees all or none. */
    private void plant(int count, String topic, boolean replay) {
        Timestamp now = Timestamp.from(Instant.now());
        transactions.executeWithoutResult(status -> jdbc.batchUpdate(
                "insert into outbox_event (id, aggregate_type, topic, event_key, payload, created_at, attempts, replay) "
                        + "values (?, 'TRANSACTION', ?, ?, '{}', ?, 0, ?)",
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement statement, int i) throws SQLException {
                        statement.setObject(1, UUID.randomUUID());
                        statement.setString(2, topic);
                        statement.setString(3, "BACKLOG-" + i);
                        statement.setTimestamp(4, now);
                        statement.setBoolean(5, replay);
                    }

                    @Override
                    public int getBatchSize() {
                        return count;
                    }
                }));
    }

    private long waiting(String topic) {
        return jdbc.queryForObject("select count(*) from outbox_event where topic = ? and published_at is null",
                Long.class, topic);
    }

    @Test
    @DisplayName("claims a batch straight from the index, without sorting everything that is waiting")
    void claimsFromTheIndex() throws Exception {
        // Postgres does not count IS NULL as pinning a column, so a sort that leaves published_at
        // out cannot use the index that starts with it: each batch of 50 sorted all 72,608 waiting
        // rows of a real backlog, on disk. The 5,000 below are too few to show it in the timing.
        String jpql = OutboxEventRepository.class.getMethod("lockNextBatch", Pageable.class)
                .getAnnotation(Query.class).value();
        String sql = jpql.replace("SELECT e FROM OutboxEvent e", "SELECT * FROM outbox_event e")
                .replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT)
                + " limit 50";

        List<String> plan = transactions.execute(status -> {
            // A small table is quicker to read and sort than to look up. Priced out, a sort is
            // left in the plan only when the index cannot give the order.
            jdbc.execute("set local enable_seqscan = off");
            jdbc.execute("set local enable_bitmapscan = off");
            jdbc.execute("set local enable_sort = off");
            return jdbc.queryForList("explain (costs off) " + sql, String.class);
        });

        assertThat(plan).as(sql).anyMatch(line -> line.contains("idx_outbox_event_unpublished"))
                .noneMatch(line -> line.contains("Sort"));
    }

    @Test
    @DisplayName("drains a backlog of 5,000 events in seconds, not one batch a tick")
    void drainsABacklogQuickly() {
        // One batch of 50 a tick capped the relay at 25 events a second at the 2s default (50 at
        // this test's 1s): 100 seconds for this backlog, and below what the money-movement load
        // test posts. Each batch is still its own transaction, so no row stays locked longer.
        String topic = "corebank.test.drain-backlog";
        plant(5_000, topic, false);
        long started = System.nanoTime();
        try {
            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).until(() -> waiting(topic) == 0);
        } finally {
            double seconds = (System.nanoTime() - started) / 1e9;
            long sent = 5_000 - waiting(topic);
            System.out.printf("OutboxRelayIT: sent %,d of 5,000 events in %.1f s, %.0f a second%n",
                    sent, seconds, sent / seconds);
            jdbc.update("delete from outbox_event where topic = ?", topic);
        }
    }

    @Test
    @DisplayName("a posting made while a replay drains reaches Kafka at once, and the replay of it never goes")
    void aPostingDoesNotWaitBehindAReplay() {
        CustomerResponse customer = customerService.create(new CreateCustomerRequest(
                "Outbox", "LiveFirst", "outbox-live-" + UUID.randomUUID() + "@example.com", null,
                LocalDate.of(1990, 1, 1)));
        customerService.updateKyc(customer.id(), KycStatus.VERIFIED, "Test fixture", com.corebank.config.TestDeciders.STAFF);
        AccountResponse account = accountService.open(
                new OpenAccountRequest(customer.id(), AccountType.SAVINGS, "INR", BigDecimal.ZERO));
        await().atMost(Duration.ofSeconds(10)).until(() -> outboxRepository.countByPublishedAtIsNull() == 0);

        // A rebuild of search, in miniature: 20,000 replayed events, on a topic of their own so no
        // consumer here reads them, all visible to the relay at once.
        String backlog = "corebank.test.replay-backlog";
        plant(20_000, backlog, true);
        try {
            TransactionResponse deposit = transactionService.deposit(account.id(),
                    new AmountRequest(new BigDecimal("12.00"), "INR", "posted during a replay"),
                    "outbox-live-first-" + UUID.randomUUID());
            // And a replay of the same transaction, taken before it: sent after the live event, it
            // would put older state back.
            OutboxEvent stale = outboxRepository.save(OutboxEvent.replay(OutboxAggregateType.TRANSACTION,
                    TransactionEventPublisher.TOPIC, deposit.reference(), "{}"));
            jdbc.update("update outbox_event set created_at = ? where id = ?",
                    Timestamp.from(Instant.now().minusSeconds(60)), stale.getId());

            // Oldest first, it would wait for all 20,000.
            await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                    "select count(*) from outbox_event where event_key = ? and replay = false and published_at is not null",
                    Long.class, deposit.reference()) == 1);
            Timestamp depositSent = jdbc.queryForObject(
                    "select published_at from outbox_event where event_key = ? and replay = false",
                    Timestamp.class, deposit.reference());
            assertThat(jdbc.queryForObject(
                    "select count(*) from outbox_event where topic = ? and (published_at is null or published_at > ?)",
                    Long.class, backlog, depositSent)).as("replays sent after the deposit, or still waiting").isGreaterThan(10_000);

            await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                    "select published_at is not null from outbox_event where id = ?", Boolean.class, stale.getId()));
            assertThat(jdbc.queryForObject("select last_error from outbox_event where id = ?", String.class, stale.getId()))
                    .contains("superseded");
        } finally {
            // Not left for the next test to wait on.
            jdbc.update("delete from outbox_event where topic = ?", backlog);
        }
    }

    @Test
    @DisplayName("an event written while Kafka is down survives durably and is delivered once Kafka recovers")
    void survivesABrokerOutage() {
        // Set up while Kafka is still healthy, and wait for that setup's own outbox rows to
        // drain, so every assertion below is unambiguously about the deposit posted during the
        // outage rather than tangled up with unrelated customer/account-open events.
        CustomerResponse customer = customerService.create(new CreateCustomerRequest(
                "Outbox", "Resilience", "outbox-" + UUID.randomUUID() + "@example.com", null,
                LocalDate.of(1990, 1, 1)));
        customerService.updateKyc(customer.id(), KycStatus.VERIFIED, "Test fixture", com.corebank.config.TestDeciders.STAFF);
        AccountResponse account = accountService.open(
                new OpenAccountRequest(customer.id(), AccountType.SAVINGS, "INR", BigDecimal.ZERO));

        await().atMost(Duration.ofSeconds(10))
                .until(() -> outboxRepository.countByPublishedAtIsNull() == 0);

        // Pause, not stop: stopping this container and starting it again would create a new
        // container with a new ephemeral host port, which the producer/consumer factories built
        // at context startup have no way to discover -- they resolved spring.kafka.bootstrap-servers
        // once, into a fixed config map, when those beans were created. Pausing suspends the
        // broker process in place (connections hang rather than being refused) while leaving the
        // same container, and therefore the same port mapping, intact for the whole outage.
        KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
        String reference;
        try {
            TransactionResponse deposit = transactionService.deposit(
                    account.id(),
                    new AmountRequest(new BigDecimal("777.00"), "INR", "outbox outage test"),
                    "outbox-outage-" + UUID.randomUUID());
            reference = deposit.reference();

            // The write survives the outage: it is a plain Postgres INSERT in the same
            // transaction as the ledger write (see TransactionEventPublisher), never a Kafka
            // call, so nothing about Kafka being down should have stopped this from committing.
            assertThat(outboxRepository.countByPublishedAtIsNull()).isEqualTo(1);

            // And it stays that way while the outage continues -- proving OutboxRelay's failed
            // sends are genuinely retried, not silently marked done, and don't crash the
            // scheduler. A couple of ticks is enough: relay-interval is 1s here.
            for (int tick = 0; tick < 3; tick++) {
                await().pollDelay(Duration.ofMillis(1100)).atMost(Duration.ofSeconds(2)).until(() -> true);
                assertThat(outboxRepository.countByPublishedAtIsNull())
                        .as("still unpublished while Kafka remains down")
                        .isEqualTo(1);
            }
        } finally {
            KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }

        // No restart, no manual replay -- the same relay, still ticking the whole time, delivers
        // it on its own the moment Kafka is reachable again.
        await().atMost(Duration.ofSeconds(20))
                .until(() -> outboxRepository.countByPublishedAtIsNull() == 0);

        // Belt and suspenders: confirm the message genuinely reached the real topic, with a fresh
        // consumer independent of the relay's own bookkeeping, rather than trusting that
        // published_at being set means what it claims -- the same reasoning
        // CoreBankTestcontainersIT's own kafkaEventRoundTrip test applies.
        try (var consumer = new org.apache.kafka.clients.consumer.KafkaConsumer<String, String>(Map.of(
                org.apache.kafka.clients.consumer.ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                org.apache.kafka.clients.consumer.ConsumerConfig.GROUP_ID_CONFIG, "outbox-outage-verify-" + UUID.randomUUID(),
                org.apache.kafka.clients.consumer.ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                org.apache.kafka.clients.consumer.ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.StringDeserializer",
                org.apache.kafka.clients.consumer.ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.StringDeserializer"))) {
            consumer.subscribe(List.of(TransactionEventPublisher.TOPIC));
            String finalReference = reference;
            var found = await().atMost(Duration.ofSeconds(15))
                    .until(() -> {
                        var polled = consumer.poll(Duration.ofMillis(500));
                        for (var record : polled) {
                            if (record.key().equals(finalReference)) {
                                return record;
                            }
                        }
                        return null;
                    }, r -> r != null);
            assertThat(found.value()).contains("outbox outage test");
        }
    }
}
