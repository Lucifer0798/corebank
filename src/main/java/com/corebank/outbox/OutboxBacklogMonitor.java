package com.corebank.outbox;

import com.corebank.outbox.repository.OutboxBacklog;
import com.corebank.outbox.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * How far behind the outbox is, as two gauges, each tagged {@code kind}: {@code live} for events
 * about something happening now, {@code replay} for history re-sent by a replay or a search rebuild.
 *
 * <p>The relay retries a failed send forever and logs a WARN each time, which is right for not
 * losing events and useless for noticing that none are getting through. While Kafka is unreachable,
 * notifications, the search index and spending insights all fall silently behind. The oldest
 * waiting event's age is the number that says so: a busy outbox has many events, but a healthy one
 * never has an old one.
 *
 * <p>Live events only, for that. A replay's rows are old the moment they are written, since they
 * describe the past, and the relay sends them only when nothing live is waiting, so a rebuild of the
 * whole ledger reads as hours old while nothing is wrong. Counted together, CoreBankOutboxStuck fired
 * for every rebuild. The replay gauges show a rebuild's progress instead.
 *
 * <p>Measured on its own schedule rather than on every scrape, so Prometheus scraping every five
 * seconds does not mean a query every five seconds. Not tied to the relay's on/off switch: a relay
 * switched off by mistake is one of the things this should catch.
 */
@Component
public class OutboxBacklogMonitor {

    static final String WAITING = "corebank.outbox.waiting";
    static final String OLDEST_AGE = "corebank.outbox.oldest.waiting.age";

    private final OutboxEventRepository repository;
    private final Clock clock;
    private final Map<Boolean, AtomicLong> waiting = Map.of(false, new AtomicLong(), true, new AtomicLong());
    private final Map<Boolean, AtomicLong> oldestAgeSeconds = Map.of(false, new AtomicLong(), true, new AtomicLong());

    public OutboxBacklogMonitor(OutboxEventRepository repository, Clock clock, MeterRegistry meterRegistry) {
        this.repository = repository;
        this.clock = clock;
        // Zero until the first measurement. The alert needs the series to exist, and a restart
        // briefly reporting no backlog is corrected within one interval.
        for (boolean replay : new boolean[] {false, true}) {
            String kind = kind(replay);
            Gauge.builder(WAITING, waiting.get(replay), AtomicLong::get)
                    .description("Outbox events not yet sent to Kafka")
                    .tag("kind", kind)
                    .baseUnit("events")
                    .register(meterRegistry);
            Gauge.builder(OLDEST_AGE, oldestAgeSeconds.get(replay), AtomicLong::get)
                    .description("How long the oldest outbox event not yet sent to Kafka has waited, 0 when none wait")
                    .tag("kind", kind)
                    .baseUnit("seconds")
                    .register(meterRegistry);
        }
    }

    private static String kind(boolean replay) {
        return replay ? "replay" : "live";
    }

    @Scheduled(fixedDelayString = "${corebank.outbox.backlog-check-interval:30s}")
    public void measure() {
        // A kind with nothing waiting has no row, and reads as none waiting.
        Map<Boolean, OutboxBacklog> byKind = new HashMap<>();
        for (OutboxBacklog backlog : repository.backlog()) {
            byKind.put(backlog.replay(), backlog);
        }
        for (boolean replay : new boolean[] {false, true}) {
            OutboxBacklog backlog = byKind.get(replay);
            waiting.get(replay).set(backlog == null ? 0 : backlog.waiting());
            oldestAgeSeconds.get(replay).set(backlog == null || backlog.oldest() == null
                    ? 0
                    : Math.max(0, Duration.between(backlog.oldest(), clock.instant()).toSeconds()));
        }
    }
}
