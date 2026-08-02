/**
 * The frame examples from `docs/protocol.md` §4, verbatim.
 *
 * Copied as raw strings rather than as objects on purpose. The document is the contract, the
 * server asserts these same bytes in `JsonFrameCodecTest`, and a client that parses a
 * hand-tidied object graph would not notice a field the server actually spells differently.
 * Anything that drifts here fails on both sides of the wire.
 */

export const SNAPSHOT_JSON = `{
  "type": "SNAPSHOT",
  "frameSeq": 1,
  "sessionTimestampNanos": 34200000000000,
  "seq": 1,
  "depth": 2,
  "bids": [
    { "priceTicks": 5853300, "shares": 100 },
    { "priceTicks": 5853200, "shares": 300 }
  ],
  "asks": [{ "priceTicks": 5853400, "shares": 200 }]
}`;

export const DELTA_JSON = `{
  "type": "DELTA",
  "frameSeq": 2,
  "sessionTimestampNanos": 34200500000000,
  "seq": 4812,
  "messages": 1204,
  "changes": [
    { "side": "BUY", "priceTicks": 5853300, "shares": 500 },
    { "side": "SELL", "priceTicks": 5853400, "shares": 0 }
  ]
}`;

export const TRADES_JSON = `{
  "type": "TRADES",
  "frameSeq": 3,
  "sessionTimestampNanos": 34200500000000,
  "omitted": 0,
  "trades": [
    {
      "seq": 4810,
      "timestampNanos": 34200499000000,
      "priceTicks": 5853300,
      "shares": 100,
      "aggressorSide": "SELL",
      "hidden": false
    },
    {
      "seq": 4811,
      "timestampNanos": 34200499500000,
      "priceTicks": 5853350,
      "shares": 50,
      "aggressorSide": "BUY",
      "hidden": true
    }
  ]
}`;

export const ALERT_JSON = `{
  "type": "ALERT",
  "frameSeq": 4,
  "sessionTimestampNanos": 34201000000000,
  "seq": 5003,
  "rule": "quote-stuffing",
  "severity": "WARNING",
  "summary": "412 messages in 50 ms"
}`;

export const STATE_JSON = `{
  "type": "STATE",
  "frameSeq": 5,
  "sessionTimestampNanos": 34201000000000,
  "sessionId": "8f14e45f-ea8f-4b47-9b2a-1c0f5d7e3a21",
  "symbol": "AAPL",
  "sessionDate": "2012-06-21",
  "state": "PLAYING",
  "speed": 10.0,
  "positionNanos": 34201000000000,
  "firstTimestampNanos": 34200000000000,
  "lastTimestampNanos": 57600000000000,
  "seq": 5003,
  "messagesReplayed": 5002,
  "messagesPerSecond": 1000,
  "droppedFrames": 0,
  "lagging": false,
  "tickIntervalNanos": 50000000,
  "depth": 10
}`;
