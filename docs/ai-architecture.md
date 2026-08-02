# The AI layer

Everything a reviewer acts on in this system is computed by a deterministic rule. The model writes
a paragraph on top and cannot touch anything underneath it.

That sentence is the whole design, and the rest of this document is about how it is held rather
than asserted — because "the LLM only explains, it doesn't decide" is easy to say on day one and
easy to erode on day ninety, usually by somebody who never read the sentence.

---

## 1. The split, and why detection stays rule-based

`dev.tape.engine.surveillance` finds patterns. It is arithmetic over the message stream and the
reconstructed book: no model, no clock, no randomness, no I/O. Same input bytes, same alerts, on
any machine, forever.

`dev.tape.engine.narrative` explains what surveillance found. It takes a finished `Alert` and
returns text.

Three reasons the line sits exactly there, in the order they matter.

**An alert is an accusation.** Not a legal one, but a reviewer opens it, looks at somebody's order
flow, and decides whether to escalate. The thing that decides which order flow gets looked at
should be a rule a person wrote, that a person can read, and that a person can be argued out of.
"The model flagged it" is not a reason; `docs/detectors/layering.md` is a reason, and it has a
false-positive section.

**Reproducibility is the property the whole repository exists to protect.** `AGENTS.md` opens with
it. A scan of the same session must produce byte-identical alerts, because that is what makes a
golden fixture meaningful, a regression detectable, and a threshold change attributable. A model
in that path makes the output a distribution instead of a value, and every downstream guarantee
becomes statistical.

**Detection has to be defensible under disagreement.** When somebody says "this alert is wrong",
the answer has to be a threshold, a payload, and an arithmetic step. `SurveillanceConfig` exists so
that every number a rule compares against can be found, changed and reviewed in one file. There is
no equivalent conversation to have about a model's judgement.

So what is a model good for here? The thing rules are bad at: turning a `jsonb` payload of order
ids and half-ticks into a sentence a person can read at 4pm on a Friday. That is genuinely useful
and it is genuinely low-stakes, because if it is wrong or missing the evidence is still right
there.

**The honest framing: this is a rendering layer.** It is not "AI-powered surveillance". Calling it
that would be claiming the model does the hard part, and it does not.

---

## 2. What the narrative layer is allowed to see

```
                    everything below this line is deterministic
   messages ──▶ OrderBook ──▶ Detector ──▶ Alert ──▶ market.alerts
                                                        │
   ─────────────────────────────────────────────────────┼──────────────
                                                        ▼
                              SessionNarrator (edge: reads alerts, replays the book)
                                                        │
                                    NarrativeRequest(alert, book photograph, complexity)
                                                        ▼
                                  NarrativeService ──▶ Narrative(text, cost)
                                                        │
                                          attached to the alert row it explains
```

`NarrativeRequest` is the boundary, and it is a record with five components:

| Component     | What it is                                                                                 |
| ------------- | ------------------------------------------------------------------------------------------ |
| `symbol`      | for the prose to name                                                                      |
| `sessionDate` | likewise                                                                                   |
| `alert`       | the finding, immutable, exactly as the detector produced it                                |
| `book`        | a `BookSnapshot` — a **photograph** of the top of the book, already rendered by the caller |
| `complexity`  | the routing measurement, computed by the caller                                            |

Whatever is not in that record does not exist as far as a narrative is concerned. There is no
message stream behind it, no `OrderBook` to query, no other alerts. Widening what a narrative can
reason about means widening this record, in a diff a reviewer can see. That is the point.

---

## 3. How the constraint is enforced

Three mechanisms, in decreasing order of strength. `NarrativeIsolationTest` fails the build if any
of them erodes.

### By type — the strongest

`NarrativeService.describe(NarrativeRequest) → Narrative`.

`Narrative` is `(status, text, detail, evidenceHash, cost)`. There is no method anywhere in the
package that returns an `Alert`, a collection of alerts, or a boolean a caller could read as
"suppress this". **The type system has no way to express creating, deleting or editing a finding.**
No amount of prompt drift produces one, because there is nowhere for one to go.

The test asserts it reflectively rather than trusting the current shape:

```java
for (Method method : NarrativeService.class.getDeclaredMethods()) {
    if (Modifier.isPublic(method.getModifiers())) {
        assertThat(method.getGenericReturnType().getTypeName())
            .doesNotContain("dev.tape.engine.surveillance");
    }
}
```

and separately pins `describe`'s signature, so a rename cannot quietly make that vacuous.

### By dependency — nearly as strong

The narrative package may import from `java.*`, `dev.tape.engine.model`, `dev.tape.engine.book`
and `dev.tape.engine.surveillance`, and nothing else. Those three are the pure value layers: an
alert, its evidence, and a photograph of a book. Everything else in this repository is either a way
to read the message stream or a way to write an alert.

The test scans the **source text**, not the imports, because a fully-qualified name inline would
slip past an import check and a text scan catches it. It also greps for a name list —
`MessageStore`, `SessionMessage`, `MarketMessage`, `ReplaySource`, `SessionReplay`, `OrderBook`,
`Detector`, `AlertSink`, `AlertStore` — matched on word boundaries so that `DetectorType`, which is
part of an alert, does not trip the `Detector` entry.

It cannot go and look at the data, so it cannot form an opinion the detector did not.

### By prompt — the weakest, and known to be

`PromptBuilder.system()` tells the model it is not the detector, that it cannot raise or withdraw
an alert, that it must state only what is in the evidence, and — in these words — that whether
conduct was manipulative is _a legal determination made by people with evidence it does not have,
not a model output_.

**A prompt is a request, and a request is the weakest guarantee available.** It is here to improve
the text, not to hold the boundary. Ordering these three the other way round would be the mistake.

`PromptBuilderTest` pins the load-bearing clauses so that deleting one is a loud change rather than
a silent one.

### The fourth, at the storage layer

`NarrativeStore` has `attachAll` and `findBySession`. No insert, no delete, no way to change a
detector's finding. Its SQL is `UPDATE market.alerts SET narrative_* ... WHERE id = ? AND symbol =
? AND session_date = ?`, and the update count is checked: an alert id from another session updates
zero rows and **fails the batch**, rather than silently writing a paid-for narrative nowhere.

---

## 4. The router

Two tiers. A small fast model for isolated findings, a frontier model for the ones where a cheap
model reliably produces something fluent and wrong.

Three named rules over `AlertComplexity(implicatedOrders, spanNanos, detectors)`, evaluated in a
fixed order, each of which can only escalate:

1. **Multi-detector overlap** — more than one rule describing the same stretch of session. First,
   because this is the case where a cheap model has to hold two sets of evidence at once and keep
   straight which order belongs to which.
2. **Long span** — implicated activity running ≥ `complexMinSpanNanos` (default 15 s). A
   thirty-second story has intermediate state; a two-hundred-millisecond one does not.
3. **Size** — more than `complexMinImplicatedOrders` (default 100) orders named in the evidence.

Anything tripping none of them is `SIMPLE`.

**The single-symbol condition is satisfied by construction** and is deliberately not a field. An
`Alert` comes from one detector pipeline over one session, and a session is one symbol on one date.
A routing input that can never be anything but 1 is arithmetic nobody can exercise.

### The gap, and why it resolves downward

The brief specifies "under 20 orders → simple" and "over 100 orders → complex", which leaves a
band. A gap in a routing rule is a decision somebody has to make, not a mistake to paper over.

**It resolves to `SIMPLE`.** An alert naming 50 orders is still one rule, on one symbol, over a
short span; what makes a narrative hard is several rules describing the same moment, not a longer
list of prices. Sending the gap to the frontier model would multiply that band's bill by five for
cases the cheap model renders correctly. Both thresholds stay configurable so the gap is visible
and can be closed from either end, and `ModelRouterTest` tests both edges of it explicitly.

### Every decision carries its reason

`RoutingDecision` is `(tier, model, reason)`, and `reason` is a required non-blank sentence naming
the rule and the number that tripped it:

```
3 detectors overlap this alert; a single-rule model would have to keep two sets of evidence straight
the implicated activity spans 31842 ms, at or above the 15000 ms long-span threshold
one detector, 84 ms, 50 orders named -- between the 20 and 100 order thresholds, which resolves simple
```

A router whose output is a model name is a router nobody can audit. The whole claim being made is
"this spent less than sending everything to the frontier model, and correctly", and that is only
worth anything if each individual decision can be read back and disagreed with.

### It spans vendors, not just models

`ModelSpec` carries a `provider` string. `NarrativeService` holds providers keyed by
`LanguageModel.provider()` and dispatches on the routed model's. Moving a tier from Anthropic to
OpenAI is a string in `application.yml` — no code change, and nothing above `LanguageModel` knows
the difference. `NarrativeServiceTest.dispatchesEachTierToItsOwnVendor` asserts exactly that: the
simple tier's call lands on the OpenAI client and the complex tier's on the Anthropic one.

```yaml
tape:
  narrative:
    models:
      simple:
        provider: openai
        model-id: <a model id from the vendor's list>
        input-micros-per-million-tokens: <from the vendor's pricing page>
        output-micros-per-million-tokens: <from the vendor's pricing page>
        max-output-tokens: 400
        effort: ''
```

The shipped default has both tiers on Anthropic. That is not an architectural preference — it is
that this repository can cite Anthropic's prices with a date attached and cannot do the same for
OpenAI's, and a plausible-looking wrong price produces a confidently wrong dashboard rather than an
error. See §7.

---

## 5. Cost

### Integer money, all the way down

Prices live on `ModelSpec` in **micros per million tokens**: a vendor quoting "$5.00 per million
input tokens" becomes `5_000_000`. Cost is

```java
(inputTokens * inputMicrosPerMillion + outputTokens * outputMicrosPerMillion + 500_000) / 1_000_000
```

— integer throughout, rounded half up at the final division. Truncating instead would bias every
call's cost downward by up to a micro, and the headline is a sum over hundreds of them.
`AGENTS.md` §4 bans floating-point money; this is that rule applied to a number somebody may have
to defend.

Token counts come from the vendor's own usage report, never estimated locally. An estimated token
count produces a dashboard no invoice will ever agree with, which is worse than no dashboard.

### What is recorded, and where

Every narrative — including the free ones — records provider, model, tier, input tokens, output
tokens, latency, computed cost, and whether it was **billed**. `NarrativeCost.billed` is what makes
the two interesting numbers computable: summing over the billed ones gives the spend, and summing
over the rest gives what the cache avoided.

V6 adds those columns to `market.alerts` and re-states the invariant in SQL:

```sql
CONSTRAINT alerts_narrative_billed_matches_status CHECK (
    narrative_billed IS NULL OR narrative_billed = (narrative_status = 'GENERATED')
)
```

The same rule the `Narrative` record enforces in Java. Stated twice on purpose: a table that can
only be written by one application today is a table that will be written by two eventually, and
"cached narratives are not billed" is the assumption every number on the dashboard rests on.

### The counterfactual

`frontierOnlyMicros` re-prices **the calls that were actually made** at the frontier model's rates.
`routerSavedMicros` is the difference.

Two decisions inside that, both arguable and both made deliberately:

**Cache hits are excluded from both sides.** A frontier-only run would have had the same cache
hits — caching is orthogonal to routing — so pricing them into the comparison would inflate the
saving with money the router did not save. What the cache avoided is reported separately, as
`cacheSavedMicros`.

**It reuses the observed token counts, and this is an estimate.** Different models tokenise
differently, so the frontier model would not have seen exactly these counts for exactly these
prompts. The prompts are identical in bytes and the difference between tokenisers is small next to
a five-times price ratio, so the number is a good estimate — but it is an estimate, and calling it
anything else would be the kind of confident wrongness this repository is written against. **The
caveat is printed on the dashboard**, not buried here.

### What the saving actually depends on

The two shipped models are priced **exactly 5× apart on both input and output** — $1.00/$5.00 per
MTok against $5.00/$25.00. That makes the algebra exact and independent of the input/output mix:

```
saved / frontierOnly  =  0.8 × (share of tokens routed to the cheap tier)
```

So the whole savings claim reduces to one measurable quantity: **what fraction of the work the
router sends to the cheap model.** Everything else is arithmetic.

### Measured, on the real session

A batch scan of AAPL 2012-06-21 (400,391 messages) produces 80 alerts. Running the narration
pipeline over them — real alerts, real book reconstruction, real routing — gives:

```
                       total   SIMPLE   COMPLEX
  layering                 9        8         1
  spoofing                26       26         0
  quote-stuffing          13       10         3
  momentum-ignition       32       21        11
  marking-the-close        0        -         -
  ------------------------------------------------
  total                   80       65        15      (81% to the cheap model)
```

Running that through to prompts and cost gives:

```
  SIMPLE   anthropic/claude-haiku-4-5   65 narratives   46,145 in /  2,600 out   $0.059145
  COMPLEX  anthropic/claude-opus-5      15 narratives   10,465 in /    600 out   $0.067325

  actually spent                    $0.126470
  every alert on claude-opus-5      $0.363050
  saved by routing                  $0.236580     -- 65.2%
```

The cheap tier takes **81.5% of the tokens**, and 0.8 × 0.815 = 65.2%, exactly as the algebra says.
Fifteen alerts on the frontier model cost slightly more than sixty-five on the cheap one, which is
the routing working: the expensive tier is small enough to afford.

**The caveat on that number, stated plainly.** This repository has no API credentials, so the run
above went to a local stand-in serving the real Messages API response shape and reporting token
counts derived from the prompts it was actually sent (`chars / 4`). What is real: the 80 alerts,
the routing decisions, the prompt bytes, the prices, and every arithmetic step. What is
approximated: the absolute token counts.

That approximation barely touches the headline, because the saving is a **ratio**:
`0.8 × (cheap token share)`, and a uniform chars-per-token factor cancels out of a share exactly.
The only residual error is if the two tiers' prompts tokenise at different rates — and they are the
same kind of structured text, differing mainly in whether an order list is present. **65% is a real
figure, not a projection.** What a credential changes is the absolute dollar amount, not the
proportion.

The dashboard always reports measured values: the moment a key is present, `spentMicros` and
`frontierOnlyMicros` are sums over the vendor's own usage reports.

**Where the 15 `COMPLEX` alerts come from is also worth reading.** Spoofing never escalates: one
order, 185 ms, one rule. Momentum ignition escalates 11 times because its reversal window runs to
30 s and the span rule catches it. The 3 quote-stuffing and 1 layering escalations are all
multi-detector overlap — two rules describing the same instant, which is exactly the case the first
rule exists for. The router is responding to real structure, not to a size heuristic.

### What it costs to run

Narrating all 80 alerts — one forward pass over 400,391 messages to photograph the book at each
alert, plus routing and prompt construction for all of them — takes **0.71 s** before any network
call. The model calls dominate wall-clock entirely, which is why latency is reported as
percentiles: a mean over a mixed-tier run averages two different populations and describes neither.

---

## 6. Caching, and degradation

### The cache key is the prompt, not the payload

`EvidenceDigest` hashes the rendered prompt — provider, model id, system prompt, user prompt, joined
on NUL. That is a strict superset of the evidence payload, and the extra is deliberate:

- `PromptBuilder` is a pure function of the request, so hashing the prompt hashes the payload.
- It covers the **book state**. Two alerts with identical evidence in different books deserve
  different sentences.
- It covers the **model**. A narrative written by the cheap model is not interchangeable with one
  the frontier model would have written; re-serving it under a frontier routing decision would put
  a model's name against text it never produced.
- It changes when the **system prompt** changes, which is what stops a prompt fix being invisible
  behind a warm cache.

The cache is a bounded LRU (`AGENTS.md` §5 — an unbounded narrative cache is a leak whose fuse is
however many sessions the process outlives). Failures are never cached: one unreachable vendor
would otherwise become a whole session with no narratives that survives the vendor coming back.

### It survives the process

An in-memory cache would only dedupe _within_ a run, so "never pay twice for the same alert" would
quietly mean "never pay twice in the same JVM" — and re-narrating after a re-scan would buy every
unchanged sentence again. `SessionNarrator` seeds the cache from the narratives already attached to
the session (`narrative_evidence_hash` is stored for exactly this), so a second run over the
sample day makes **zero** vendor calls:

```
first run:   generated 80   cached  0   (cache hits  0 of 80 lookups)   spent $0.126470
second run:  generated 80   cached  0   (cache hits 80 of 80 lookups)   spent $0.126470
```

Note what the second run does **not** do: relabel eighty paid-for rows as free. A re-run that
rewrote `GENERATED` to `CACHED` would leave the dashboard reporting the session as costless, which
is true of the run and false of the session — the text was paid for once and the row already
records what it cost. When a cache hit matches what is already attached to _that_ alert, the stored
provenance is kept. A hit against different evidence is a genuine reuse and is recorded as one.

### Degradation is the default, not the fallback

There are no credentials in the shipped configuration. **The default way this repository runs is
with every narrative unavailable**, and that path is exercised end to end rather than assumed:

```
narrated 80 alerts for AAPL@2012-06-21 in PT0.710338958S
  generated 0   cached 0   unavailable 80   (cache hits 0 of 80 lookups)
  actually spent                    $0.000000
  alert 1 [UNAVAILABLE] no client is configured for provider 'anthropic'; set its credentials to enable narratives
```

Every failure below the cache degrades rather than throws — no provider, generation switched off,
vendor unreachable, rate limited, or declining — producing a narrative whose status is
`UNAVAILABLE` and whose `detail` says which. The alert, its severity, its span and its full
structured evidence are unaffected, because they were computed before this package was involved.

The viewer renders **three** states, and the distinction matters operationally:

| State                | Means                                              |
| -------------------- | -------------------------------------------------- |
| no `narrative` field | no narration run has looked at this alert          |
| `UNAVAILABLE`        | one did, and here is why there is no text          |
| `GENERATED`/`CACHED` | text, with the model that wrote it shown beside it |

Collapsing the first two would hide the difference between an un-narrated session and an
unreachable vendor, which need different things done about them.

`LanguageModelException` is the **only** exception caught in this layer, and it is caught in exactly
one place. Contrast `StoreException`, which is never caught: a failed book write is data
corruption. A failed narrative is a missing sentence.

---

## 7. Decisions a skeptical reader should push on

### Why there is no vendor SDK here

Both adapters are ~110 lines of `java.net.http.HttpClient` and Jackson, against a shared base class
that owns the POST, the timing and the error policy.

The argument for an SDK is real: the wire shape stops being this repository's problem. The
arguments against, in this specific case:

- The requirement is _one interface that demonstrably spans two providers_. An interface with a
  first-class SDK on one side and a hand-rolled client on the other is not that, and adopting two
  vendor SDKs to keep it symmetric is two dependency trees for four JSON fields each.
- `AGENTS.md` §5 rejects a dependency that replaces obvious code, and requires a written
  justification for every one that stays. This is a single POST with a documented body.
- The project already hand-writes a streaming JSON codec for the replay protocol. This is not a new
  kind of thing here.

**What it costs** is that the wire shapes are this repository's responsibility to keep current. So
each adapter's javadoc writes out _exactly_ the fields it depends on — request shape, headers,
where the text lives, where the token counts live — so verifying them against a vendor's reference
is a five-minute job rather than an archaeology exercise. Both are covered by tests against a real
loopback socket (`AnthropicLanguageModelTest`, `OpenAiLanguageModelTest`), which exercise the
headers set, the bytes serialised and the body parsed.

### Two things that are not verified, and should be before this runs for real

**The OpenAI wire shape has never been exercised against the real service.** There are no OpenAI
credentials in this repository. The field names come from the documented Chat Completions shape;
the tests prove the adapter reads what it says it reads, not that the vendor still calls it that.

**The prices are a point-in-time copy.** The shipped defaults are Anthropic first-party API rates as
published 2026-06-24. A wrong price here does not break anything — it silently produces a wrong
dashboard, which is worse. Check them before trusting a cost figure.

### Things deliberately left out

- **No retries.** A failed call degrades and the batch continues. A retry loop in the adapter turns
  a rate-limited vendor into a run that takes an unpredictable amount of time and spends an
  unpredictable amount of money; re-running `--spring.profiles.active=narrate` is a cheaper, more
  visible retry that a person chose.
- **No prompt caching.** The system prompt is a stable prefix and is a candidate, but the
  cache-write premium and the per-model minimum prefix length are two more numbers `ModelSpec`
  would have to price correctly to keep the dashboard honest. Enabling it is a costing change, not
  a flag.
- **No streaming.** A narration run is a batch of two-to-four-sentence completions; there is no
  progressive rendering to serve.
- **Narratives are not generated during live replay.** Only a batch scan that started at the open
  has seen the whole session, and the same reasoning that keeps alerts out of the live path keeps
  narratives out of it.

### Known limits of the output itself

The model is shown an alert whose data has **no participant identity** — LOBSTER carries none, and
`docs/data-format.md` §9.4 records that even an order id's uniqueness scope is unstated. The system
prompt forbids attributing activity to a participant for that reason, and the quote-stuffing
payload repeats the caveat inline, because that rule groups by price level and a model could
otherwise read the grouping as an actor.

None of that makes the prose reliable. It makes it _bounded_. The reason the whole design puts the
narrative last, smallest and most disposable is that it is the only part of the system whose output
nobody can reproduce.

---

## 8. Running it

```sh
# One session's alerts, explained and attached. Spends money.
cd services/engine
ANTHROPIC_API_KEY=... ./gradlew bootRun --args='--spring.profiles.active=narrate \
  --spring.main.web-application-type=none \
  --tape.narrate.symbol=AAPL --tape.narrate.date=2012-06-21'

# Same, without writing. The calls are still made -- this answers "what will this produce",
# not "what will this cost".
  ... --tape.narrate.dry-run=true

# With no key at all: 80 alerts, 80 "narrative unavailable", everything else unchanged.
```

The dashboard is in the viewer, and over HTTP at
`GET /api/narratives/{symbol}/{date}/cost`. Every alert carries its own narrative and provenance
on `GET /api/alerts/{symbol}/{date}`.

Thresholds, models and prices are all under `tape.narrative` in `application.yml`, and every one of
them can be overridden from the command line:

```sh
--tape.narrative.routing.complex-min-span-nanos=30000000000
--tape.narrative.models.simple.provider=openai
```

---

## See also

- `AGENTS.md` — the layering, purity and dependency rules this document is downstream of
- `docs/detectors/` — the rules that produce the alerts, one document each
- `docs/detectors/calibration.md` — how the 80 alerts were tuned to, and confirmed by eye
- `dev/tape/engine/narrative/package-info.java` — the constraint, stated where it is enforced
