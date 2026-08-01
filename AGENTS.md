# AGENTS.md

The contract for every session in this repository — human or agent. Read it before
changing anything. If a change would violate a rule here, stop and raise it rather
than working around it.

`tape` captures market data, reconstructs order books from it, and replays them.
The whole repository exists to make one thing true: **a book reconstruction is
reproducible.** Same input bytes, same output book, on any machine, at any time,
forever. Every rule below is downstream of that.

---

## 1. Layering: the book core is pure

`services/engine/src/main/java/dev/tape/engine/book/**` is the **order book core**.
It is pure. This is non-negotiable, and every future change must respect it.

Inside `dev.tape.engine.book` there is:

- **No Spring.** No `@Component`, `@Service`, `@Autowired`, `@Configuration`, no
  constructor injection, no framework types in signatures. The core does not know
  Spring exists and must compile if Spring is deleted from the build.
- **No I/O.** No files, no sockets, no HTTP, no database, no `System.out`,
  no `System.err`.
- **No logging.** No logger fields, no SLF4J, no `java.util.logging`. The core
  returns facts; a caller at the edge decides what is worth saying.
- **No clock access.** No `Instant.now()`, `System.currentTimeMillis()`,
  `System.nanoTime()`, `LocalDate.now()`. Time arrives as an argument.
- **No randomness.** No `Random`, no `UUID.randomUUID()`, no iteration over a
  `HashMap`/`HashSet` whose order can leak into output. Where ordering matters,
  use an ordered collection and say so in the type.
- **No global or static mutable state.** No caches keyed on "current" anything,
  no singletons, no lazily-initialised statics.
- **No environment access.** No `System.getenv`, no system properties, no locale-
  or timezone-sensitive formatting.

Everything the core needs is **passed in**. A timestamp is a parameter. A sequence
number is a parameter. A tick size is a parameter. A "now" is a parameter. If the
core seems to need something it cannot reach, that is the signal to widen a
parameter, never to reach out.

### Where everything else goes

| Layer                 | Package                   | May do                                                            |
| --------------------- | ------------------------- | ----------------------------------------------------------------- |
| Core (pure)           | `dev.tape.engine.book`    | Arithmetic and data structures. Nothing else.                     |
| Domain types (pure)   | `dev.tape.engine.model`   | Records, enums, value objects shared by core and edges.           |
| Ports (interfaces)    | `dev.tape.engine.port`    | Interface declarations only — no implementations.                 |
| Adapters (impure)     | `dev.tape.engine.adapter` | JDBC, file readers, vendor clients, clocks, ID generation.        |
| HTTP surface (impure) | `dev.tape.engine.api`     | Controllers, DTOs, serialization. Thin: parse, delegate, respond. |
| Wiring (impure)       | `dev.tape.engine.config`  | Spring configuration, beans, properties.                          |

Dependencies point **inward only**: `api` → `adapter` → `port` → `model` → `book`.
The core depends on nothing but `model` and the JDK. An import of a core class
from an outer layer is fine; the reverse is a defect.

Impurity lives at the edges and is injected as a parameter or a port:

```java
// wrong -- core reaches for the clock
Instant ts = Instant.now();

// right -- the edge reads the clock, the core is told
book.apply(event, receivedAt);
```

### Enforcing it

The purity rule is currently enforced by review and by the javadoc contract in
`dev/tape/engine/book/package-info.java`. Adding a static check (ArchUnit, or a
Gradle rule that fails on forbidden imports under `book/`) is welcome and is the
one dependency addition that needs no further justification.

---

## 2. Test policy

**Every behavioral change ships with a test, in the same commit.** Not a follow-up
commit, not a TODO. A change with no test is either not behavioral — say so in the
commit body — or it is not finished.

### Golden-file tests for book reconstruction

Book reconstruction is verified against **golden files**, not hand-written
expectations:

- Golden inputs and expected outputs live in
  `services/engine/src/test/resources/golden/<venue>/<case-name>/`.
- Each case is a pair: an input event log and the expected book state (or the
  expected sequence of states). Both are committed, both are reviewed.
- Keep them **small and readable**. A golden file nobody can read is a golden file
  nobody can review. Prefer a trimmed 200-line slice that exercises the edge case
  over a 2 GB capture that exercises nothing in particular.
- Bulk captures are **not** golden files. They live in `data/`, which is
  gitignored. If a test needs it, it is a golden file and it is committed.
- **Regenerating a golden file is a deliberate act.** When output changes, do not
  refresh the fixture to make the build green. Explain in the commit body what
  behavior changed and why the old expectation was wrong. A diff that only says
  "update goldens" will be rejected.
- A bug found in reconstruction becomes a new golden case reproducing it, added in
  the same commit as the fix.

### Never mock the book core

**The core is never mocked, stubbed, spied, or faked. Ever.** There is no reason
to: it is pure, so constructing it is free and running it is deterministic. Tests
call the real thing with real inputs and assert on real outputs.

If a test seems to need a mocked core, the actual problem is a layering violation —
something impure leaked inward. Fix the layering.

Mocking is fine at the edges (vendor HTTP clients, the database) where the real
thing is slow or nondeterministic.

### The rest of the policy

- Tests must be deterministic. No `sleep`, no wall-clock dependence, no reliance on
  hash iteration order, no network. A flaky test is a broken test and gets fixed or
  deleted, never retried.
- Test names state the behavior: `rejectsCrossedBookAfterGapFill`, not `test3`.
- `apps/web` tests use Vitest with Testing Library; assert on what a user sees
  (roles and text), not on component internals.
- The suite that must pass before any push:

  ```sh
  cd services/engine && ./gradlew build   # compiles, spotless, tests
  pnpm lint && pnpm test && pnpm build    # from the repo root
  ```

---

## 3. Commit style

**Conventional commits. One logical change per commit.**

```
<type>(<scope>): <summary in the imperative, lowercase, no trailing period>

<body: why, not what. wrap at 72 columns.>
```

Types: `feat`, `fix`, `perf`, `refactor`, `test`, `docs`, `build`, `ci`, `chore`.
Scopes: `engine`, `book`, `web`, `infra`, `ci`, `docs`, or a package name.

```
feat(book): apply price-level deletes on gap fill
fix(book): keep depth stable when a delete arrives twice
test(book): add golden case for crossed book at open
build(engine): pin palantir-java-format to 2.68.0
```

Rules:

- **One logical change per commit.** A rename and a behavior change are two
  commits. A dependency bump and the code that uses it are two commits. If the
  summary needs an "and", split it.
- Every commit builds and passes tests on its own. No "fix the build" follow-ups.
- Breaking changes get a `!` (`feat(book)!: ...`) and a `BREAKING CHANGE:` footer.
- Never mix formatting-only churn with logic. Run `./gradlew spotlessApply` and
  `pnpm format` in their own `chore(format)` commit if needed.
- The body explains **why**. The diff already shows what.

---

## 4. Naming and package conventions

### Java

- Base package `dev.tape.engine`; sub-packages per the layering table above. Package
  names are singular and lowercase: `book`, `model`, `port`, `adapter`, `api`,
  `config`.
- Classes `PascalCase`, methods and fields `camelCase`, constants
  `UPPER_SNAKE_CASE`. No Hungarian prefixes, no `I` on interfaces, no `Impl`
  suffix — name the implementation for what it is (`PostgresTradeStore`, not
  `TradeStoreImpl`).
- Ports are named for the capability (`TradeStore`, `EventSource`, `Clock`), not
  the technology. The technology names the adapter.
- Immutable value types are `record`s. Prefer them over classes with getters.
- **Money and prices are never `double` or `float`.** Use scaled integers (`long`
  ticks) in the core; `BigDecimal` only at the edges where a human or a vendor
  string is involved. A `double` price in a diff is a blocking review comment.
- Units belong in the name: `priceTicks`, `qtyLots`, `timestampNanos`,
  `latencyMicros`. A bare `price` or `size` is ambiguous and will be questioned.
- Test classes are `<ClassUnderTest>Test`; golden-file suites are
  `<Thing>GoldenTest`.
- Formatting is `spotless` + palantir-java-format. Do not hand-format; run
  `./gradlew spotlessApply`. Never disable a compiler warning globally — the build
  is `-Werror` on purpose; suppress at the narrowest scope with a comment saying
  why.

### TypeScript

- Components `PascalCase` in `PascalCase.tsx`; hooks `useThing` in `useThing.ts`;
  everything else `kebab-case.ts`.
- Named exports. Default exports only where a framework demands one.
- `strict` is on, plus `noUncheckedIndexedAccess` and
  `exactOptionalPropertyTypes`. Do not relax a compiler flag to make code compile.
  `any` is banned by lint; `as` casts need a comment justifying them.
- Tests sit next to the code as `<name>.test.tsx`.

### Everywhere

- SQL: `snake_case`, plural table names, in the `market` schema. Timestamps are
  `timestamptz` and always UTC.
- Files and directories in `data/`: `data/<venue>/<symbol>/<yyyy-mm-dd>/`.
- No abbreviations that are not already industry standard on a trading desk
  (`bbo`, `nbbo`, `mbo`, `mbp` are fine; `bkRcn` is not).

---

## 5. AI-generated code review checklist

Agent-written code is held to a higher bar than human-written code, because it is
produced faster than it can be read and it is confidently wrong in ways humans are
not. **A human must personally verify every item below before merging.** "The tests
passed" is not verification — the agent may have written the tests too.

Sign-off means a person checked these, not that CI was green.

- [ ] **Correctness against golden data.** The change was run against the golden
      fixtures and the output was inspected — not just "the suite is green". If a
      golden file changed, the human understands _why the old expectation was
      wrong_ and agrees with the new one. If a golden file was added, the human
      checked that it actually reproduces the case it claims to. Any golden file
      that was deleted or loosened is a blocker until explained.
- [ ] **No silent exception swallowing.** No empty `catch`. No `catch` that only
      logs and continues past a corrupted book. No swallowed `InterruptedException`
      without re-interrupting. No `Optional.empty()` or `null` returned in place of
      a failure the caller cannot detect. In reconstruction, a dropped event is
      data corruption, not a warning — it must surface, not be absorbed.
- [ ] **No unbounded collections.** Every accumulating structure has a documented
      bound or an eviction policy: replay buffers, per-symbol maps, dedup sets,
      retry queues, caches, and anything named `history` or `all*`. A full trading
      day of ticks will find any unbounded growth. Unbounded queues between threads
      and unbounded result sets from SQL count here too.
- [ ] **No new dependencies without justification.** Every added library, plugin,
      or transitive-pulling change needs a written reason in the commit body:
      what it does, why the JDK or existing deps cannot, and what it costs. Agents
      add dependencies casually. Reject anything that replaces ~30 lines of
      obvious code, and reject anything at all inside `dev.tape.engine.book`.
- [ ] **Purity of the core is intact.** Diff every file under `book/` against
      section 1. Look specifically for a sneaked-in logger, an `Instant.now()`, or
      a Spring annotation.
- [ ] **The tests actually test something.** Assertions are on real values, not
      `assertNotNull` or `assertTrue(true)`. No test asserts only that a mock was
      called. Deleting the implementation would make them fail.
- [ ] **No invented facts.** Vendor field names, protocol semantics, wire formats,
      and API signatures were checked against the actual spec or library — not
      accepted because they looked plausible.
- [ ] **Numeric types.** No `double`/`float` for prices or quantities. No silent
      narrowing, no unchecked `int` overflow in a sequence number or a running sum.
- [ ] **Concurrency.** Any shared mutable state crossing threads is either
      immutable, confined, or explicitly guarded — and the reasoning is written
      down. `ConcurrentHashMap` is not a concurrency design.
- [ ] **Scope.** The diff does what the task asked and nothing else. No opportunistic
      refactors, no drive-by reformatting, no unrelated dependency bumps riding
      along. Anything extra gets its own commit or gets removed.

---

## 6. Repository map

```
tape/
  services/engine/     Java 21 + Spring Boot 3, Gradle Kotlin DSL. The book core lives here.
  apps/web/            React 18 + TypeScript + Vite. Viewer UI.
  infra/               docker-compose.yml, Postgres + TimescaleDB bootstrap SQL.
  data/                Downloaded market data. Gitignored. Never a test input.
  docs/                Architecture notes and decision records.
```

Java tooling is Gradle only; JS tooling is pnpm only. They do not invoke each other
and CI runs them as independent jobs.
