# tape

Market data capture, order book reconstruction, and replay.

This is a scaffold: the structure, tooling, and CI are in place; the engine has no
domain logic yet.

> **Read [AGENTS.md](AGENTS.md) before changing anything.** It is the contract for
> this repository — the purity rule for the book core, the test policy, and the
> review checklist for agent-written code.

## Layout

```
services/engine/     Java 21 + Spring Boot 3 (Gradle Kotlin DSL)
apps/web/            React 18 + TypeScript + Vite
infra/               docker-compose.yml, TimescaleDB bootstrap SQL
data/                downloaded market data (gitignored)
docs/                architecture notes
```

## Prerequisites

- JDK 21 (the Gradle toolchain is pinned to 21; the wrapper is committed, so no
  Gradle install is needed)
- Node 20+ and pnpm 11 (`corepack enable` picks the version from `packageManager`)
- Docker, for the database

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

## Web

```sh
pnpm install         # from the repo root
pnpm dev             # vite dev server on :5173
pnpm test            # vitest
pnpm lint            # eslint + prettier --check
pnpm build           # tsc -b && vite build
pnpm format          # prettier --write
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

## CI

`.github/workflows/ci.yml` runs four independent jobs: the Gradle build and test,
plus `pnpm lint`, `pnpm test`, and `pnpm build`. Everything CI runs, you can run
locally with the commands above.
