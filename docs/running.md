# Running it

Every command, in the order you would need them: prerequisites, market data, the
engine, the database, the whole stack in Docker, the end-to-end and load suites,
and what CI runs.

The three-command quickstart is in the [README](../README.md). This is the rest.

## Prerequisites

- JDK 21 (the Gradle toolchain is pinned to 21; the wrapper is committed, so no
  Gradle install is needed)
- Node 20+ and pnpm 11 (`corepack enable` picks the version from `packageManager`)
- Docker, for the database

## Market data

```sh
./scripts/fetch-data.sh                 # LOBSTER AAPL 2012-06-21 level 10 -> data/raw/
./scripts/fetch-data.sh --official-only # refuse the mirror fallback
./scripts/fetch-data.sh --force         # re-download and re-verify
```

Downloads roughly 110 MB into `data/raw/nasdaq/AAPL/2012-06-21/` and verifies
SHA-256 before anything lands there. Nothing is written if a digest does not
match.

The free sample is **no longer publicly downloadable** — LOBSTER now gates it
behind trial registration, and their server answers `200 OK` with an HTML page for
every path, so an unchecked download silently writes a web page. The script
detects that and falls back to a checksum-pinned mirror; see
[data-format.md](data-format.md) for the full provenance story and for
the field-by-field format reference.

The engine's tests do **not** read `data/` — they use a committed golden prefix
under `services/engine/src/test/resources/golden/`. One extra local-only test
parses the full file when it is present, and is skipped otherwise.

### Binary ITCH

```sh
./scripts/fetch-itch.sh                 # NASDAQ TotalView-ITCH 5.0 2019-12-30 -> data/raw/itch/
python3 scripts/itch-golden.py          # regenerate the committed ITCH fixtures from it
```

A SHA-256-pinned 821 MB prefix of NASDAQ's own archive, covering 03:04 to 09:46
Eastern — the administrative preamble, the pre-market, the open and sixteen
minutes of continuous trading. Both formats sit behind the same
[`MessageSource`](services/engine/src/main/java/dev/tape/engine/ingest/MessageSource.java)
cursor, so the book, the detectors and the replay engine see identical events from
either.

The binary path decodes **100.3 million messages/sec** and allocates **zero bytes
per message**; the LOBSTER CSV path decodes 7.5 million rows/sec at 211 bytes per
row. See [itch-format.md](itch-format.md) for the field reference, the
48-bit timestamp, what the format leaves out and how all of it was verified.

## Engine

```sh
cd services/engine
./gradlew build          # compile + spotless check + tests
./gradlew test           # tests only
./gradlew spotlessApply  # format Java
./gradlew bootRun        # serve on :8080
```

```sh
curl localhost:8080/health
# {"status":"ok"}
```

If `./gradlew` picks the wrong JDK, point it at 21 explicitly:

```sh
JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew build   # macOS
```

## Database

```sh
cd infra
docker compose up -d
docker compose ps          # wait for "healthy"
docker compose down        # stop
docker compose down -v     # stop and delete the volume
```

Defaults are `tape`/`tape`/`tape` on port 5432; override with `POSTGRES_USER`,
`POSTGRES_PASSWORD`, `POSTGRES_DB`, `POSTGRES_PORT`.

`infra/init/001_init.sql` runs **once**, against an empty volume. Editing it does
not re-run it — recreate the volume or write a migration.

## Full stack

```sh
scripts/stack.sh up        # build artifacts, build images, start, wait until ready
scripts/stack.sh down      # stop, keep the ingested session
scripts/stack.sh clean     # stop and delete the database volume
scripts/stack.sh logs      # follow the engine
```

Four containers: TimescaleDB, a one-shot loader that ingests the session and scans
it for alerts, the engine on `:8080`, and the viewer on `:5173`. The viewer's port
is not arbitrary — `:5173` is the origin the engine allow-lists by default, so the
stack works with no CORS or WebSocket-origin configuration at all.

The images copy pre-built artifacts rather than building inside Docker, so
`docker compose --profile stack up` on its own is not enough; `scripts/stack.sh` is
the half that produces the jar and the bundle first. Plain `docker compose up -d`
still starts only the database, which is what you want when running the engine from
Gradle.

## End-to-end and load

```sh
scripts/stack.sh up
pnpm e2e                   # 13 browser tests against the running stack
pnpm load                  # 20 concurrent replays at 100x
```

The browser suite asserts the rendered ladder against `e2e/fixtures/golden-book.json`,
which is derived from the vendor's own orderbook file by `e2e/scripts/make-golden.mjs`
— not from anything this repository computed, because a golden built from the engine's
output would pass however wrong the engine was.

The load test reports CPU, heap, and dropped frames, and exits non-zero on any drop.
Tune it with `LOAD_SESSIONS`, `LOAD_SPEED`, `LOAD_SECONDS`.

Neither is part of `pnpm test`, which stays the fast unit suite that needs nothing
running.

## Observability

```sh
curl localhost:8080/actuator/health/readiness
curl localhost:8080/actuator/prometheus | grep '^tape_'
```

Four operations carry a span and a timer from the same instrumentation point:
`tape.ingest` (with `tape.ingest.messages` and `tape.ingest.snapshots` beneath it),
`tape.seek`, `tape.detect` and `tape.narrate` (with `tape.narrate.provider` beneath
it). Plus counters for frames sent, frames dropped and rate-limited requests, and a
gauge for active replays.

Traces stay in the process unless you turn export on:

```sh
TAPE_OTLP_EXPORT_ENABLED=true OTEL_EXPORTER_OTLP_ENDPOINT=http://collector:4318/v1/traces
```

Ingest and detect run in the one-shot loader, so their meters live and die with that
container — the spans are the durable record of those two, not the metrics.

The actuator exposes **health and prometheus only**. That is an allow-list rather
than a default; `docs/security.md` explains why the wildcard would have been a
credential leak.

## CI

`.github/workflows/ci.yml` runs six independent jobs, all in parallel: the Gradle
build and test, `pnpm lint`, `pnpm test`, `pnpm build`, the e2e typecheck, and the
full compose stack with the browser and load suites. Wall clock is bounded by the
slowest job rather than their sum. Everything CI runs, you can run locally with the
commands above.
