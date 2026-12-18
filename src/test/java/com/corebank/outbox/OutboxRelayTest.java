package com.corebank.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.corebank.config.CoreBankProperties;
import com.corebank.config.TestProperties;
import com.corebank.outbox.domain.OutboxAggregateType;
import com.corebank.outbox.domain.OutboxEvent;
import com.corebank.outbox.repository.OutboxEventRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.hibernate.Session;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

/**
 * The delivery logic in isolation: given a batch the repository hands back, does a successful
 * send mark a row published, does a failed one leave it retryable, and does one bad row in a
 * batch still let the rest through. Whether Kafka is actually reachable, and whether an outage
 * and recovery genuinely survives, is CoreBankTestcontainersIT's job -- a mock proves this
 * method's own branching, not that a real broker round-trip works.
 */
@ExtendWith(MockitoExtension.class)
class OutboxRelayTest {

    @Mock
    private OutboxEventRepository repository;

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    private OutboxRelay relay;

    /** Runs each batch "in a transaction" and counts them. */
    private final AtomicInteger transactions = new AtomicInteger();

    private final TransactionOperations counted = new TransactionOperations() {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            transactions.incrementAndGet();
            return action.doInTransaction(new SimpleTransactionStatus());
        }
    };

    @BeforeEach
    void setUp() {
        relay = relay(50, Clock.systemUTC());
    }

    private OutboxRelay relay(int batchSize, Clock clock) {
        return new OutboxRelay(repository, kafkaTemplate,
                TestProperties.withOutbox(new CoreBankProperties.Outbox(batchSize, Duration.ofSeconds(3),
                        Duration.ofSeconds(10))),
                counted, entityManager(), clock);
    }

    private final Session session = mock(Session.class);

    private EntityManager entityManager() {
        EntityManager entityManager = mock(EntityManager.class);
        lenient().when(entityManager.unwrap(Session.class)).thenReturn(session);
        return entityManager;
    }

    /** A clock that moves on by {@code step} each time it is read. */
    private static Clock ticking(Duration step) {
        return new Clock() {
            private Instant now = Instant.parse("2026-12-18T00:00:00Z");

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                Instant read = now;
                now = now.plus(step);
                return read;
            }
        };
    }

    private void kafkaAccepts() {
        when(kafkaTemplate.send(any(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
    }

    @Test
    @DisplayName("keeps claiming while batches come back full, each in its own transaction, until one comes back short")
    void drainsWhileBatchesAreFull() {
        // One batch a tick capped the relay at batch-size per relay-interval, 25 a second, whatever
        // was waiting: below what the money-movement load test posts, and 45 minutes for a rebuild.
        relay = relay(2, Clock.systemUTC());
        List<OutboxEvent> first = List.of(event("t", "1"), event("t", "2"));
        List<OutboxEvent> second = List.of(event("t", "3"), event("t", "4"));
        List<OutboxEvent> last = List.of(event("t", "5"));
        when(repository.lockNextBatch(any())).thenReturn(first, second, last);
        kafkaAccepts();

        relay.relay();

        verify(repository, times(3)).lockNextBatch(any());
        assertThat(transactions).hasValue(3);
        assertThat(java.util.stream.Stream.of(first, second, last).flatMap(List::stream))
                .allSatisfy(sent -> assertThat(sent.getPublishedAt()).isNotNull());
    }

    @Test
    @DisplayName("writes each batch's results in one round trip, not one per row")
    void batchesTheUpdates() {
        // Timing cannot tell this apart reliably, so it is checked here: OutboxRelayIT drained
        // 925 to 1,241 events a second with it, 515 to 657 without.
        relay = relay(2, Clock.systemUTC());
        when(repository.lockNextBatch(any())).thenReturn(List.of(event("t", "1")));
        kafkaAccepts();

        relay.relay();

        verify(session).setJdbcBatchSize(2);
    }

    @Test
    @DisplayName("stops after a full batch with a failed send, rather than claiming the same rows again")
    void stopsWhenASendFails() {
        // During an outage every send fails and the rows stay waiting, so the next claim would be
        // the same rows: a loop that went on would spin against a dead broker for the whole tick.
        relay = relay(2, Clock.systemUTC());
        OutboxEvent good = event("t", "1");
        OutboxEvent bad = event("t", "2");
        when(repository.lockNextBatch(any())).thenReturn(List.of(good, bad));
        when(kafkaTemplate.send(eq("t"), eq("1"), any()))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        when(kafkaTemplate.send(eq("t"), eq("2"), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker unreachable")));

        relay.relay();

        verify(repository, times(1)).lockNextBatch(any());
    }

    @Test
    @DisplayName("stops claiming once the tick has run for the drain limit, even with more waiting")
    void stopsAtTheDrainLimit() {
        // Bounded, so one tick cannot run on indefinitely: the next starts a relay-interval later.
        // Read once at the start and once after each batch: 0s, 6s, 12s -- past 10s after two.
        relay = relay(2, ticking(Duration.ofSeconds(6)));
        // Always more waiting, for ten batches: without the limit this claims all ten, not hangs.
        AtomicInteger claims = new AtomicInteger();
        when(repository.lockNextBatch(any())).thenAnswer(call -> claims.incrementAndGet() > 10
                ? List.of() : List.of(event("t", "a"), event("t", "b")));
        kafkaAccepts();

        relay.relay();

        verify(repository, times(2)).lockNextBatch(any());
    }

    @Test
    @DisplayName("a full batch of superseded replays, sent or not, still counts as full")
    void aBatchOfSupersededReplaysKeepsDraining() {
        relay = relay(2, Clock.systemUTC());
        OutboxEvent a = OutboxEvent.replay(OutboxAggregateType.TRANSACTION, "t", "a", "{}");
        a.setId(java.util.UUID.randomUUID());
        OutboxEvent b = OutboxEvent.replay(OutboxAggregateType.TRANSACTION, "t", "b", "{}");
        b.setId(java.util.UUID.randomUUID());
        when(repository.lockNextBatch(any())).thenReturn(List.of(a, b), List.of());
        when(repository.supersededReplays(any())).thenReturn(java.util.Set.of(a.getId(), b.getId()));

        relay.relay();

        verify(repository, times(2)).lockNextBatch(any());
    }

    private static OutboxEvent event(String topic, String key) {
        return OutboxEvent.create(OutboxAggregateType.TRANSACTION, topic, key, "{}");
    }

    @Test
    @DisplayName("a replay a newer live event has superseded is marked done and not sent; the rest are sent")
    void aSupersededReplayIsNotSent() {
        // Sent, it would overwrite the newer state the live event carried: a replay of a transaction
        // taken before its reversal, arriving after the live REVERSED event.
        OutboxEvent stale = OutboxEvent.replay(OutboxAggregateType.TRANSACTION, "corebank.transactions.posted", "TXN-1", "{}");
        stale.setId(java.util.UUID.randomUUID());
        OutboxEvent current = OutboxEvent.replay(OutboxAggregateType.TRANSACTION, "corebank.transactions.posted", "TXN-2", "{}");
        current.setId(java.util.UUID.randomUUID());
        when(repository.lockNextBatch(any())).thenReturn(List.of(stale, current));
        when(repository.supersededReplays(any())).thenReturn(java.util.Set.of(stale.getId()));
        when(kafkaTemplate.send(eq("corebank.transactions.posted"), eq("TXN-2"), eq("{}")))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        relay.relay();

        verify(kafkaTemplate, never()).send(eq("corebank.transactions.posted"), eq("TXN-1"), any());
        assertThat(stale.getPublishedAt()).isNotNull();
        assertThat(stale.getLastError()).contains("superseded");
        assertThat(current.getPublishedAt()).isNotNull();
    }

    @Test
    @DisplayName("a successful send marks the row published and clears any earlier error")
    void successfulSendMarksPublished() {
        OutboxEvent posted = event("corebank.transactions.posted", "TXN-1");
        posted.markFailed("a transient failure from an earlier tick");
        when(repository.lockNextBatch(any())).thenReturn(List.of(posted));
        when(kafkaTemplate.send(eq("corebank.transactions.posted"), eq("TXN-1"), eq("{}")))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        relay.relay();

        assertThat(posted.getPublishedAt()).isNotNull();
        assertThat(posted.getLastError()).isNull();
    }

    @Test
    @DisplayName("a failed send leaves the row unpublished and records the attempt")
    void failedSendLeavesRowRetryable() {
        OutboxEvent changed = event("corebank.customers.changed", "cust-1");
        when(repository.lockNextBatch(any())).thenReturn(List.of(changed));
        when(kafkaTemplate.send(eq("corebank.customers.changed"), eq("cust-1"), eq("{}")))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker unreachable")));

        relay.relay();

        assertThat(changed.getPublishedAt()).isNull();
        assertThat(changed.getAttempts()).isEqualTo(1);
        assertThat(changed.getLastError()).contains("broker unreachable");
    }

    @Test
    @DisplayName("repeated failures keep incrementing attempts rather than resetting")
    void repeatedFailuresAccumulateAttempts() {
        OutboxEvent event = event("t", "k");
        when(repository.lockNextBatch(any())).thenReturn(List.of(event));
        when(kafkaTemplate.send(eq("t"), eq("k"), eq("{}")))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("still down")));

        relay.relay();
        relay.relay();
        relay.relay();

        assertThat(event.getAttempts()).isEqualTo(3);
        assertThat(event.getPublishedAt()).isNull();
    }

    @Test
    @DisplayName("one failing row in a batch does not stop the rest from being delivered")
    void oneFailureDoesNotBlockTheRestOfTheBatch() {
        OutboxEvent bad = event("t1", "k1");
        OutboxEvent good = event("t2", "k2");
        when(repository.lockNextBatch(any())).thenReturn(List.of(bad, good));
        when(kafkaTemplate.send(eq("t1"), eq("k1"), eq("{}")))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("boom")));
        when(kafkaTemplate.send(eq("t2"), eq("k2"), eq("{}")))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        relay.relay();

        assertThat(bad.getPublishedAt()).isNull();
        assertThat(good.getPublishedAt()).isNotNull();
    }

    @Test
    @DisplayName("an empty batch is a no-op, not an error")
    void emptyBatchDoesNothing() {
        when(repository.lockNextBatch(any())).thenReturn(List.of());
        relay.relay();
        // No exception, and nothing to assert on the (empty) batch -- the point is this doesn't throw.
    }
}
