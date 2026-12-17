-- Replayed events wait behind live ones.
--
-- Rebuilding search, or the admin replay, re-sends history through the outbox: on a fresh
-- OpenSearch, the whole ledger. The relay sent oldest first, so every posting made after a replay
-- began waited for all of it: 67,487 events on 2026-12-10, about 45 minutes in which search,
-- insights and notifications heard about new postings late. Now the relay takes live events first
-- and replays only when no live event is waiting (OutboxEventRepository.lockNextBatch).
--
-- Existing rows count as live: the column did not exist when they were written, and sending them
-- in the order they were written is what the relay has always done.
ALTER TABLE outbox_event ADD COLUMN replay BOOLEAN NOT NULL DEFAULT FALSE;

-- The relay's query is now "unpublished rows, live before replay, oldest first". Still led by
-- published_at, which retention's "published before" delete also uses (see V25).
DROP INDEX idx_outbox_event_unpublished;
CREATE INDEX idx_outbox_event_unpublished ON outbox_event (published_at, replay, created_at);

-- Sent out of order, a replay could overwrite something newer: a replay of a transaction taken
-- before its reversal, sent after the live REVERSED event. So the relay drops a replay whose key
-- already has a newer live event (OutboxEventRepository.supersededReplays), which looks rows up
-- by key.
CREATE INDEX idx_outbox_event_key ON outbox_event (event_key, topic);
