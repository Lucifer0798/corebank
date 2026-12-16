package com.corebank.outbox.repository;

import java.time.Instant;

/**
 * How many events of one kind, live or replayed, are still waiting to reach Kafka, and when the
 * oldest of them was written.
 */
public record OutboxBacklog(boolean replay, long waiting, Instant oldest) {
}
