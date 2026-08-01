# Book snapshot format

The byte layout of `market.book_snapshots.image`, written and read by
`dev.tape.engine.adapter.BookImageCodec`.

## Why a snapshot exists

Seeking to an arbitrary point in a session by replaying from message zero costs
the whole day every time someone drags a scrubber. A snapshot every N messages
turns that into "restore the nearest one, replay the gap", so the cost is bounded
by the snapshot interval instead of by how late in the day you are looking.

For that to be **exact**, a snapshot has to be the book, not a picture of it. An
aggregated top-of-book view loses time priority and loses order ids, and the very
next cancel arrives by order id. So the image carries every resting order, in
queue order, on every level.

## Why not a general-purpose format

JSON, Protobuf and Java serialization were all rejected, for the same reason in
different proportions: this blob is written 40 times per session, read on the hot
path of every seek, and never crosses a language boundary. It is worth ~150 lines
of hand-rolled varint code to get 200-byte snapshots with no dependency, no schema
registry, and a decode that is a tight loop over a byte array.

Java serialization additionally couples the on-disk layout to class shape, which
would make renaming a private field a data migration. The rule in `AGENTS.md` §5
about not adding dependencies casually cuts both ways: the JDK can do this.

## Layout

All integers are LEB128 varints, little-endian groups of seven bits with the high
bit as a continuation flag. Signed values are zigzag-mapped first
(`(n << 1) ^ (n >> 63)`), so small negatives cost one byte rather than ten.

```
image        := magic version unmatched nextSyntheticId side(bids) side(asks)

magic        := "TAPEBK"            6 bytes, ASCII
version       := uvarint             format version; 1 today
unmatched     := svarint             count of reductions that named an unknown order
nextSyntheticId := svarint           next id to hand an unattributed pool; always negative

side         := levelCount level*
levelCount   := uvarint
level        := priceDelta orderCount order*
priceDelta   := svarint              this level's price minus the previous level's
orderCount   := uvarint
order        := idDelta shares
idDelta      := svarint              this order's id minus the previous order's, within the level
shares       := uvarint
```

Levels appear best-price-first: bids descend, asks ascend. Orders appear in queue
order, front first — that ordering _is_ time priority, so it is load-bearing, not
incidental.

### What the deltas buy

Prices within a side move by a tick or two per level, so `priceDelta` is almost
always one byte instead of eight. Order ids issued around the same time are
numerically close, so `idDelta` is usually one or two bytes. Because bids descend,
their deltas are negative — which is exactly what zigzag is for.

Measured on the AAPL 2012-06-21 session at interval 10,000: **41 snapshots,
8,204 bytes total, ~200 bytes each.** Snapshots are small mostly because a
windowed feed bounds the book to about ten levels a side, but the encoding is
what keeps a level down to a handful of bytes.

### Pool orders

A negative `orderId` marks unattributed volume — liquidity resting before the feed
began, which no message describes (see [data-format.md](data-format.md) §10).
Venue order ids are non-negative and `MarketMessage` rejects anything else, so the
sign is an unambiguous discriminator that costs no extra bytes.

### The two counters

`unmatched` and `nextSyntheticId` are book state, not statistics, and both must
survive a round trip.

`nextSyntheticId` is the subtle one. A restored book keeps minting pool ids from
where the original stopped. If it restarted at −1, a book restored mid-session and
a book replayed from the open would hand different ids to the same later events,
their images would stop matching, and the seek correctness test would fail for a
reason that has nothing to do with the book being wrong.

## Versioning

`version` is stored in the blob **and** in `book_snapshots.format_version`. A
decoder that meets a version it does not know throws rather than reading an old
layout as though it were current — which would produce a plausible, wrong book,
the worst possible outcome here.

Bump `BookImageCodec.FORMAT_VERSION` on any layout change and rebuild snapshots.
They are derived data: rebuilding a session takes about half a second.

## Guarantees

- **Deterministic.** The same book always encodes to the same bytes. That is what
  lets a test assert two books are identical by comparing images byte for byte,
  and it is why nothing here iterates a `HashMap`.
- **Total.** Every book that can exist can be encoded and decoded back to an equal
  book. `BookImageCodec` round-trip tests cover empty books, pooled levels,
  partially filled orders and the counters.
- **Self-describing enough to fail loudly.** Wrong magic, unknown version,
  truncation and trailing bytes are all rejected explicitly.
