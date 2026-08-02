# Security

What was checked, what was found, what was changed, and — the part that matters most — what this
system does **not** defend against.

This is a replay and surveillance tool for historical market data. It holds no personal data, no
positions and no money. Its two genuinely sensitive assets are **the API keys** it may be given for
the narrative layer and **the availability** of a process that serves live sockets. Everything
below is scoped to those.

The threat model is: **an untrusted browser on a network that can reach the engine.** Not a
determined attacker with a botnet, and not an insider with database credentials — the controls here
would not stop either, and saying otherwise would be worse than saying nothing.

---

## 1. Credentials

### Checked

| Check                                      | Result                                                                                                             |
| ------------------------------------------ | ------------------------------------------------------------------------------------------------------------------ |
| Any credential committed to the repository | None. `git ls-files` scanned for `sk-ant-*`, `sk-proj-*`, `AKIA…`, PEM private keys and Slack tokens — no matches. |
| Any credential in `application.yml`        | None. Pinned by `ActuatorExposureTest.containsNoApiKey`.                                                           |
| Any credential reachable by the browser    | None. The built bundle contains no key-shaped string, and no API DTO has a field that could carry one.             |
| `.gitignore` covers `data/` and `.env*`    | Yes, with `!.env.example` allowed through.                                                                         |

### How keys are handled

`ANTHROPIC_API_KEY` and `OPENAI_API_KEY` are read in exactly one place —
`config/NarrativeConfiguration` — and handed straight to the HTTP adapter that uses them.

The important consequence is what does _not_ happen: `NarrativeConfig`, the record bound from
`application.yml`, holds no key. A value type that carries a secret is a value type that eventually
ends up in a log line, a test fixture, or a `toString()` on an error page, and none of those are
places a key can be taken back from.

Nothing in the API surface exposes provenance beyond provider and model name. `NarrativeView`
carries `provider`, `model`, token counts and cost; a reviewer can see which model wrote a
sentence, and that is all.

### Changed

Nothing. This was already the shape; the checks above are the evidence.

---

## 2. The actuator surface

### Found and fixed

Adding `spring-boot-starter-actuator` for Prometheus metrics is the change in this round that
carried the most risk, and it is the one that would have been easy to get wrong. The default web
exposure is `health` only — but the _tempting_ setting, and the one most examples show, is
`include: "*"`.

That would have exposed `/actuator/env` and `/actuator/configprops`, both of which print resolved
configuration. **This process resolves API keys from its environment.** A wildcard here would have
put a credential one unauthenticated `GET` away.

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,prometheus # an allow-list, never "*"
  endpoint:
    health:
      show-details: never
```

`ActuatorExposureTest` pins all of it: the allow-list is exactly `health` and `prometheus`, the
value never contains `*`, health detail is `never`, and trace export is off by default. Asserted
against the configuration file rather than by probing a running context — the configuration is the
control, and a context test would only prove things about the endpoints this build happens to have
on its classpath, saying nothing about the one a starter adds next month.

Verified against the running stack:

```
GET /actuator/health      {"status":"UP","groups":["liveness","readiness"]}   -- no component detail
GET /actuator/env         404
GET /actuator/prometheus  200
```

### Accepted, and worth knowing

`/actuator/prometheus` is **unauthenticated**. It carries no secrets, but it does describe the
process: heap, thread counts, request timings, how many replays are running. On anything public,
bind the management endpoints to a separate port (`management.server.port`) reachable only from an
ops network. That is a deployment decision, so it is documented rather than hard-coded.

---

## 3. WebSocket origin validation

### Checked, and now tested

`/ws/replay/{symbol}/{date}` validates `Origin` against an allow-list
(`tape.replay.allowed-origins`, default `http://localhost:5173`). It was already doing this; what
was missing was a test, and this is the control most worth having one.

**A WebSocket handshake is not subject to CORS.** A browser sends it and reads the reply regardless
of origin, so the `Origin` header has to be checked by the server or it is not checked at all. The
asymmetry is what makes this dangerous: a wrongly-configured deployment refuses a foreign page's
`POST` and happily streams it market data over a socket. This repository has already been bitten by
the mirror image of that asymmetry — a missing CORS configuration once left every transport control
silently dead in a browser while frames streamed perfectly.

Two tests now, and both are needed:

- `refusesAWebSocketFromAnOriginThatIsNotAllowed` — a handshake from `http://evil.example` fails
  with **403**, asserted from the handshake exception's response status rather than its message. A
  message-text assertion would have passed for any handshake failure, including the endpoint being
  absent.
- `acceptsAWebSocketFromTheAllowedOrigin` — without this, the first test would pass just as well
  against an endpoint that refused everybody.

Non-browser clients (`websocat`, the JDK client, the load test) send no `Origin` and are
unaffected. That is deliberate and is not a bypass of anything: origin is a browser control, and a
process that can open a raw socket was never constrained by it.

---

## 4. SQL

### Checked

| Check                                               | Result                                                                                          |
| --------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| Any `Statement` where a `PreparedStatement` belongs | None. Every one of the 20 SQL strings in `main` is a constant bound through `prepareStatement`. |
| Any SQL built by concatenation or `String.format`   | None. The only `+` next to a SQL keyword is an exception message.                               |
| Parameters bound positionally                       | Yes, throughout — `setString`, `setLong`, `setObject`.                                          |

### The one path that is not a prepared statement

Ingest uses `COPY … FROM STDIN` for throughput, and a COPY stream is text, not parameters. Every
field written into it is an integer, an ISO date, or a ticker; the only field that is not
numeric-by-construction is the symbol, and it is validated before it reaches the buffer:

```java
if (symbol.indexOf('\t') >= 0 || symbol.indexOf('\\') >= 0 || symbol.indexOf('\n') >= 0) {
    throw new IllegalArgumentException("symbol is not COPY-safe: " + symbol);
}
```

Rejecting rather than escaping is the right call here: a symbol containing a tab is not a symbol,
and silently rewriting one would produce a session under a name nobody asked for.

Worth being precise about the reachability: the symbol comes from a CLI argument on the ingest
path, not from an HTTP request, so this is defence in depth rather than a live injection surface.
It is checked anyway because the day someone adds an ingest endpoint, this is the code that will
already be there.

### Changed

Nothing. The audit is the deliverable.

---

## 5. Rate limits on the control endpoints

### Added

`POST /api/replay/{sessionId}/command` and `GET /api/replay/{sessionId}` are unauthenticated by
design: **a replay is addressed by an unguessable UUID handed out over its own socket.** The id is
the capability. That is a reasonable model for this system — the replay it names is a public
historical session, so the worst an id gets you is control of somebody's playback — but it means
the only thing between the endpoint and a loop is arithmetic.

`ControlRateLimitFilter` is a token bucket per remote address, registered at
`HIGHEST_PRECEDENCE` so a refusal costs nothing:

| Setting               | Default | Why                                                                                                                                                                 |
| --------------------- | ------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `permits-per-second`  | 20      | A viewer at rest sends nothing; a user dragging a scrubber sends a handful a second. Far above honest use, far below what it takes to occupy a request thread pool. |
| `burst`               | 40      | Two seconds' worth. A drag legitimately emits a burst, and a flat per-second limit would reject the honest case while barely inconveniencing a loop.                |
| `max-tracked-clients` | 10 000  | A bound, not a threshold — see below.                                                                                                                               |

Refused requests get **429** with `Retry-After: 1`, so a well-behaved client backs off instead of
tightening its loop, and increment `tape_api_rate_limited_requests_total`.

Three decisions inside it worth defending:

**The key is the socket's peer address, never `X-Forwarded-For`.** A forwarded header is
caller-controlled unless a trusted proxy is known to rewrite it, and honouring it would hand every
client a way to opt out of the limit by setting one. Tested.

**Past `max-tracked-clients` the filter stops minting buckets and lets requests through.** This
looks backwards and is deliberate: a rate limiter that the traffic it is limiting can turn into a
memory leak has made the problem worse. The ceiling is far above any real client count, so reaching
it means something is varying addresses — which an address-keyed limiter could not have stopped
anyway. Tested.

**Only `/api/replay/*` is limited.** The read-only alert and cost endpoints are a single indexed
query over a few hundred rows; rejecting them would cost more than serving them.

Eight tests, all against a clock the test advances — a rate limiter tested by sleeping is slow when
it passes and flaky when the machine is busy.

### What this is not

It is **not** a defence against a distributed attacker. The key is an address and an address is
trivially varied. It defends against the realistic failure: a runaway client, a scrubber wired to
fire on every mouse move, a test loop left running. Anything stronger belongs at an ingress that
can see more than this process can.

---

## 6. Resource bounds

Availability is the asset most exposed here, and the controls are bounds rather than filters. All
of these predate this round; they are listed because a security review that omitted them would be
describing a different system.

| Bound                     | Value                                     | What it stops                                                                                                                      |
| ------------------------- | ----------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| `tape.replay.max-replays` | 64                                        | Unbounded replay creation. Reserved by CAS, so it is a hard ceiling rather than a race.                                            |
| `queue-capacity-frames`   | 256                                       | An unbounded per-connection frame queue. On overflow the queue is emptied and a resynchronising snapshot follows — it never grows. |
| Command queue             | 64 per replay                             | A client commanding faster than the replay ticks. Full means refused, and the caller is told.                                      |
| `max-messages-per-tick`   | 50 000                                    | A tick that never returns at extreme speeds.                                                                                       |
| Detector memory           | per-detector caps in `SurveillanceConfig` | A detector accumulating for a whole session.                                                                                       |
| Narrative cache           | 1 024 entries, LRU                        | A cache that grows with sessions the process outlives.                                                                             |
| Rate-limit buckets        | 10 000                                    | See above.                                                                                                                         |

Measured under load: 64 concurrent replays at 1000x — the configured ceiling, at the maximum
supported speed — held **zero dropped frames** with the server's sent counter and the clients'
received counter agreeing exactly. The engine degrades by stretching its tick interval, not by
losing data. See `e2e/scripts/load-test.mjs`.

---

## 7. Container posture

| Check                                          | Result                                                                                   |
| ---------------------------------------------- | ---------------------------------------------------------------------------------------- |
| Engine runs as root                            | No — unprivileged `engine` user, uid 10001.                                              |
| Data volume writable by the engine             | No — `data/` is mounted `:ro` into the loader, and the engine does not mount it at all.  |
| Build context includes secrets or bulk data    | No — `.dockerignore` in both images admits only the built artifact.                      |
| Static server leaks its version                | No — `server_tokens off`.                                                                |
| Static responses carry basic hardening headers | Yes — `X-Content-Type-Options`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`. |

The database password defaults to `tape` in compose. That is correct for a local development stack
and would be indefensible anywhere else; it is a compose variable
(`POSTGRES_PASSWORD`) for exactly that reason.

---

## 8. What is deliberately absent

Stated plainly, because an omission that is not written down reads as an oversight.

- **No authentication or authorisation.** There are no users. Adding a login to a single-tenant
  replay tool for public historical data would be ceremony, not security. The moment this serves
  more than one tenant, or any non-public session, that stops being true and this document is
  wrong.
- **No TLS.** Terminate it at an ingress. A process that also managed certificates would be doing
  two jobs badly.
- **No CSRF token.** The control endpoints take JSON and are same-origin-restricted by the CORS
  allow-list, so a cross-site form post cannot reach them with a JSON content type. If a browser
  form ever posts here, this needs revisiting.
- **No audit log of who controlled a replay.** There is no "who".
- **No secret scanning in CI.** The scan in §1 was run by hand for this review. A pre-commit or CI
  scanner is the obvious next step and is not in this change.

---

## How to re-run these checks

```sh
# Credentials in tracked files
git ls-files -z | xargs -0 grep -lnIE 'sk-ant-[A-Za-z0-9_-]{10,}|sk-proj-[A-Za-z0-9_-]{10,}|AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY-----'

# SQL built by concatenation
grep -rnE '("(SELECT|INSERT|UPDATE|DELETE|COPY)[^"]*"\s*\+)' services/engine/src/main/java/

# The automated half: actuator exposure, rate limits, WebSocket origin
cd services/engine && ./gradlew test --tests '*ActuatorExposureTest' \
  --tests '*ControlRateLimitFilterTest' --tests '*ReplayWebSocketIntegrationTest'

# Against a running stack
curl -s -o /dev/null -w '%{http_code}\n' http://localhost:8080/actuator/env        # expect 404
curl -s http://localhost:8080/actuator/health                                      # expect no components
```
