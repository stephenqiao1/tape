-- Normalised market messages, one row per event, partitioned by time.
--
-- Columns mirror dev.tape.engine.model.MarketMessage, plus the symbol and session
-- the message belongs to, plus the venue window edge (see below).
--
-- Reversible by db/undo/U2__create_messages_hypertable.sql.

CREATE TABLE market.messages (
    symbol          text     NOT NULL,
    session_date    date     NOT NULL,
    -- Position in the source file. LOBSTER carries no sequence number of its own;
    -- this is assigned from file order and is unique only within a session.
    seq             bigint   NOT NULL,
    -- Nanoseconds after midnight, exact. Deliberately not an absolute instant:
    -- LOBSTER never states the time zone of that midnight (docs/data-format.md §9).
    timestamp_nanos bigint   NOT NULL,
    event_type      smallint NOT NULL,
    order_id        bigint   NOT NULL,
    shares          integer  NOT NULL,
    -- 1/10000 of a dollar. Signed because a trading halt overloads this column
    -- with a negative sub-code rather than a price.
    price_ticks     bigint   NOT NULL,
    -- 1 = buy limit order, -1 = sell limit order. Side of the RESTING order.
    side            smallint NOT NULL,

    -- --- venue window edge -------------------------------------------------------
    -- The deepest visible level of the extract at this message, carried per row.
    --
    -- This is not decoration and it is not derivable. A level-N LOBSTER extract is a
    -- windowed view whose message stream only contains events inside the window, so
    -- liquidity enters and leaves the deepest level with nothing to account for it.
    -- 5,423 of the sample's 400,391 messages cannot be applied to a book built from
    -- messages alone. Replay -- and therefore seeking -- is impossible without this.
    -- See docs/data-format.md §10.
    --
    -- Nullable: a feed that is not windowed has no edge, and must leave these unset
    -- rather than invent one.
    edge_ask_price_ticks bigint,
    edge_ask_shares      bigint,
    edge_bid_price_ticks bigint,
    edge_bid_shares      bigint,

    CONSTRAINT messages_event_type_known CHECK (event_type BETWEEN 1 AND 7),
    CONSTRAINT messages_side_known CHECK (side IN (1, -1)),
    CONSTRAINT messages_shares_not_negative CHECK (shares >= 0),
    CONSTRAINT messages_seq_positive CHECK (seq >= 1),
    CONSTRAINT messages_timestamp_not_negative CHECK (timestamp_nanos >= 0),
    -- The partitioning column has to be part of any unique constraint on a
    -- hypertable, so the natural key (symbol, session, seq) carries it too.
    CONSTRAINT messages_pkey PRIMARY KEY (symbol, session_date, timestamp_nanos, seq)
);

-- One chunk per hour of session time. A NASDAQ session is 6.5 hours, so a loaded
-- day is seven or eight chunks -- small enough to compress individually, few enough
-- that a seek touches one or two.
SELECT create_hypertable(
    'market.messages',
    'timestamp_nanos',
    chunk_time_interval => 3600000000000::bigint
);

-- Seeks read a contiguous seq range within one session; this is the access path.
CREATE INDEX messages_replay_idx ON market.messages (symbol, session_date, seq);

-- --- compression ----------------------------------------------------------------
-- Rows are immutable once a session is loaded, and the columns repeat heavily
-- (one symbol, one date, a handful of event types), so columnar compression pays.
ALTER TABLE market.messages
    SET (
        timescaledb.compress,
        timescaledb.compress_segmentby = 'symbol, session_date',
        timescaledb.compress_orderby = 'timestamp_nanos, seq'
    );

-- timestamp_nanos is an integer column, not a timestamptz, so TimescaleDB cannot
-- infer "now" and a compression policy needs one supplied.
--
-- These timestamps are nanoseconds after midnight, so the largest value any session
-- can hold is one day. Reporting a fixed end-of-day "now" therefore means exactly
-- "the session this chunk belongs to has finished" -- which is the intended policy:
-- compress a session's chunks once that session is over. It does not drift, and it
-- does not depend on the wall clock, which the repo does not let us read anyway.
CREATE FUNCTION market.session_end_nanos() RETURNS bigint
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
    AS $$ SELECT 86400000000000::bigint $$;

SELECT set_integer_now_func('market.messages', 'market.session_end_nanos');

-- Chunks more than an hour older than end-of-day: every chunk of a closed session.
SELECT add_compression_policy('market.messages', 3600000000000::bigint);
