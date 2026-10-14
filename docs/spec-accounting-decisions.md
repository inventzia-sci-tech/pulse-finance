# Spec: accounting decisions D1–D5

**Status: proposed, awaiting confirmation.** Each decision below has a recommended answer, chosen to
be the narrowest defensible one for a first release. Nothing here is implemented beyond what the
kernel already does; where the kernel's current behaviour is a *placeholder* for a decision, that is
said explicitly.

These five were extracted in `../initialtransitioning.md` because each reaches into both the
generated schemas and the arithmetic kernel, and retrofitting any of them means a wire version bump.
A universal accounting model is not the goal; a *written* one is.

---

## D1. Instrument and quantity model

**DECIDED and implemented.** `InstrumentSpec` is reference data looked up beside the events, never
carried on them:

```java
record InstrumentSpec(String instrumentId,
                      BigDecimal multiplier,     // contract size; 1 for cash, 1000 for CL
                      String currency,           // ISO 4217, the single source
                      int quantityScale) {}      // 0; see WIRE_MAX_QUANTITY_SCALE
```

Notional is always `quantity x price x multiplier`, with price quoted **per unit** as the market
quotes it.

**Why not on the event.** A multiplier belongs to the contract, not to a fill. On every event, two
events can disagree about one instrument and nothing resolves that at read time; it also repeats a
value that changes roughly never.

**Why not folded into the price**, which is what the old system appears to have done, since nothing
in the reviewed classes applies a multiplier at all: it destroys the ability to display a real price
and makes a position's mark incomparable with the market data it came from.

### The three sub-decisions

**Quantity scale is a real field, honoured by the kernel.** `requireQuantityScale` validates against
`instrument.quantityScale()` rather than hardcoding whole numbers, so relaxing it is a data change
rather than a code change.

That creates a trap, and `InstrumentSpec` closes it: a spec could otherwise declare a scale that
`Position.signedPosition` (`int64`) cannot publish, letting the kernel reach a state its own schema
cannot express, with the failure surfacing at publication rather than construction. So
`WIRE_MAX_QUANTITY_SCALE` is **0** and a larger scale is refused at construction, naming the
reason. Raising it is one coordinated change in one direction: widen the schema's `signedPosition`
to a decimal, regenerate, bump the wire version, then raise the constant.

**No version field.** Reproducing a historical interpretation would need the spec that was *in
force*, because a multiplier corrected after the fact silently re-prices the past. Accepted as out
of scope for the first release. Two consequences to carry forward rather than forget:

- a correction is **not detectable at recovery**, so a restored tracker cannot tell it was computed
  under different reference data;
- **D4's instrument-versioning item is therefore unmet by design**, not by oversight. It must be
  revisited the first time a contract specification is corrected.

**Currency lives on the spec alone.** The legacy `PositionState` restated it on every row; here the
spec owns it, so a published datum derives it rather than declaring it and two sources cannot
disagree. The kernel enforces it: `applyFee(amount, currency)` and
`applyExternalCashFlow(amount, currency)` reject a mismatch instead of adding unlike amounts, and
the message says converting is a deliberate cash-flow event rather than a side effect of booking a
fee. `PositionSnapshot` carries the whole spec, so a restored tracker recovers its currency and
scale too, not only its multiplier.

**Consequences accepted.** No crypto, no fractional FX, no fractional-share brokers in v1. A reverse
split producing an odd-lot remainder still has no representation; the old code truncated it with a
`(long)` cast under its own `// TODO`, and refusing beats truncating until the corporate-action work
chooses between cash-in-lieu and a fractional carve-out.

**What pins it.** `InstrumentSpecTest` (7 tests) plus the `multiplied-contract-cl` fixture, which
asserts notionals, realized and unrealized PnL all scale by exactly the multiplier. Mutation-tested:
dropping the wire-scale ceiling, the currency check, or the quantity-scale check each fails a test.

---

## D2. Numerical policy

**DECIDED and implemented.**

| | Policy |
|---|---|
| **Additive arithmetic** | Exact `BigDecimal`, no rounding, ever. |
| **Division** | Scale **12**, `HALF_EVEN`. Exactly two things divide: the *reported* VWAP, and `costRemoved` on a **partial** reduce. A close or a reversal is exact. |
| **Persisted scale** | **12**, matching `StorageMapping`'s `DECIMAL(38,12)`, so a round trip neither widens nor rejects. |
| **Presentation / settlement** | **None, by decision.** Out of scope for v1; see below. |
| **Money representation** | Bare `BigDecimal`, with the currency owned by `InstrumentSpec` (D1). |

12 is the persisted scale, so choosing any other calculation scale would guarantee a mismatch
between what is computed and what survives a round trip.

### Accounting figures never read a divided value

Realized and unrealized PnL both derive from the signed notional:

```
costRemoved     = notionalBefore x closedQty / exposure      (the only accounting division)
realized        = ( -signedClosedQty x price - costRemoved ) x multiplier
notionalAfter   = notionalBefore - costRemoved
unrealized      = ( signedPosition x mark - signedNotional ) x multiplier
```

**The rule that keeps the identity exact**: any new division must either be exact or be paired so
its rounding cancels. `costRemoved` rounds, and the identity survives only because the same rounded
quantity appears negated in `realized` and in `notionalAfter`. That is a property of how the reduce
is written, not luck. A future division added without a cancelling counterpart will start the
residual drifting and the failing assertion will not explain why, so the rule is also recorded in
`PositionTracker`'s own source.

Verified by `recurring-vwap-partial-reduce`, where `1.666666666667 + (-2.666666666667)` is exactly
`-1.000000000000`, and by the residual being asserted zero at all 25 fixture checkpoints.

### Money stays a bare decimal

A `Money` value type was considered and declined. The tracker accounts in exactly one currency,
taken from `InstrumentSpec`, so every amount it holds is unambiguous without carrying a tag, and the
currency-checked overloads already reject a mismatch at the boundary. A multi-currency portfolio
layer may need one later; the accounting kernel does not.

Worth stating because the name is loaded: this is **not** a revival of the legacy `Money`. That type
routed every read and clone through `float`, losing 2.88 on a single clone of `123456789.12`, which
is a large part of why this port exists.

### Presentation and settlement rounding: out of scope, not assumed

The kernel reports full calculation precision and rounds nothing. Deliberately unimplemented, and
recorded here so the gap is a decision rather than an oversight:

- per-currency minor units (USD 2, JPY 0);
- settlement rounding, and whether it differs from presentation rounding;
- who applies it, and at which boundary.

It belongs to a reporting or settlement layer that does not yet exist, and guessing its requirements
now would bake in an assumption nobody has tested. **Nothing silently assumes two decimal places.**
A caller needing cents rounds at its own boundary and must not feed the rounded value back into
state.

### The persisted ceiling is recorded, not enforced

`DECIMAL(38,12)` leaves **26 integer digits**, so a value above roughly `1e26` would be computable
here and not storable. **No runtime guard**, by decision: a 205 billion notional uses 12 integer
digits and no real book approaches the limit, so the check would be dead code to maintain and test.

This is a deliberate asymmetry with D1, where the `int64` quantity ceiling *is* guarded, and the
reason is reachability rather than principle. It is noted in `PositionTracker`'s source so a future
reader meets it as a known limit instead of discovering it through a rejected row.

---

## D3. Reconciliation equations

**Recommendation: the four-term identity, already implemented and already enforced.** This decision
is effectively settled by the fixtures; it is recorded here so it is not re-litigated.

```
equity(t)        = cash(t) + signedPosition(t) × mark(t) × multiplier
netPnl(t)        = equity(t) − openingEquity − cumulativeExternalCashFlow(t)

netPnl(t)        ==  grossRealizedPnl(t)
                   + ( unrealizedPnl(t) − openingUnrealizedPnl )
                   − cumulativeFees(t)

where unrealizedPnl(t) = ( signedPosition(t) × mark(t) − signedNotional(t) ) × multiplier
```

**Unrealized PnL is computed from the signed notional, never from the VWAP.** The two forms are
algebraically identical only when the VWAP divides exactly, precisely the case that cannot be
assumed. An earlier draft of this spec wrote the VWAP form, which reads a rounded value back into an
accounting figure; on `recurring-vwap-partial-reduce` that is not exact and the identity drifts.

Worth noting that **the original did this correctly** and the earlier draft was a regression from
it: `PosPnLTracker:207-208` computes `_unRealizedPnl = mark × sgndPos` then `.minus(posVwap)`, and
its `posVwap` field holds the signed cost notional (`getUnitVwap()` divides it by the position on
read). The old field name is misleading; the arithmetic behind it was right.

**The terms are separate on purpose.**

- `grossRealizedPnl` is trading PnL **before** fees.
- `cumulativeFees` reduces cash and nets off separately.
- `cumulativeExternalCashFlow` (deposits, withdrawals, dividends received) changes equity without
  producing trading PnL, and must be subtracted or a 10,000 deposit reports as 10,000 of profit.
- `openingUnrealizedPnl` is netted out so a period beginning mid-life does not report a pre-existing
  mark-to-market gain as this period's profit.

**`pnl1 == pnl2` is not a valid invariant** and the old code was right not to assert it, though wrong
not to define the alternative. The counter-example is in the fixtures as
`fees-only-no-price-move`: a round trip at an unchanged price with a fee of 7.50 each way leaves
gross trading PnL at exactly **0** while equity falls by **15**. Only the four-term form holds.

**Residual tolerance: exactly zero** at calculation scale. A non-zero residual is a bug in the
kernel, not a data problem, and callers should treat it as fatal.

**What pins it.** `reconciliationDiscrepancy()` is asserted zero at **every** checkpoint of every
fixture (25 of them), not only at the end. Plus the Python identity check, which validates the
fixtures themselves independently of any implementation.

---

## D4. Checkpoint contents, replay boundary and duplicate handling

**Recommendation.**

**Accounting identity: the triple `(strategyId, portfolioId, instrumentId)`.** One tracker per
triple. The old system keyed its datums by instrument alone and carried strategy and portfolio as
payload: defensible only because a `MonoStrategyPositionManager` is one strategy by construction and
the topic name encoded it (`POS-STATE-PUB_<strategyId>`). Making the triple explicit removes that
implicit dependence on topic naming.

**Execution identity: the venue's execution id**, required for deduplication. A fill without one
cannot be deduplicated and must be rejected rather than accepted hopefully. **Fee identity** is
separate: a commission billed apart from its fill needs its own id, or a replayed fee double-charges
while the trade correctly deduplicates.

**Replay boundary: `(eventTime, sequence)`, never a timestamp alone.** Several fills can share a
millisecond, so a timestamp cannot say which of them was included. The checkpoint records the last
applied `(eventTime, sequence)` per subscribed topic; replay resumes strictly after it.

**Checkpoint contents**: `PositionSnapshot` already carries the accounting half:

| Carried | Why |
|---|---|
| `cash`, `signedPosition`, `signedNotional` | position state; notional rather than VWAP so restoration cannot lose a division |
| `grossRealizedPnl`, `cumulativeFees`, `cumulativeExternalCashFlow` | cumulative totals |
| `openingEquity`, `openingUnrealizedPnl` | the reporting baseline |
| `multiplier` | D1 |
| `appliedExecutionIds` | without these, the first replayed fill after recovery is counted twice |

**Still to add**: the per-topic `(eventTime, sequence)` boundary, and the triple identity.

### D4 is not yet a complete protocol: six things still unspecified

The above fixes the identity and the snapshot's accounting half. These remain open, and each can
silently break recovery:

**1. Stable sequence identity and ordering across topics.** `(eventTime, sequence)` presumes a
`sequence` that is stable across a restart and comparable *between* subscribed topics. Neither is
established. A per-topic counter restarts at zero; a per-engine counter is not reproducible across a
replay unless it is recorded. The boundary must be defined as a per-topic `(eventTime, sequence)`
**vector**, with a stated rule for the order in which same-timestamp events from *different* topics
are applied: otherwise two replays of the same input can produce different states.

**2. Atomic capture of accounting state and boundary together.** The snapshot and the boundary are
read at different instants unless something makes them one write. A snapshot taken after event *n*
but recording boundary *n−1* replays *n* twice; the reverse loses it. Capture must be a single
transition in the dispatch loop, and the checkpoint write must be atomic with respect to it.

**3. Applied fee ids, not only execution ids.** The snapshot carries `appliedExecutionIds` only. A
commission billed separately from its fill (`applyFee`) has no id and no dedup, so a replayed fee
double-charges while the trade beside it correctly deduplicates. `applyFee` needs a fee id and the
snapshot a second set.

**4. Collections cannot be persisted by the scalar SQL mapper.** `StorageMapping` refuses arrays
outright, so neither id set can be a column. Options: a child table keyed by the accounting triple;
a single canonical delimited string (bounded, and a length to declare); or a separate blob store.
This must be decided before a `PositionCheckpoint` schema can be written at all; it is not a detail.

**5. Instrument metadata and its version.** Reproducing a historical interpretation needs the
`InstrumentSpec` that was in force, not today's. A multiplier corrected after the fact silently
re-prices history. The checkpoint must carry the instrument spec version it was computed under.

**6. Pruning needs a stronger guarantee than the boundary gives.** A boundary stops *replay* from
re-delivering an old execution; it does nothing about a **live adapter** re-delivering one, a broker
resending a fill from last week, after the id was pruned. So retention cannot be derived from the
replay horizon alone. It needs either a broker-side guarantee of maximum redelivery age, or
durable dedup outside the pruning window (an execution-id ledger with its own retention), or an
explicit accepted risk. Naming a horizon without one of those is a guess dressed as a policy.

**The unbounded-set problem remains**, and these interact: `appliedExecutionIds` grows forever, and
the obvious fix (prune by horizon) is exactly what item 6 says is unsafe on its own.

**What pins it.** A recovery-equivalence test: process a sequence, checkpoint mid-way, restore, replay
the remainder, and assert the final state is **identical** to uninterrupted processing, including
cumulative totals and the reconciliation residual. Plus a redelivery test across the restore
boundary, and a same-millisecond multi-fill test.

---

## D5. Strategy contract

**Recommendation: strategies react to published position-update events. Synchronous reads are a
same-process convenience that carries no ordering guarantee.**

**Why.** Actor priority (`MultiClientEngine.registerActor(…, highPriority)`) orders *invocation*; it
guarantees the position manager is updated before another fill subscriber runs. It does **not**
guarantee that a *derived* position event has been delivered to that subscriber before it runs. Those
are different properties, and a strategy written against the first while believing the second is
reading state that happens to be fresh rather than state it was told about.

An event-driven contract also survives the two things a synchronous read cannot: a cross-language
actor (the Python side holds no reference to the Java manager) and any future out-of-process split.

**Cost accepted.** A strategy reacting to a published update sees the position one dispatch later
than a synchronous reader would. For a strategy that must act within the same event as its own fill,
that is a real difference and the synchronous accessor is the escape hatch: documented as
participating in no ordering guarantee, and never the mechanism a correctness argument rests on.

**What pins it.** A test with two actors subscribed to the same fill topic, the manager registered
high-priority, asserting (a) the manager's state is updated before the second actor runs, and (b) the
derived position event reaches it only on a later dispatch, so the distinction is demonstrated
rather than assumed. Plus the same test with several events at one timestamp.

---

## Summary

| # | Recommendation | Kernel change needed |
|---|---|---|
| D1 | `InstrumentSpec` beside the events; whole-unit quantities in v1 | none (multiplier is already a constructor argument) |
| D2 | exact addition; division at scale 12 `HALF_EVEN`; persisted 12; presentation per-currency | **Implemented**: scale-12 division and notional-based PnL; policy confirmation and persistence verification remain open |
| D3 | the four-term identity | none (implemented and enforced) |
| D4 | triple identity; execution + fee ids; `(eventTime, sequence)` boundary | **yes**, and six items remain unspecified; not yet a protocol |
| D5 | event-driven; synchronous read is an unguaranteed convenience | none yet (actor wrapper does not exist) |

D2 and D4 are the two that block `PositionState`, because they decide its scales and whether it is a
recovery record at all. See `spec-position-state.md`.
