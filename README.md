# pulse-finance

Financial events, execution simulation, position accounting, portfolio analytics and exchange
simulation (algo/quant trading) for Pulse.

| | |
|---|---|
| **Repository / package** | `pulse-finance` |
| **Java namespace** | `com.inventzia.pulse.finance` |
| **Python namespace** | `inventzia.pulse.finance` |
| **Depends on** | [`pulse-data`](https://github.com/inventzia/pulse-data) (datum contract, schema generators), [`pulse-beacon`](https://github.com/inventzia/pulse-beacon) (engine, actors, gateways) |

This is the financial domain layer. The event-driven substrate lives in pulse-beacon and the datum
machinery in pulse-data; what is built here is the *financial* content being transitioned from the
legacy `JavaCepFinance` system; see [`initialtransitioning.md`](initialtransitioning.md).

## Package map

### `com.inventzia.pulse.finance.position`: position accounting

The accounting kernel. **Pure**: no engine, no persistence, no clock, and no dependency on
pulse-beacon, so the arithmetic can be proven against fixtures rather than inside a running engine.
All `BigDecimal`; no binary floating point anywhere in a monetary path.

| Type | |
|---|---|
| `PositionTracker` | position, VWAP, realised and unrealised PnL for one instrument. Trades apply atomically: either every field moves or none does |
| `TradeOutcome` | the trade case decomposition made explicit: `OPEN`, `ADD`, `REDUCE`, `CLOSE`, `REVERSE`, `IGNORED_DUPLICATE` |
| `PositionSnapshot` | complete state for persistence and exact restoration, including applied execution ids |
| `Side` | `BUY` / `SELL` |
| `AccountingIdentity` | the `(strategyId, portfolioId, instrumentId)` triple and its one canonical single-string encoding, used as both a routing key and a checkpoint key |

### `com.inventzia.pulse.finance.manager`: booking events into trackers

The component between the datums and the kernel. Owns one `PositionTracker` per
`AccountingIdentity`, resolves each event's instrument through the catalog, and books it. The
rewrite of the old `MonoStrategyPositionManager`, whose single ~350-line `switch` on
`getDatumIntId()` becomes one typed `accept` overload per datum.

**External input never throws; it quarantines.** A fill for an unknown instrument, a charge in the
wrong currency, a side code nobody recognises: these are things feeds do, not defects. They are
held unbooked with a reason, and no event id is consumed, so each applies normally once its blocker
clears. What throws is a defect in our own code or data.

| Type | |
|---|---|
| `PositionManager` | `accept` per datum type: `Execution`, `Cost`, `EventVoid`, `Instrument`. Holds the manager-wide event-id map that the per-tracker kernel set cannot replace, performs the currency check `applyTrade` omits, refuses an accounting-spec change once a tracker exists, and translates the kernel's refusals into held events |
| `Quarantine` | events that arrived, are real, and cannot be booked yet. Two stores: `BLOCKED` is retryable and keyed by event id, `INCIDENT` needs a person and gets a generated receipt, so a conflicting pair is both retained and no booking can delete a conflict record. Held is not applied. **In-memory: a restart loses held events, which blocks reliable live recovery until the journal exists (D4b)** |
| `PositionUpdate` | what a successful booking obliges its caller to announce, carried on the result so a quarantine release publishes exactly as a feed delivery does |
| `Mark`, `MarkResult`, `PositionStates` | valuation: the mark is the mid, `(bid + ask) / 2`, exact because 2 divides 10. A one-sided market yields no mark rather than silently switching policy with liquidity. `accept(Quote)` reaches no tracker and cannot return an applied `IngestionResult`, so "a quote changes valuation, not booked cost" is a property of the types |
| `EventJournal` | append-only, written by the manager as part of its own transition rather than by a subscriber, because application order is not dispatch order. Write-ahead on **every** offer, since a retry is an offer and its application point must be reproducible. A generated journal id so an offset cannot be replayed against another journal, a durable position distinct from the written one, and a torn tail **repaired on open** rather than skipped on read. `openReadOnly` replays another run's journal without repairing or extending it |
| `ManagerCheckpoint` | one JSON file per manager, temp-then-rename. Carries accounting, the full ledger, incidents, instrument provenance, marks, every booking still owed to subscribers, the run it resumed from, and the journal boundary. Version 4; older files migrate on read where the file establishes the answer, and a version-1 or -2 file with pending entries is refused as a declared compatibility break, since it never recorded whether the state was delivered. `PositionManager.checkpoint()` syncs the journal first, so the referenced prefix is durable before the file naming it exists |
| `ManagerStore` | one manager's files for one run, in `<run>/<name>/`: `<name>-checkpoint-start.json`, `<name>-checkpoint.json` (latest, atomic), `<name>-journal.jsonl` (this run's inputs only) and `<name>-states.csv` (every published state, for analysis). A restart is a new run that `resumeFrom`s its predecessor's folder, read-only, so the history is a chain of self-contained run folders rather than one growing file. Checkpoints at start, every N bookings if configured, and at shutdown or abort. `Durability.PER_EVENT` (default) forces every booking to disk before it is announced; `AT_CHECKPOINT` only at checkpoints, for replays |
| `PositionServerConfig` | the position server's section of the run configuration (kind `finance.position-server`, pulse-beacon `RunConfig`): valuation times, quote publication, failure policy and store settings, every one with a default here. `PositionServer.create(...)` builds the store, manager and actor from it, and the valuation clock for a run window |
| `ValuationSchedule`, `ValuationClockGateway` | scheduled valuation points (D6): `SOD` 10:00 UTC, `EOD` 22:00 UTC and hourly `IDY` between them by default, every calendar day. The clock emits them as `HeartBeat`s; at each, the actor publishes one `PositionState` for every position, all at one common time, each at its instrument's latest mark. Quotes update marks silently unless `onEveryQuote` is set; an `EOD` also checkpoints |
| `EventLedger`, `EventState` | the one record of what happened to every received event: `HELD`, `BOOKED`, `PUBLISHED`, forwards only, with backwards transitions refused. Replaces a received-payload map, an applied-id set, the quarantine's own store and a publish counter, which could and twice did disagree |
| `IngestionResult` | `APPLIED`, `IGNORED_DUPLICATE` or `QUARANTINED`, with a reason someone triaging can act on |
| `ReferenceOutcome` | what an instrument description did, including the held events it released. The manager releases, not the publisher, so the release happens at the same point in the sequence live and replayed |
| `PositionManagerActor` | the pulse-beacon binding: dispatches each payload to the matching `accept`, publishes from the result so every booking announces, retains a failed publication for `republishUnpublished()`, and owns `retry`/`retryAll` so a release publishes too. Publishes one view, `PositionState`, at bookings and at scheduled valuation points. Publication is optional; without a topic it books and publishes nothing. `attachStore(ManagerStore)` gives it a persisted lifecycle, and a resumed run delivers what its predecessor still owed before its first booking |

### `com.inventzia.pulse.finance.reference`: reference data, projected for the kernel

The seam between a distributed description and the values the arithmetic enforces. Separate from
`position` so that package can keep importing nothing but the JDK, which is what lets the
arithmetic be proven against fixtures with no engine. `KernelPurityTest` enforces that.

| Type | |
|---|---|
| `InstrumentCatalog` | holds the effective `Instrument` per id and projects it to `InstrumentSpec`. Malformed reference data is refused when published, not when a later fill needs it; a stale description cannot displace a newer one |

### `com.inventzia.pulse.finance.schemas`: generated datum types

**Generated, never hand-written** (`./regen.sh`). pulse-finance owns its finance schemas; pulse-data
owns the generators. Every `TYPE_ID` is under `com.inventzia.pulse.finance.`, enforced by
`DatumTypeRegistry` at startup.

| Type | |
|---|---|
| `orderflow.Execution` | one individual fill: the authoritative accounting input for a trade. Not the equivalent of a FIX ExecutionReport, which also carries order-state transitions with no position effect |
| `orderflow.Cost` | any charge against the account arriving as its own event: commissions, exchange and clearing fees, levies, borrow and financing, custody. A free-text `explanation` says which; routing is by definition, never by parsing it |
| `common.EventVoid` | invalidates any booked event, whatever its type: a busted fill, a reversed charge, a withdrawn corporate action. A correction is a void plus a replacement event, so there is no separate correction type. Applied by replay with exclusion (D7): the position is rebuilt without the voided event, a replacement takes its place in application order, the original is kept as `VOIDED`, and the corrected state is published as `COR-TRD`, `COR-CASHFLOW` or `COR-CACT` |
| `reference.Instrument` | what one instrument is: multiplier, currency, quantity scale, classification. Reference data, not an event, so it carries none of the trade-message common block |
| `marketdata.Quote` | a two-sided market observation. Keyed on the instrument, because one mark serves every strategy holding it. No event id: nothing books it |
| `orderflow.CorpAction` | one generic action with a share ratio, a share addend and a cash addend, after the old `A_CorpAction`'s neutral-element design. The ratio is two integers, never a pre-divided multiplier, so the division cancels. A stable `corporateActionId` groups revisions; a per-message `eventId` is what deduplicates |
| `PositionState` | the full reported state: booked facts always present, mark and everything derived from it nullable with `valuationStatus` saying why. Unavailable is distinguishable from zero, which the legacy `Money` type could not express |
| `FinanceDatumTypeProvider` | the SPI provider, discovered automatically via `META-INF/services` |

### Planned

| Package | |
|---|---|
| `…finance.manager` (additions) | `PositionAccountingConfig`, and the quarantine's durability once the journal exists |
| `…finance.portfolio` | aggregation across instruments, hedge factor, ANV, notional and beta-adjusted delta |
| `…finance.schemas` (additions) | `PositionState`, `common.EventVoid`, `CorpAction`, a quote/mark type and the order-lifecycle family. The recovery checkpoint is deliberately **not** here: it is a plain file, not a datum |
| execution / exchange simulation | not started |

Dependency direction is one way: `portfolio → position`. The accounting layer never reads the
portfolio layer.

## Repository layout

```
schemas/                 finance YAML, owned here (see schemas/README.md)
regen.sh                 regenerates bindings + provider using pulse-data's generators
generator.pin            the one authoritative generator pin: revision + digests
core/java/               pulse-finance-core, the Java module (Java 17)
  src/main/java/...      position/ (kernel) and schemas/ (generated)
  src/main/resources/    META-INF/services, Java-side SPI discovery
src/inventzia/...        generated Python bindings + provider
tests/
  fixtures/              shared cross-language accounting fixtures
  test_*.py              fixture consistency and the installation criterion
docs/                    specifications
scripts/check_versions.py  Maven <-> PEP 440 version consistency
```

## Build and test

The JDK and Maven live in the `pulse` conda env, not on the base `PATH`:

```bash
export JAVA_HOME=~/miniconda3/envs/pulse
export PATH="$JAVA_HOME/bin:$PATH"

mvn -f core/java/pom.xml verify     # Java: kernel against the shared fixtures, plus SPI discovery
python -m pytest tests/ -q          # Python: fixture consistency, installation criterion
python scripts/check_versions.py    # Maven and Python versions must agree
./regen.sh --check                  # committed bindings match the pinned generators
```

`pulse-data` and `pulse-beacon-core` are unpublished snapshots, so `mvn install` them first (CI does
this by checking both out as siblings).

## Schemas are owned here, generated by pulse-data

```bash
./regen.sh            # regenerate bindings and the provider; commit the output
./regen.sh --check    # CI: fail on any drift from the pinned generators
```

Finance owns the *meaning* of its types; pulse-data owns the *machinery* that generates them. A
consuming application installs the package and the types are discovered automatically: Python by
entry point, Java by `ServiceLoader`. Adding a schema is a deliberate, confirmed step: see
[`schemas/README.md`](schemas/README.md).

## Documents

| | |
|---|---|
| [`initialtransitioning.md`](initialtransitioning.md) | the transition record: what was reviewed, what was decided, what is done, what is open |
| [`docs/spec-accounting-decisions.md`](docs/spec-accounting-decisions.md) | D1–D5: instrument model, numerical policy, reconciliation, checkpoint protocol, strategy contract |
| [`docs/spec-position-state.md`](docs/spec-position-state.md) | the `PositionState` port, field by field |
| [`tests/fixtures/README.md`](tests/fixtures/README.md) | the reconciliation identity the fixtures enforce |

## Licensing

This project is dual-licensed:

- **Open Source (AGPL v3.0 or later)**: free to use, modify, and distribute under the terms of the
  GNU Affero General Public License v3.0. See [`LICENSE-AGPL-3.0`](LICENSE-AGPL-3.0).
- **Commercial License**: use in proprietary or closed-source projects without AGPL obligations.
  See [`COMMERCIAL.md`](COMMERCIAL.md) for the informational summary and
  [`LICENSE-COMMERCIAL.txt`](LICENSE-COMMERCIAL.txt) for the binding terms.

Contact: operations@inventzia.com for commercial licensing.

## Contributing

Contributions are welcome. By submitting a contribution you agree to the terms in
[`CLA.md`](CLA.md), including the Developer Certificate of Origin sign-off and the
dual-licensing grant. CI enforces DCO sign-off on every PR commit.

## Security

Please report security vulnerabilities privately as described in [`SECURITY.md`](SECURITY.md).
Do not open public issues for security problems.

## Trademarks

"Pulse" and "Inventzia" are trademarks of Inventzia Science and Technology Ltd. The licenses for
this software do not grant any rights to use these trademarks.
