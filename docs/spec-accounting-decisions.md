# Spec: accounting decisions D1–D5

**Status, 2026-12-04.** D1, D2's numerical policy, D3, D4a, D4b, D4c, D4e, D6 and D7 are decided and
implemented; D4d (retention) is open; D5 awaits confirmation. Each section says which. Every
recommendation was chosen to be the narrowest defensible one for a first release, and where current
behaviour is a *placeholder* for a decision, that is said explicitly.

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
`PositionState.signedPosition` (`int64`) cannot publish, letting the kernel reach a state its own schema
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

**DECIDED and implemented.** Seven terms when the unrealized change is expanded, checked at
runtime after every mutation:

```
net PnL = realized
        + unrealized - openingUnrealized
        + income
        - withholding
        - fees
        - basis adjustments
```

Income and withholding were added after the first five, because a cash distribution is neither
trading profit nor an external contribution and the identity had no term for it. Booking a dividend
as an external cash flow keeps the identity whole while excluding it from performance, which
understates total return on a dividend-paying holding; booking it as realised PnL includes it while
calling it trading profit. Withholding is accumulated separately from fees even though both
subtract, because a reclaim needs tax distinguishable from commission, and folding them would be
arithmetically right while destroying the only thing the distinction is for.

```
equity(t)      = cash(t) + signedPosition(t) x mark(t) x multiplier
netPnl(t)      = equity(t) - openingEquity - cumulativeExternalCashFlow(t)

netPnl(t)     ==  grossRealizedPnl(t)
                + ( unrealizedPnl(t) - openingUnrealizedPnl )
                - cumulativeFees(t)
                - cumulativeAdjustment(t)

where unrealizedPnl(t) = ( signedPosition(t) x mark(t) - signedNotional(t) ) x multiplier
```

**Unrealized PnL comes from the signed notional, never from the VWAP.** The two forms agree only
when the VWAP divides exactly, which is the case that cannot be assumed. The original did this
correctly (`PosPnLTracker:207-208` computes `mark x sgndPos` then `.minus(posVwap)`, where
`posVwap` holds the signed notional) and an earlier draft of this spec regressed from it.

**The terms are separate on purpose.** `grossRealizedPnl` is trading PnL before fees;
`cumulativeFees` nets off separately; `cumulativeExternalCashFlow` changes equity without producing
trading PnL, and must be subtracted or a 10,000 deposit reports as 10,000 of profit;
`openingUnrealizedPnl` is netted out so a period starting mid-life does not report a pre-existing
gain as this period's profit.

**`pnl1 == pnl2` is not a valid invariant.** `fees-only-no-price-move` is the counter-example: a
round trip at an unchanged price with 7.50 of fees each way leaves gross trading PnL at exactly
**0** while equity falls **15**.

### Income and withholding: a paid cash distribution

**Payment basis, and nothing is derived from the position held.** A distribution is booked when it
is paid or debited, never when declared or when entitlement arises. Both amounts come from the
source: entitlement is fixed at the record date and the position now may differ from the position
then, so computing a dividend from current holdings would be wrong exactly when it mattered.

**One atomic operation**, `applyCashDistribution(grossIncome, withholding, eventId)`. Not two
calls: income and withholding share one business event id, so a second call would be suppressed by
the shared applied-id set, booking the gross and silently dropping the tax, and even with separate
ids a refusal between the two would leave the books half-posted. Everything is validated, then cash
and both accumulators move together, then the id is recorded.

**Signed income, positive withholding.** A short position is debited the distribution it owes, so
income carries its direction in its sign. That is a deliberate departure from a fee, whose inputs
must be positive, and the asymmetry is stated rather than discovered: conflating the two is what
made a rebate unbookable. Withholding must be non-negative, because a refund or reclaim is a
different event whose signed semantics are deliberately undefined in v1; the separate accumulator
is what keeps one addable later without another change to the identity.

**Three amounts that must agree exactly.** `CorpAction` carries `grossIncomeAmount`,
`withholdingAmount` and `cashAddend`, and the manager refuses the message unless
`cashAddend == grossIncomeAmount - withholdingAmount`. Three amounts that can disagree are three
chances for the books to be wrong in a way nothing detects afterwards, so the redundancy is checked.

**Deferred beyond v1, as a balance-sheet extension rather than a refinement of this term:**
receivables and payables. Recognising entitlement needs a receivable, and the only assets the
kernel knows are cash and the position, so a receivable has to enter `equity()` or net PnL is wrong
between record date and payment. An unpaid obligation on a short is the same missing item. Both
need a further term, not a change to this one.

**Also deferred:** combined cash-and-share actions, held as unsupported. Booking one would have to
be a single indivisible operation over both effects, and the kernel has one for each separately;
splitting it into two bookings could leave the books half-posted.

### The basis-adjustment term: corporate actions that move cost

A spin-off transfers cost basis to another instrument. The notional falls with no cash, no trade and
no fee, so unrealized PnL rises by the transferred amount while nothing was earned. Without the
term the residual would be **exactly** that amount, which was measured before implementing it.

`applyBasisAdjustment(notionalRemoved, eventId)` is the input; a negative value transfers basis in.

**The term is monetary; the parameter is not.** `notionalRemoved` is in the units of
`signedNotional`, which is quantity x price with no contract multiplier, because that is what it is
subtracted from. Every other term of the identity is monetary, so what accumulates is
`notionalRemoved x multiplier`. Conflating them leaves a residual of
`notionalRemoved x (multiplier - 1)`: zero at multiplier 1, and wrong for every real futures
contract. A CL probe at multiplier 1000 measured -999 on a transfer of 1.

**One state is refused, and no sign rule applies.** A nonzero adjustment on a flat position would
report unrealized PnL on no position, which `PositionSnapshot` already refuses, so a tracker
admitting it could not be checkpointed. Since a flat tracker's notional is zero, zero is the only
adjustment it accepts. No sign relationship between basis and position is required: a long acquired
at a negative price holds a negative notional legitimately, so demanding that the two share a sign
rejects valid states, including a zero-valued adjustment against such a position. Transferring more
basis than is held is therefore permitted, and the identity holds through the negative remainder;
whether a given action should do that is a question about the data, for the caller.

Validation precedes the commit, so a refused adjustment leaves the tracker untouched and its event
id unclaimed, which a corrected retry needs.

**A pure ratio split needs no term**, and this refined the decision as written. Scaling the position
by `r` while preserving the notional, with the caller supplying the correspondingly adjusted mark,
leaves `(position x r) x (mark / r) - notional` and equity both unchanged. Splits balance on the
original four terms. There is deliberately **no split input yet**: adding one is separate work, and
the legacy implementation is not a usable guide, since it built a `BigDecimal` from a `double` and
truncated the position with a `(long)` cast under its own `// TODO`.

### Checked at runtime, not only in tests

`assertReconciled` runs after **every** mutation and throws `IllegalStateException` naming the
operation and the residual. Before this, `reconciliationDiscrepancy()` had nine call sites in tests
and **none** in main, so the spec's "callers should treat it as fatal" was advice to a caller that
did not exist.

A non-zero residual is a defect in `PositionTracker`, never bad input: every input is validated
before it is applied, and the identity is an arithmetic consequence of the state rather than a claim
about the data. So the only safe response is to stop, and to name the operation that broke it rather
than let the discrepancy surface at the next report with the cause gone.

**The residual is mark-independent**, which is what makes the check possible without a price: in
`netPnl(m) - [gross + (unrealized(m) - openingUnrealized) - fees - adjustment]` the `m` terms
cancel, since `netPnl` and `unrealized` both carry `signedPosition x m x multiplier` with opposite
signs. Evaluated at zero for that reason, and `theResidualIsMarkIndependent` pins the property at
four different marks including a negative one.

**Residual tolerance: exactly zero** at calculation scale.

### What pins it

`ReconciliationTest` (7 tests) plus the residual asserted zero at all 25 fixture checkpoints in both
languages. Mutation-tested: dropping the adjustment term, moving basis without recording it, resetting
the adjustment on restore, and corrupting a fee total are each detected, the last **only** by the
runtime assertion.

---

## D4. Checkpoint contents, replay boundary and duplicate handling

**Recommendation.**

**Accounting identity: the triple `(strategyId, portfolioId, instrumentId)`.** One tracker per
triple. The old system keyed its datums by instrument alone and carried strategy and portfolio as
payload: defensible only because a `MonoStrategyPositionManager` is one strategy by construction and
the topic name encoded it (`POS-STATE-PUB_<strategyId>`). Making the triple explicit removes that
implicit dependence on topic naming.

**Execution identity: a deterministically composed, source-scoped event id**, required for
deduplication, not a bare venue ExecID. The adapter encodes a versioned tuple of source namespace,
issuing scope, message kind and source event id into the kernel's existing String. Its contract
specifies which account/business-day/epoch fields are needed and the canonical collision-free
encoding. Retransmission retains the original scope. Unresolved identity must be quarantined,
not guessed. See the identity composition and durable-quarantine rules in `initialtransitioning.md`. **Fee identity** is
separate: a commission billed apart from its fill needs its own id, or a replayed fee double-charges
while the trade correctly deduplicates. D4a settled this by making an id mandatory on every mutating
input and keeping one shared set, so a fee, a cash flow and a basis adjustment each carry one.

**Replay boundary: the last applied journal position, never a timestamp.** Several fills can share a
millisecond, so a timestamp cannot say which of them was included. The checkpoint records the
position in the journal of the last event the manager applied, and replay resumes strictly after it.
The journal must be written in the order the manager applies events, because an offset preserves an
order, it does not establish one.

**Checkpoint contents**: `PositionSnapshot` already carries the accounting half:

| Carried | Why |
|---|---|
| `cash`, `signedPosition`, `signedNotional` | position state; notional rather than VWAP so restoration cannot lose a division |
| `grossRealizedPnl`, `cumulativeFees`, `cumulativeExternalCashFlow` | cumulative totals |
| `cumulativeAdjustment` | the basis-adjustment term, monetary (notional removed x multiplier), without which a restored tracker fails the identity by exactly the transferred amount |
| `openingEquity`, `openingUnrealizedPnl` | the reporting baseline |
| `instrument` | the whole `InstrumentSpec` (`instrumentId`, `multiplier`, `currency`, `quantityScale`), not the multiplier alone: D1 put currency and quantity scale on the spec and the kernel enforces both |
| `appliedEventIds` | one set across every mutating input, not executions alone (D4a); without it the first replayed event after recovery is counted twice |

**Both now carried** beside it: the journal id and the last applied journal position (D4b), and
accounting keyed by the triple identity (D4a).

### D4c: the checkpoint is a file. DECIDED

**A plain JSON file, written temp-then-rename. Not SQL, and not a datum type.**

**What a checkpoint is:** one small record per owner, written periodically by a single writer, read
once at startup, never queried analytically, never shared between processes. That profile wants a
durable keyed write, and a relational database buys nothing for it. JSON stores a set of strings as
an array, which a scalar SQL column cannot do at all.

It follows that the **published view** and the **recovery record** are different artifacts, a
distinction `spec-position-state.md` also draws. `PositionState` is the view, and it may well go to
SQL for history; per run it already goes to a CSV for analysis (D4e). A checkpoint is not an event
anyone subscribes to, and is not a datum.

**The old system had the right store.** It wrote CSV state files per strategy. What was wrong was
the record and the write, not the storage:

| | Old CSV | This design |
|---|---|---|
| **Applied event ids** | absent | present |
| **Replay boundary** | absent | present |
| Opening baseline | absent | present |
| Atomicity | written in place (`flush()`, `close()`), so a crash mid-write lost the state outright | temp-then-rename: the old checkpoint or the new one, never a torn one |
| Values | float-corrupted before being written | exact decimal |
| View and recovery record | one `PositionState` type for both, which is *why* it lacked recovery fields | separated |
| Format | `split(",")`, no escaping, and no way to represent a set at all | JSON |

The first two rows are the point: the old file could restore numbers but could neither prevent
double-application on restart nor say where to resume. It was a **state dump, not a checkpoint**.

Note the last row: `split(",")` cannot hold a set of ids without inventing a nested delimiter, so
the old format would have blocked dedup state as surely as a scalar column would. Representing a set
is the requirement; JSON is the cheapest format that meets it.

**Consequences.** Versioning is a `version` field checked on read, with no generated-schema
machinery. D4d still matters for correctness, but not for size: a file holds a large id set
comfortably.

**What temp-then-rename does and does not give.** It makes the *replacement* atomic, so no reader
ever sees a half-written checkpoint and a crash leaves either the old file or the new one. That is
not the same guarantee as the saved state corresponding to its saved position, and D4b's "capture
state and boundary atomically" must not be read as satisfied by the rename. The two are independent:
a coherent pair can be written non-atomically and torn, and a torn pair can be installed perfectly
atomically. Both are required, and the capture one belongs to the protocol in D4b, not to the file
format.

**One file per manager, not per tracker**, so that checkpointing many trackers together is one
atomic rename. A file per tracker would lose cross-tracker atomicity, which is the one thing a
database would otherwise have given us.

### Untracked positions: the blacklist is a lifecycle state, not a file split

The old system kept a **second** state file per strategy for "blacklisted" securities. That is not
an artefact of file layout; it is a real requirement, and it shapes the checkpoint.

A security becomes untracked when it is delisted, or changes ticker and the new one is not in the
followed universe. The position still exists and its accounting must keep marching forward, but it
**cannot be marked live**: there is no current price to mark against. The state is **reversible**: if
the security is relisted or returns to the followed universe, it is un-blacklisted and resumes
normal marking.

What that means here:

- A tracker needs a **markable** flag, or equivalently a recorded reason it cannot be marked. Its
  cumulative totals and position stay valid; only mark-dependent figures are unavailable.
- Mark-dependent figures must be reported as **unavailable rather than stale**. The old code used
  `NaN` as the absent-price sentinel, with commented-out NaN debugging left in the source as
  evidence of past trouble. A restored manager must not re-report a last-known mark as a live one.
- The kernel already tolerates this, almost by accident: `mark` is a parameter to each query rather
  than stored state, so an unmarkable position simply has no caller supplying one. What is missing
  is somewhere to record *that it is unmarkable and why*, which belongs in the checkpoint.
- The transition is two-way and must be recorded as an event, not inferred, so a replay reproduces
  the same blacklisting at the same point.

Open, and now explicitly part of D4b/D4d rather than forgotten: whether an untracked position
continues to accrue anything at all (fees and cash flows can still arrive on a delisted name), and
how a final disposition (write-off, cash-in-lieu, delisting proceeds) is represented.

### D4a: identity and event ids. DECIDED and implemented

**One applied-event id set, and an id is mandatory on every mutation.**

Before this, of four mutating inputs exactly one could be deduplicated: `applyTrade` took an
*optional* execution id, while `applyFee`, `applyExternalCashFlow` and `applyBasisAdjustment` had no
id at all. On replay a trade deduplicated correctly while the fee beside it **double-charged**, and
a replayed dividend or spin-off applied twice. Framing this as a fee problem understated it: it is wider than
fees, and worse than it looks, because double-applying a fee leaves the books **internally
consistent**, so `assertReconciled` cannot catch it. The numbers are simply wrong.

| Input | Signature |
|---|---|
| trade | `applyTrade(side, qty, price, eventId)` / `(..., fee, eventId)` |
| fee | `applyFee(amount, eventId)`, `applyFeeInCurrency(amount, currency, eventId)` |
| cash flow | `applyExternalCashFlow(amount, eventId)`, `applyExternalCashFlowInCurrency(...)` |
| corporate action | `applyBasisAdjustment(notionalRemoved, eventId)` |

**One set, not one per kind.** Four sets would mean four persistence problems instead of one, and a
new input kind would mean a new set. The cost is that ids must be unique **across** kinds, which a
venue execution id and a fee id naturally are; a caller minting its own should namespace them. The
shared set is tested directly: an id reused for a different kind is still a duplicate.

**Mandatory, not optional.** An event that cannot be deduplicated is a recovery hazard that only
surfaces after a restart, when the double-applied event is indistinguishable from a genuine second
one. Refused at the boundary instead, where the gap can be fixed.

**Duplicates are reported, not swallowed.** The three non-trade inputs return `boolean`: `true`
applied, `false` already seen. A caller can tell a redelivery from a new charge. A trade keeps
reporting `TradeOutcome.Kind.IGNORED_DUPLICATE`.

**A refused event does not claim its id**, so a corrected retry is not swallowed as a duplicate.
Same property the trade-atomicity work established, now holding for every input.

**An API hazard found while implementing this.** With the id mandatory, `applyFee(BigDecimal,
String)` became ambiguous between a currency and an id, and the compiler silently chose: a call
meaning `applyFee(amount, "EUR")` resolved to the id form and booked the fee under event id "EUR"
instead of rejecting the currency. A test caught it. The currency-checked variants are therefore
**named** (`applyFeeInCurrency`) rather than overloaded, so the mistake is not expressible.

### D4a: the accounting identity

**On the checkpoint, not the tracker.** `PositionTracker` stays a pure calculator with no notion of
who owns it, which is what keeps it testable without an engine. The triple
`(strategyId, portfolioId, instrumentId)` becomes the checkpoint's key, supplied by whatever owns
the collection of trackers. The old system keyed by instrument alone and let the topic name imply
the strategy; making the triple explicit removes that implicit dependence on naming, without giving
the arithmetic an identity it never uses.

### D4b: the replay boundary and the recovery protocol. DECIDED and implemented

The protocol below, built as `EventJournal`, `ManagerCheckpoint` and `PositionManager.restore`, and
pinned by `RecoveryEquivalenceTest`: a run interrupted mid-sequence reaches a state identical in every
tracker field, event state, incident and mark to running straight through.

- **The journal is written by the manager, in application order**, as a step of its own transition,
  not by a subscriber: a held fill is applied when its instrument arrives, so dispatch order is not
  application order. Write-ahead on every offer, so replay is re-offering through the ordinary
  `accept` overloads, not a recovery-only branch.
- **A generated journal id** in the header, recorded by every checkpoint beside its position, so an
  offset cannot be read against a different or recycled journal.
- **A torn tail is repaired on open**, by cutting back to the last complete record, and a complete
  record that will not decode is corruption and refuses to open. Opened **read-only** for replay of
  another run's journal, nothing is repaired: the interrupted record is skipped instead (D4e).
- **Coherent capture**: `checkpoint()` syncs the journal first, then captures state and position as
  one observation on the single dispatch thread, so no checkpoint names a position beyond the durable
  one. Temp-then-rename then makes the replacement atomic; both properties are needed (D4c).
- **The durable boundary is a position, not a flush**: the journal reports a durable position, and
  under `PER_EVENT` durability no booking is announced before it is covered (D4e).
- **What is owed survives a restart.** Every booking not yet published is an unannounced update in
  the checkpoint; a restored publisher delivers them. Checkpoint **version 4**, with one published
  view per booking; older files migrate on read where the file establishes the answer. A
  version-3 pending entry states whether the state was owed and migrates. **A version-1 or
  version-2 file with pending entries is refused, a declared compatibility break** (2026-12-03): those
  versions never recorded whether the state reached subscribers, so completing the event could lose a
  point and keeping it owed could send one twice. No such file exists outside a test. Without pending
  entries such a file is unambiguous and still reads.

### Still open: D4d

| | Decides | Blocks |
|---|---|---|
| **D4d** | retention: every id kept in v1; bounding it needs a scoped business-event sequence or a redelivery contract | operational safety, and the size of a checkpoint over a long chain of runs (D4e) |

### D4e: persistence across runs: one folder per run, chained by resume. DECIDED 2026-11-27

**Decided with the original author, and implemented as `ManagerStore`.**

**One view is published.** `PositionState` only. The compact `Position` it used to accompany carried a
subset of the same fields and added a second publication per event that could succeed or fail
independently, which is where the per-output obligations and both recovery-delivery defects came
from. A revaluation is told from a booking by `positionPoint` (`ID_MARK`). The portfolio-level
aggregate is the portfolio layer's, later.

**JSON for recovery, CSV for analysis.** The journal and checkpoint hold mixed record types with
nullable fields and exact decimals, must be lossless, and are read by nothing but a restore: JSON.
The analysis trail is a flat, homogeneous table: CSV, as the original manager's per-strategy state
file was, with RFC 4180 quoting, decimals as written and absent as empty.

**One folder per run, never appended across runs.** Inside the run folder, a subfolder per manager,
named after it so two managers in one run cannot collide:

```
<run>/<name>/
  <name>-checkpoint-start.json   the state this run started from: empty, or resumed
  <name>-checkpoint.json         the latest state, replaced atomically; the final one at shutdown
  <name>-journal.jsonl           this run's inputs only, starting empty
  <name>-states.csv              every published state, for analysis
```

**A restart is a new run.** It reads its predecessor's latest checkpoint, replays that run's journal
past it (non-empty only after a crash), writes the result as its own start checkpoint and begins an
empty journal. Each checkpoint records the run folder it resumed from, so the history is the chain of
run folders, and each folder can be audited alone: its start checkpoint plus its journal reproduce
its final checkpoint. **The predecessor's folder is only read**, its journal opened read-only, because
that run's record must stay as that run left it.

**When it writes**: the start checkpoint when the actor starts, after the engine has created the run
folder; a checkpoint every N bookings if configured; the final one at shutdown and, best-effort, on
abort, since an essential failure halts the books at exactly the state to resume from. A resumed
actor delivers what its predecessor still owed on its first dispatch, under the new run's clock.

**Durability is explicit, not inferred.** `PER_EVENT`, the default, forces every booking to disk
before it is announced. `AT_CHECKPOINT` forces only at checkpoints, so a host failure can lose
bookings announced since the last one: right for a replay, which can be run again, wrong for a live
run. An actor cannot see the engine's operating mode, and silently relaxing durability on a guess is
the wrong default to get wrong.

**Marks are part of the recoverable state, per instrument.** A checkpoint carries the latest accepted
mark of every instrument, each with its own time, and accepted quotes are journalled, so a restore
reproduces each instrument's valuation as the manager knew it, whether the mark was checkpointed or
only journalled. A checkpoint does not wait for, or require, a common mark time across instruments:
the books do not depend on marks at all, and a recovery reproduces what was known. A valuation of
every position at one common time is a reporting need (the original's end-of-day files), not a
recovery one. Pinned by `everyInstrumentsMarkIsRecoveredWhetherCheckpointedOrOnlyJournalled`.

**Not decided here**:

- **Quote durability: accepted as it is (decided 2026-12-01, option a).** `PER_EVENT` forces the
  journal per booking, not per quote, so a host failure can lose the last accepted quotes and restore
  a mark older than a valuation already published from it. The books are unaffected and the next
  quote corrects the mark; forcing per quote would put an fsync on every quote of a live feed.
- **Staleness after a restart.** A restored mark still reports `AVAILABLE` with its old `markTime`;
  marking it stale needs a clock the manager deliberately lacks.
- The checkpoint still grows over a chain, because it carries every applied id (D4d), and a live run
  of several days has one long journal, which can be segmented later without changing this layout.

### The four protocol items, and where each stands

| Item | Status |
|---|---|
| 1. The journal and its offset | **Implemented** (D4b): `EventJournal`, written by the manager in application order, with identity, partial-tail handling and a durable position. Rotation is not needed within one run's folder (D4e) |
| 2. Coherent capture | **Implemented** (D4b): sync first, then one observation |
| 3. Instrument metadata version | **Accepted limitation**, by D1 |
| 4. Retention | **Open** (D4d): every id kept in v1 |

The reasoning below is kept as it was written, because it is why the implementation is shaped as it
is.

The recovery protocol itself, to be specified against the points below:

1. Journal every input in the order the manager applies it.
2. Capture an immutable snapshot of the manager together with the journal position of the last
   event it applied.
3. Publish that checkpoint only once the referenced journal prefix is durable.
4. On recovery, restore the snapshot and replay strictly after the recorded position.

Grouped journal writes are compatible with this. The requirement is not one fsync per record but a
**defined durable boundary**, reached before those events are acknowledged or referenced by a
checkpoint.

The above fixes the identity and the status line's accounting half. These remain open, and each can
silently break recovery:

**1. The journal itself, and the offset that indexes it.** The boundary is a position in an
append-only journal of every position-affecting event, captured as an offset rather than as a time.
An offset is single and monotone by construction, so it needs no cross-topic ordering rule and no
reproducible sequence counter.

That is a property of the *index*, not of the data. An offset **preserves** an order; it does not
establish the right one. The journal must therefore record events in the order the manager actually
applied them, which makes the write a step of the manager's own transition rather than an
independent subscriber's side effect. Recording arrival order and then replaying through an
event-time sorter is a different computation and can produce a different state from the run being
recovered, even though every record is present and the offsets are sound.

Still unspecified, and each needed before the journal can be relied on: **journal identity and
generation**, so a checkpoint's offset cannot be read against a different or recycled journal;
**rotation**, so the boundary survives the file it points into being closed; **partial-tail
handling**, since the last record after a crash may be truncated and must be discarded rather than
parsed; and **checkpoint durability** itself, which is ordered after the journal prefix it
references and not before. (When this was written there was no datum type for a fill, so nothing was
journalled; all of it is now implemented, see D4b.)

Beacon's `JsonlWriterGateway` could not serve as the journal, which is why `EventJournal` exists in
finance, and the reason was not its
batch size. **Flushing is not synchronisation**: `BufferedWriter.flush()` hands bytes to the
operating system, which is enough to survive the process dying and not enough to survive the host
or power failing. So the gateway's flush every 100 events bounds only the process-crash case, to
the unflushed tail, and nothing bounds the host-failure case, because `fsync` is never called at
all. Quoting a maximum loss of 100 records states a bound the code does not establish.

What is needed is the durable-prefix contract, not a flush per record: the journal must expose a
position up to which records are **durable**, and no event may be acknowledged, nor referenced by a
published checkpoint, until that position covers it. Batched synchronisation satisfies this
perfectly well and is the normal way to make it affordable, since the cost is paid per boundary
rather than per record. The gateway therefore needs a real `fsync` and a way to report the durable
position, plus append-only opening: its default `TRUNCATE_EXISTING` would delete the journal on
restart, which is a separate and more immediate defect. And the journal is not only fills: a split or a dividend moves
the position with no trade, so corporate actions belong in the same stream, or replay across an
ex-date rebuilds the wrong state while staying internally consistent.

**2. Coherent capture of accounting state and offset together.** The status line and the offset are
read at different instants unless something makes them one observation. A capture taken after event
*n* but recording offset *n-1* replays *n* twice; the reverse loses it. The snapshot must be taken
as one immutable value at a point where no mutation is in flight, carrying the position of the last
event applied *into that value*.

Temp-then-rename does not supply this. It makes the replacement atomic, which is a guarantee about
what a reader can observe, not about whether the two halves agree. Nor does ordering alone: the
checkpoint must additionally be published only after the journal prefix it references is durable, or
recovery can restore a state that refers forward to events the journal no longer contains.

**3. Instrument metadata and its version.** Reproducing a historical interpretation needs the
`InstrumentSpec` that was in force, not today's. A multiplier corrected after the fact silently
re-prices history. Carrying the spec version in the record would fix it; D1 decided against a spec
version for v1, so this is an accepted limitation rather than an oversight, and reinterpretation
stays undetectable until that decision changes.

**4. Retention: for v1, keep every id.** A checkpoint does not bound duplicate history. Folding an
event's financial effect into the cumulative totals preserves the *numbers*; it does not preserve
the ability to recognise that event if it arrives again. The two are independent, so "the id set
only needs to span the boundary to now" is false as a general claim: it holds for replay, which is
bounded by the offset, and not for redelivery, which is not bounded by anything the checkpoint
knows.

A watermark does not rescue it on its own, because a watermark can only help if an arriving event
can be classified against it, and a redelivered old execution **acquires a new journal position**.
Its offset therefore says nothing about its age, and the only thing that could is a property of the
event or its source.

So bounded retention requires one of: a business-event sequence with an explicit source and stable
business-day/epoch scope that preserves the original event's position across redelivery, a
stated redelivery contract from the venue or broker bounding how old a resend can be, or a durable
deduplication mechanism outside the pruning window with its own retention. Absent one of those,
**retaining every id without pruning is the defensible v1 position**: a file holds a large set
comfortably, and the cost of growth is operational while the cost of a silent double count is not.
Pruning becomes a decision when one of the three is available, not before.

A bare FIX `MsgSeqNum` is a transport sequence, not that business-event sequence. FIX sequences
can persist across reconnects; they do **not** necessarily reset on every logon. Negotiated reset
procedures exist, including reset at connection establishment. Neither a new transport sequence
nor a new journal offset establishes the age of a redelivered execution. Even a scoped business
sequence requires a source contract for resets, gaps, corrections and redelivery, plus a persisted
retention boundary and handling for events outside it; adding a date field alone does not prove
pruning safe. V1 therefore keeps every applied id.
Source: [FIX Session Layer, sections 4.4.2–4.4.3](https://www.fixtrading.org/wp-content/uploads/download-manager-files/FIX_Session_Layer_June_2020.pdf).


**What pins it.** A recovery-equivalence test: process a sequence, capture mid-way, restore, replay
the remainder from the recorded offset, and assert the final state is **identical** to uninterrupted
processing, including cumulative totals and the reconciliation residual. Plus a redelivery test
across the restore boundary, a same-millisecond multi-fill test, a late-arriving fill whose event
time precedes records already journalled, and a journal whose write order differs from application
order, which must be detected rather than silently replayed into a different state.

---

## D6. Valuation points: SOD, EOD and intraday. DECIDED 2026-12-01

**Decided with the original author.**

**What a valuation point is.** At a scheduled time T the manager publishes one `PositionState` for
**every** position it holds, all with `stateTime = T` and `positionPoint` saying which point:

| Point | Default | Original vocabulary |
|---|---|---|
| `SOD`, start of day | 10:00 UTC | `SOD` |
| `EOD`, end of day | 22:00 UTC | `EOD` |
| `IDY`, intraday | every hour | new: the scheduled counterpart of the per-quote `ID_MARK` |

Each position is valued at the **latest mark known for its instrument at T**, carrying that mark's
own `markTime`, so the age of each security's price is visible on the point; an instrument never
quoted is `NO_QUOTE`. Flat positions are included, so an `EOD` reports the realized PnL of a position
closed during the day. The points go into the states CSV like any other state, so filtering on `EOD`
gives the original's end-of-day file.

**This is a reporting policy, not a recovery one.** D4e's recoverable state is what the manager
knew, per instrument; a valuation point is a published view of every position at one common time.

**The rules:**

1. **Quotes no longer publish by default.** A quote updates the mark silently; states are published
   on bookings and at valuation points. Publishing an `ID_MARK` state per holder on every quote stays
   available (`onEveryQuote`) and is off by default, because on a live feed it floods the bus and the
   CSV.
2. **IDY runs only from SOD to EOD**, on whole hours UTC, and is skipped where it coincides with SOD
   or EOD.
3. **Every calendar day** for now; a trading calendar (weekends, holidays) is deferred.
4. **EOD also writes a checkpoint** when a store is attached, so each day boundary is a resume point
   (`store.checkpointAtEod`, on by default).
5. **No catch-up after a restart.** A point whose time passed while nothing was running is not
   emitted late; the gap is visible as a missing point.
6. **A quote stamped exactly at T counts.** The valuation clock is registered after the quote feeds,
   so the engine's equal-time tie-break, registration order among equal priorities, dispatches the
   quote first.

**How it is triggered.** The manager stays clockless: a valuation clock gateway emits pulse-data's
`HeartBeat`, keyed `SOD`, `EOD` or `IDY`, on a valuation topic the manager subscribes to. No new
schema, the same behaviour in replay and live, and the points appear in the recording.

**Where it is configured.** The `finance.position-server` section of the run configuration
(pulse-beacon `docs/pulse-run-config.md`), bound to `PositionServerConfig`:

```yaml
components:
  PositionManager:
    kind: finance.position-server
    valuation:
      sod: "10:00Z"          # or omit the key to keep the default; null disables it
      eod: "22:00Z"
      intraday: PT1H         # null disables intraday points
      onEveryQuote: false
    failure: HALT            # HALT | CONTINUE
    store:
      durability: PER_EVENT  # PER_EVENT | AT_CHECKPOINT
      checkpointEvery: 0     # bookings; 0 means start, end and EOD only
      checkpointAtEod: true
```

---

## D7. Corrections: voids and replacements by replay with exclusion. DECIDED 2026-12-04

**Decided with the original author.**

**The mechanism.** A void for a booked event of position X marks it `VOIDED` and rebuilds X: a
fresh tracker with the same instrument spec, re-applying every event booked against X in the order
it was applied, without the voided one. Nothing is reversed by an opposite trade, so realized PnL,
cash, income, withholding and fees come out exactly as if the voided event had never been booked;
the reconciliation identity is asserted at every step of the replay. The rebuild is built aside and
swapped in only on success: a replay the kernel refuses (a reverse split made fractional by the
removal, say) holds the void and leaves the books untouched.

**The ledger is the replay source, not the journal.** Since D4e a run's journal holds only that
run's inputs, so it cannot reach a fill booked in an earlier run; the ledger carries every booked
event with its payload across the whole chain of runs. Replay needs the order events were
**applied**, which arrival order is not (a held fill is applied later), so each booked entry carries
a `bookedSeq`, persisted from checkpoint **version 5**.

**Retained, never deleted.** The original stays in the ledger as `VOIDED` with its payload; the void
is booked like any event; the replacement is an ordinary event with its own id. All three are in
the journal and the checkpoint. A redelivered original or void is a duplicate.

**The decisions:**

1. **A replacement takes the voided event's place** in application order, on the same position:
   a corrected fill is the same trade at the same moment, so later sells realize against the cost
   basis as it truly was. It may arrive before the void (moved into place when the void is applied)
   or after it (the slot is kept, across restarts, until it arrives). A replacement on another
   position is an ordinary event where it stands: a slot is a place in one position's history.
2. **A correction publishes `COR-` and the corrected event's point**: `COR-TRD` for a trade,
   `COR-CASHFLOW` for a charge, `COR-CACT` for a corporate action, both for the void's state and for
   a replacement moved into a slot.
3. **History restored from a checkpoint older than version 5 has no recorded order**, so a void
   reaching into it is held, naming the reason, rather than replayed in a guessed order.
4. **Splits: the valuation floor follows the splits still in the books, and a mark is kept only if
   it was taken after the floor.** The quotes reflect the market, not the books: after voiding a
   split that never happened, a later mark is in the market's real units and stays; a replacement
   split effective after the mark makes it pre-split, and it goes. The same rule applies when a
   split is booked, so a late-arriving split no longer discards a valuation taken after it. A mark
   withdrawn earlier is not brought back: only the latest is kept, and the position reports
   `NO_QUOTE` until the next quote.
5. **A void arriving before its target** is held as a reconciliation item; when the target arrives
   it is recorded `VOIDED` and never booked. A void for an event that was held, never booked,
   voids it without moving any position.
6. **Refused as unsupported, each held with its reason**: voiding a void, voiding a replacement whose
   void has not been applied, voiding reference data or quotes, and a void whose position disagrees
   with its target's.

**What pins it.** `CorrectionTest` compares every correction with a reference manager that never saw
the voided event, or saw the corrected one in its place from the start, over the whole tracker
snapshot: a bust after later fills built on it, a price correction (and that the slot matters), a
replacement before and after its void, charges, distributions, splits that never happened and
replacements effective later and earlier, held and missing targets, duplicates, refusals, a refused
replay, pre-version-5 history, and restarts: a void in a journal tail, a void in a later run of a
fill from an earlier one, and a replacement awaited across a restart.

**Not decided here.** A corporate action carrying `supersedesEventId` is the same act as a void
with a replacement and is still held; applying it through this mechanism is the natural next step.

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
| D3 | the reconciliation identity: realized, unrealized change, income, withholding, fees, basis adjustment | none (implemented and enforced) |
| D4 | triple identity; a mandatory id on every mutating input, one shared set; the last applied journal position as the boundary; the checkpoint a file; one folder per run, chained by resume (D4e) | **Implemented** (D4a, D4b, D4c, D4e); retention (D4d) open, instrument versioning an accepted limitation |
| D6 | scheduled SOD, EOD and intraday valuation points for every position; quote-driven publication off by default | implemented in the actor and a valuation clock |
| D7 | corrections by replay with exclusion; replacement in place; originals retained as `VOIDED`; `COR-` points | implemented (`accept(EventVoid)`, ledger `bookedSeq`, checkpoint v5) |
| D5 | event-driven; synchronous read is an unguaranteed convenience | awaiting confirmation; its prerequisite, essential-actor failure in pulse-beacon, is met |

D2 and D4 are the two that block `PositionState`, because they decide its scales and whether it is a
recovery record at all. See `spec-position-state.md`.
