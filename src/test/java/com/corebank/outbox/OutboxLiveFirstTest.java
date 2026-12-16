package com.corebank.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.corebank.outbox.domain.OutboxAggregateType;
import com.corebank.outbox.domain.OutboxEvent;
import com.corebank.outbox.repository.OutboxEventRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A replay waits behind live events, and is not sent at all once a live event has said more.
 *
 * <p>On 2026-12-10 a search rebuild re-sent 67,487 transactions through the outbox, oldest first, and
 * every posting made after it began waited about 45 minutes for all of them to go. The relay is off
 * in this suite and the database is shared, so these plant rows dated 2020, older than anything
 * another test writes, with keys no other test uses, and judge only those.
 */
@SpringBootTest
class OutboxLiveFirstTest {

    private static final Instant PLANTED = Instant.parse("2020-01-01T00:00:00Z");
    private static final String TOPIC = "corebank.transactions.posted";

    @Autowired private OutboxEventRepository repository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;

    private final List<UUID> planted = new ArrayList<>();
    private final String run = UUID.randomUUID().toString().substring(0, 8);

    @AfterEach
    void removePlanted() {
        planted.forEach(repository::deleteById);
    }

    private OutboxEvent plant(boolean replay, String topic, String key, long secondsAfterPlanted, boolean published) {
        OutboxEvent event = repository.save(replay
                ? OutboxEvent.replay(OutboxAggregateType.TRANSACTION, topic, run + "-" + key, "{}")
                : OutboxEvent.create(OutboxAggregateType.TRANSACTION, topic, run + "-" + key, "{}"));
        planted.add(event.getId());
        Timestamp at = Timestamp.from(PLANTED.plusSeconds(secondsAfterPlanted));
        jdbc.update("update outbox_event set created_at = ?, published_at = ? where id = ?",
                at, published ? at : null, event.getId());
        return event;
    }

    private List<UUID> claimOrder() {
        return transactions.execute(status -> repository.lockNextBatch(PageRequest.of(0, 100_000)).stream()
                .map(OutboxEvent::getId).filter(planted::contains).toList());
    }

    @Test
    @DisplayName("a live event is claimed before replays written before it, which keep their own order")
    void liveEventsGoFirst() {
        OutboxEvent first = plant(true, TOPIC, "REPLAY-1", 0, false);
        OutboxEvent second = plant(true, TOPIC, "REPLAY-2", 1, false);
        OutboxEvent third = plant(true, TOPIC, "REPLAY-3", 2, false);
        OutboxEvent live = plant(false, TOPIC, "LIVE", 60, false);

        assertThat(claimOrder()).containsExactly(live.getId(), first.getId(), second.getId(), third.getId());
    }

    @Test
    @DisplayName("a replay is superseded by a newer live event for its key, sent or not, and by nothing else")
    void onlyANewerLiveEventForTheSameKeySupersedes() {
        // Taken before the reversal; the live REVERSED event, already sent, says more.
        OutboxEvent beforeReversal = plant(true, TOPIC, "A", 0, false);
        plant(false, TOPIC, "A", 30, true);
        // Still waiting too, but it would go first, so the same applies.
        OutboxEvent beforePendingChange = plant(true, TOPIC, "B", 0, false);
        plant(false, TOPIC, "B", 30, false);
        // The live event came first; the replay, read after it, is as new as it.
        OutboxEvent afterLive = plant(true, TOPIC, "C", 30, false);
        plant(false, TOPIC, "C", 0, true);
        // Same key on another topic is another thing.
        OutboxEvent otherTopic = plant(true, TOPIC, "D", 0, false);
        plant(false, "corebank.customers.changed", "D", 30, true);
        // A newer replay is not news: both go, in order.
        OutboxEvent olderReplay = plant(true, TOPIC, "E", 0, false);
        plant(true, TOPIC, "E", 30, false);

        assertThat(repository.supersededReplays(List.of(beforeReversal.getId(), beforePendingChange.getId(),
                afterLive.getId(), otherTopic.getId(), olderReplay.getId())))
                .containsExactlyInAnyOrder(beforeReversal.getId(), beforePendingChange.getId());
    }
}
