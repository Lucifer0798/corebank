package com.corebank.outbox;

import com.corebank.config.CoreBankProperties;
import com.corebank.outbox.domain.OutboxEvent;
import com.corebank.outbox.repository.OutboxEventRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import org.hibernate.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Delivers durably-written outbox rows to Kafka. The only thing in this application that still
 * talks to Kafka directly -- {@code TransactionEventPublisher} and {@code CustomerEventPublisher}
 * now only write outbox rows (see {@code OutboxEventWriter}), so a broker outage delays delivery
 * rather than losing the event: an unpublished row just sits there until this next runs, however
 * many ticks that takes.
 *
 * <p>Each row's payload is already the exact JSON {@code OutboxEventWriter} serialized, so this
 * sends it as a raw string rather than re-encoding a typed object -- byte-identical to what the
 * old direct-send path produced, and it means a consumer never needs to know an outbox exists.
 *
 * <p>A tick claims batch after batch while they come back full, each in its own transaction, so a
 * backlog drains as fast as Kafka takes it and no row stays locked longer than one batch. One batch
 * a tick capped the relay at {@code batch-size} per {@code relay-interval}, 25 events a second,
 * whatever was waiting: below what the money-movement load test posts, and 45 minutes for the
 * 67,487 events a search rebuild re-sent on 2026-12-10. A tick stops at a short batch (nothing
 * left), at a failed send (the broker is struggling, and the next claim would be the same rows),
 * or after {@code drain-limit}, so it never runs on indefinitely.
 *
 * <p>A send failure is logged and left {@code publishedAt IS NULL} for the next tick to retry;
 * it does not fail the whole batch, and it does not stop the scheduler from running again. One
 * genuinely poisoned event (a payload no consumer could ever accept) would retry forever rather
 * than being quarantined -- an accepted limitation for this system's scale, not an oversight; see
 * the {@code attempts}/{@code last_error} columns for the operator-visible trail that would drive
 * a dead-letter cutoff if this ever needed one.
 *
 * <p>{@code corebank.outbox.relay-enabled: false} (the mocked-JWT suite's default, in
 * {@code src/test/resources/application.yml}) turns this off entirely, not just its schedule.
 * That suite's whole design point is needing no live Kafka; without this, every unpublished row
 * a test's transactions and customer changes created would retry every tick against an
 * unreachable broker for the rest of the JVM's life, each attempt blocking up to
 * {@code send-timeout}. It cost one test 22 seconds before this existed, once earlier tests in
 * the same run had left enough of a backlog behind. {@code CoreBankTestcontainersIT} runs against
 * a real broker, so it overrides this back to {@code true}.
 */
@Component
@ConditionalOnProperty(prefix = "corebank.outbox", name = "relay-enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxEventRepository repository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final CoreBankProperties.Outbox properties;
    private final TransactionOperations transactions;
    private final EntityManager entityManager;
    private final Clock clock;

    public OutboxRelay(OutboxEventRepository repository, KafkaTemplate<String, String> kafkaTemplate,
                        CoreBankProperties properties, TransactionOperations transactions,
                        EntityManager entityManager, Clock clock) {
        this.repository = repository;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties.outbox();
        this.transactions = transactions;
        this.entityManager = entityManager;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${corebank.outbox.relay-interval:2s}")
    public void relay() {
        Instant stopBy = clock.instant().plus(properties.drainLimit());
        Batch batch;
        do {
            batch = transactions.execute(status -> relayBatch());
        } while (batch.claimed() == properties.batchSize() && batch.failed() == 0
                && clock.instant().isBefore(stopBy));
    }

    /** How many rows one batch claimed, and how many of their sends failed. */
    private record Batch(int claimed, long failed) {}

    private Batch relayBatch() {
        // The batch's rows are marked sent or failed one by one, and unbatched that is one UPDATE
        // and one database round trip each at commit. Sent together, OutboxRelayIT drained 925 to
        // 1,241 events a second against 515 to 657 without. This session only; nothing else in the
        // application changes how it writes.
        entityManager.unwrap(Session.class).setJdbcBatchSize(properties.batchSize());
        List<OutboxEvent> batch = repository.lockNextBatch(PageRequest.of(0, properties.batchSize()));
        int claimed = batch.size();
        List<UUID> replays = batch.stream().filter(OutboxEvent::isReplay).map(OutboxEvent::getId).toList();
        Set<UUID> superseded = replays.isEmpty() ? Set.of() : repository.supersededReplays(replays);
        Predicate<OutboxEvent> isSuperseded = event -> event.isReplay() && superseded.contains(event.getId());
        batch.stream().filter(isSuperseded).forEach(event -> {
            event.markSuperseded();
            log.debug("Did not relay outbox event {}: a newer live event for {} supersedes it",
                    event.getId(), event.getEventKey());
        });
        batch = batch.stream().filter(isSuperseded.negate()).toList();
        // Fire every send in the batch before waiting on any of them. The producer pipelines
        // these onto the wire concurrently -- and, with idempotence on (the client default),
        // still preserves per-partition order even though nothing here waits between sends --
        // so a broker running at high latency costs roughly one round trip for the whole batch
        // instead of one full round trip per row, back to back.
        batch.stream().map(this::send).toList().forEach(this::await);
        return new Batch(claimed, batch.stream().filter(event -> event.getPublishedAt() == null).count());
    }

    private PendingSend send(OutboxEvent event) {
        return new PendingSend(event, kafkaTemplate.send(event.getTopic(), event.getEventKey(), event.getPayload()));
    }

    private void await(PendingSend pending) {
        OutboxEvent event = pending.event();
        try {
            pending.future().get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
            event.markPublished();
            log.debug("Relayed outbox event {} to {}", event.getId(), event.getTopic());
        } catch (ExecutionException | TimeoutException | InterruptedException | RuntimeException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            event.markFailed(ex.toString());
            log.warn("Could not relay outbox event {} to {} (attempt {}): {}",
                    event.getId(), event.getTopic(), event.getAttempts(), ex.toString());
        }
    }

    private record PendingSend(OutboxEvent event, CompletableFuture<SendResult<String, String>> future) {}
}
