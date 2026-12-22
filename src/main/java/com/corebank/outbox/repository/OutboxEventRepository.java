package com.corebank.outbox.repository;

import com.corebank.outbox.domain.OutboxEvent;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

    /**
     * The rows {@link com.corebank.outbox.OutboxRelay} works on next: live events oldest first, then
     * replays oldest first, row-locked for the caller's transaction. Live first so a replay of the
     * whole ledger, which a search rebuild sends, does not hold up postings made while it drains;
     * sending oldest first held them up about 45 minutes on 2026-12-10. {@code SKIP LOCKED} (Hibernate's {@code -2} lock-timeout
     * magic value) is what makes this safe if this application is ever scaled to more than one
     * replica: two relays polling at once claim disjoint batches instead of blocking on, or
     * double-sending, each other's rows.
     *
     * <p>{@code publishedAt} is null in every row here, so sorting by it first changes nothing about
     * the order. It is there for the index, which starts with it: Postgres does not take
     * {@code IS NULL} as fixing a column's value, and without it sorted everything waiting for each
     * batch: 69 ms to claim one and mark it sent, against 3 ms, with 72,608 rows waiting.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("SELECT e FROM OutboxEvent e WHERE e.publishedAt IS NULL "
            + "ORDER BY e.publishedAt ASC, e.replay ASC, e.createdAt ASC")
    List<OutboxEvent> lockNextBatch(Pageable pageable);

    long countByPublishedAtIsNull();

    /**
     * Of these replays, the ones a newer live event for the same topic and key has superseded,
     * whether that event has been sent yet or not. Each event carries the whole of its key's
     * state, so the newer one says everything the replay would, and sending the replay after it
     * would put older state back: a replay of a transaction taken before its reversal, arriving
     * after the live REVERSED event. Since live events go first, that order is the normal one.
     */
    @Query("SELECT r.id FROM OutboxEvent r WHERE r.id IN :ids AND r.replay = true AND EXISTS ("
            + "SELECT 1 FROM OutboxEvent l WHERE l.eventKey = r.eventKey AND l.topic = r.topic "
            + "AND l.replay = false AND l.createdAt > r.createdAt)")
    java.util.Set<java.util.UUID> supersededReplays(@org.springframework.data.repository.query.Param("ids") java.util.Collection<java.util.UUID> ids);

    /**
     * One statement, so each kind's count and oldest agree. A row per kind that has anything
     * waiting: none at all when nothing waits.
     */
    @Query("SELECT new com.corebank.outbox.repository.OutboxBacklog(e.replay, COUNT(e), MIN(e.createdAt)) "
            + "FROM OutboxEvent e WHERE e.publishedAt IS NULL GROUP BY e.replay")
    List<OutboxBacklog> backlog();
}
