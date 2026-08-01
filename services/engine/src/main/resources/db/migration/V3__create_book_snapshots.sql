-- Periodic full book state, so a seek can start near its target instead of at the
-- open. One row is everything needed to rebuild an OrderBook exactly: every price
-- level, every resting order, in queue order.
--
-- Reversible by db/undo/U3__create_book_snapshots.sql.

CREATE TABLE market.book_snapshots (
    symbol          text     NOT NULL,
    session_date    date     NOT NULL,
    -- seq of the last message applied to reach this state. The snapshot is the book
    -- AFTER that message, matching LOBSTER's own row semantics.
    seq             bigint   NOT NULL,
    timestamp_nanos bigint   NOT NULL,
    -- Encoding version of `image`. Bumped whenever the byte layout changes, so an
    -- old snapshot is rejected loudly instead of decoded into a plausible wrong book.
    format_version  smallint NOT NULL,
    -- Orders resting in the book at this point, for sanity checks against the image.
    resting_orders  bigint   NOT NULL,
    -- Compact binary book image; see docs/snapshot-format.md.
    image           bytea    NOT NULL,

    CONSTRAINT book_snapshots_seq_positive CHECK (seq >= 1),
    CONSTRAINT book_snapshots_resting_orders_not_negative CHECK (resting_orders >= 0),
    CONSTRAINT book_snapshots_pkey PRIMARY KEY (symbol, session_date, seq)
);

-- Seeking by wall position asks for "the newest snapshot at or before this time",
-- which is a descending index-only lookup on the leading key.
CREATE INDEX book_snapshots_seek_idx
    ON market.book_snapshots (symbol, session_date, timestamp_nanos DESC, seq DESC);
