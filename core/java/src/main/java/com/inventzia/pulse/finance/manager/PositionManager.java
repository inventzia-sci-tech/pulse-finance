/*
 * SPDX-License-Identifier: AGPL-3.0-or-later OR LicenseRef-Inventzia-Commercial
 * Copyright (c) 2013-2026 Magrino Bini, Paola Apruzzese, Inventzia Science and Technology Ltd.
 *
 * This file is part of pulse-finance.
 *
 * pulse-finance is dual-licensed:
 *   - Under the GNU Affero General Public License v3.0 or later (see LICENSE-AGPL-3.0).
 *   - Under a commercial license (see LICENSE-COMMERCIAL.txt).
 *     Contact operations@inventzia.com.
 */
package com.inventzia.pulse.finance.manager;

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.InstrumentSpec;
import com.inventzia.pulse.finance.position.PositionSnapshot;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.position.Side;
import com.inventzia.pulse.finance.reference.InstrumentCatalog;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Owns a collection of {@link PositionTracker}s and books events into them.
 *
 * <p>The component between the datums and the kernel, and the thing whose absence left five
 * schemas and an accounting kernel with nothing joining them. D4a named the accounting identity as
 * "the checkpoint's key, supplied by whatever owns the collection of trackers"; this is that
 * owner.
 *
 * <p><b>The rewrite of the old MonoStrategyPositionManager, not a port of it.</b> That class
 * dispatched on {@code getDatumIntId()} through a single {@code switch} of about 350 lines across
 * eleven datum types. Here each type has its own {@code accept} overload, which the compiler
 * checks, and the decomposition is what pulse-beacon's typed {@code onEvent(Topic<P>, P)} wants
 * anyway. "Mono" is also gone from the name: the old class served one strategy and let the topic
 * name carry which, while this keys trackers by the full identity triple.
 *
 * <h2>Post-split quote eligibility is an adapter contract, not an inference</h2>
 *
 * <p>When a split applies, the instrument's unit changes, and every price per unit observed before
 * it is in the old unit. Valuation is therefore withdrawn and a <b>valuation floor</b> is recorded
 * at the action's event time, kept in the checkpoint and independent of whatever mark is or is not
 * in force: the floor must outlive the mark it invalidated, or a restart would forget that the
 * unit ever changed. A quote whose {@code quoteTime} is at or before the floor is refused.
 *
 * <p><b>That rule is a proxy, and the proxy is only as good as the adapter.</b> A timestamp says
 * when a market was observed, not which unit its price is expressed in, so arrival after the split
 * is not proof of post-split pricing: a feed that is slow to adjust can publish a pre-split price
 * stamped after the ex-date, and nothing in the message would distinguish it. What the manager can
 * enforce is a necessary condition; the sufficient one has to come from the publisher. An adapter
 * feeding this manager must therefore guarantee:
 *
 * <ul>
 *   <li>{@code quoteTime} is the <b>venue's observation time</b> for the market, not the time the
 *       adapter received, parsed or forwarded it. A receipt time is monotonic in arrival and says
 *       nothing about pricing basis, which is precisely the inference being avoided.</li>
 *   <li>Prices are expressed in the units in force <b>at that observation time</b>. A feed that
 *       restates history in new units must restamp it, and a feed that cannot must not be used as
 *       a valuation source across an action.</li>
 *   <li>The corporate action's {@code eventTime} is the moment the new unit takes effect on that
 *       venue, so that the floor divides the two regimes rather than falling inside one.</li>
 * </ul>
 *
 * <p>The residual risk is named rather than hidden: a publisher that violates the first two can
 * still mark a post-split position at a pre-split price, and no rule available here would catch
 * it. Closing it needs the quote to carry its own pricing basis: a unit or adjustment-sequence
 * number the manager could compare rather than infer, which is a schema change deferred, not an
 * oversight. Until then the floor is the strongest rule a timestamp supports, and that is said in
 * the quarantine receipt so a reader of the incident is not misled about what was proved.
 *
 * <h2>External input never throws; it quarantines</h2>
 *
 * <p>This is the contract that shapes every method here. A fill for an unknown instrument, a
 * charge in the wrong currency, a side code nobody recognises: these are things feeds do, not
 * defects, and crashing a run over one would be worse than the problem. They are held in the
 * {@link Quarantine}, unbooked, with a reason, and no event id is consumed, so each can be applied
 * normally once its blocker clears.
 *
 * <p>What does throw is a defect in this code or in the kernel: a reconciliation residual, or a
 * tracker that cannot be constructed from a spec the catalog already validated. The distinction is
 * deliberate, and it is the distinction the old system lacked, where bad input and broken
 * arithmetic both ended up as a logged line.
 *
 * <h2>What the kernel does not check, and so this must</h2>
 *
 * <p>{@code applyTrade} validates side, quantity, quantity scale, price and event id, and does
 * <b>not</b> validate currency: only the fee and cash-flow entry points do, through
 * {@code requireSameCurrency}. That is defensible in the kernel, where currency lives on the
 * {@link InstrumentSpec} and a trade had no currency of its own to disagree with. Now that an
 * {@link Execution} carries one, the two can disagree, and nothing below this class would notice.
 * So the currency check for trades lives here.
 *
 * <p>Not thread-safe, deliberately: one manager per dispatch thread, like the trackers it owns.
 */
public final class PositionManager {

    private final InstrumentCatalog catalog;
    private final Map<AccountingIdentity, PositionTracker> trackers = new LinkedHashMap<>();

    /**
     * The mark in force per instrument, keyed by instrument rather than by position.
     *
     * <p>One mark serves every strategy and portfolio holding the instrument, which is why
     * {@link Quote} routes on the instrument while {@link PositionState} routes on the accounting
     * identity.
     */
    private final Map<String, Mark> marks = new LinkedHashMap<>();

    /**
     * The time before which a quote is not eligible to mark an instrument, per instrument.
     *
     * <p>Set when a split invalidates the mark. Withdrawing the mark alone was not enough: it took
     * the {@code markTime} with it, and the staleness rule reads that, so replaying the exact
     * pre-split quote was accepted and reinstated the pre-split price. The floor outlives the mark
     * precisely so that rule survives the mark's absence, and it is checkpointed for the same
     * reason: a restart must not accept a quote the run before it had ruled out.
     *
     * <p><b>What this rule actually is.</b> Temporal eligibility, which is a proxy for "quoted in
     * post-split units" and not proof of it. A quote timestamped after the split is assumed to be
     * in the new units because that is all a timestamp can support. Proof would need the quote to
     * name the corporate action it follows, or to carry a units epoch the instrument also
     * publishes, and neither exists; the proxy is stated here rather than left to be inferred.
     */
    private final Map<String, Long> valuationFloor = new LinkedHashMap<>();

    /** Instrument descriptions as published, kept for provenance in the checkpoint. */
    private final Map<String, Instrument> instrumentsInForce = new LinkedHashMap<>();

    /** Null until a journal is attached: a manager with none books but cannot be recovered. */
    private EventJournal journal;

    /**
     * Updates booked but not yet announced, each holding the state captured when it was applied.
     *
     * <p>Kept so that a deferred publication reports what happened rather than what the tracker
     * has since become, and so that bookings a replay performed are still owed to subscribers.
     * Entries leave on {@link #markPublished}.
     */
    private final Map<String, PositionUpdate> unannounced = new LinkedHashMap<>();

    /**
     * Replacements an applied void is still waiting for, by replacement event id, with the
     * application slot of the event they correct (D7). When one arrives it is booked into that
     * slot, so a corrected trade takes the place in history of the trade it corrects.
     */
    private final Map<String, Long> replacementSlots = new LinkedHashMap<>();

    /**
     * The one record of what happened to every received event: held, booked, published.
     *
     * <p>Manager-wide, and that is the point. The kernel's applied-id set lives on each tracker,
     * so an id reused with <em>different attribution</em> reaches a different tracker and is not a
     * duplicate there at all: it books a second position out of nothing. Only a record held above
     * the trackers can see that, which is why identity belongs at this boundary rather than in the
     * kernel, whose simple per-tracker set stays unchanged.
     *
     * <p>Declared before {@link #quarantine}, which reads held-ness from it: the quarantine is a
     * view plus an incident store, not a second place a held event could live.
     */
    private final EventLedger ledger = new EventLedger();

    private final Quarantine quarantine = new Quarantine(ledger);

    public PositionManager() {
        this(new InstrumentCatalog());
    }

    /** For a manager sharing reference data with others, or starting from a populated catalog. */
    public PositionManager(InstrumentCatalog catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    /**
     * Attach a journal, so this manager's offers are recorded and it can be recovered.
     *
     * <p>Optional on purpose. Without one the manager books correctly and cannot be restored, which
     * is the right arrangement for tests and for a run nobody intends to resume; a silent
     * half-journalled state would be worse than none.
     */
    public void attachJournal(EventJournal journal) {
        this.journal = Objects.requireNonNull(journal, "journal");
    }

    public Optional<EventJournal> journal() {
        return Optional.ofNullable(journal);
    }

    /**
     * Whether each applied booking is forced to disk before its result is returned.
     *
     * <p>On by default, which is what makes "nothing is announced that a host failure could lose"
     * true. Off, the journal is forced only when a checkpoint is taken, so a host failure can lose
     * bookings already announced since the last one: the right trade for a replay, which can simply
     * be run again, and the wrong one for a live run. Set by {@link ManagerStore} from its
     * {@link ManagerStore.Durability}.
     */
    void syncEachBooking(boolean sync) {
        this.syncEachBooking = sync;
    }

    boolean syncsEachBooking() {
        return syncEachBooking;
    }

    private boolean syncEachBooking = true;

    // ------------------------------------------------------------------
    // Reference data
    // ------------------------------------------------------------------

    /**
     * Take a published instrument description.
     *
     * <p>Unlike the event overloads, a malformed instrument <b>throws</b>. Reference data is
     * published by us rather than by a venue, so a bad multiplier is a defect in our own data
     * rather than something a counterparty did, and it must not be absorbed silently: every
     * position in that instrument would be wrong. See {@link InstrumentCatalog#accept}.
     *
     * <p><b>An effective description releases what was waiting on it</b>, and the released
     * outcomes come back on the result. That belongs here rather than in a publisher because the
     * release has to happen at the same point in the sequence live and replayed; see
     * {@link ReferenceOutcome} for the divergence that proved it.
     *
     * @return whether this became the effective description, and what it released
     */
    public ReferenceOutcome accept(Instrument instrument) {
        Objects.requireNonNull(instrument, "instrument");
        InstrumentSpec incoming = InstrumentCatalog.toSpec(instrument);   // validates first
        Optional<InstrumentSpec> inForce = catalog.specFor(instrument.instrumentId());
        Optional<Long> heldAsOf = catalog.asOfTimeFor(instrument.instrumentId());

        // Only an update that would actually take effect can be an accounting-spec change. A
        // description older than the one in force changes nothing, so it must reach the catalog
        // and be ignored there, exactly as it would with no tracker present: refusing it would
        // turn the catalog's stale-update rule into an exception depending on whether anything had
        // traded. Equal asOfTime is left to the catalog too, which already separates an exact
        // redelivery from a same-instant conflict and says so more precisely than this could.
        boolean wouldTakeEffect = heldAsOf.isEmpty() || instrument.asOfTime() > heldAsOf.get();

        if (wouldTakeEffect && inForce.isPresent() && !inForce.get().equals(incoming)
                && hasTrackerFor(instrument.instrumentId())) {
            throw new IllegalStateException(
                    "instrument '" + instrument.instrumentId() + "' already has open accounting "
                    + "and its accounting spec would change: in force " + inForce.get()
                    + ", incoming " + incoming + ". Refused, because a tracker keeps the spec it "
                    + "was created with while validation would use the new one, so fills would be "
                    + "checked against a multiplier or currency the arithmetic is not using. "
                    + "Replacing the tracker's spec silently would be worse: every figure already "
                    + "booked was computed under the old one. Changing an accounting spec needs an "
                    + "explicit migration that rebuilds affected trackers, which does not exist "
                    + "yet. Descriptive changes are accepted, since they leave the spec equal.");
        }
        boolean effective = catalog.accept(instrument);
        if (!effective) {
            return ReferenceOutcome.of(false, List.of());
        }
        instrumentsInForce.put(instrument.instrumentId(), instrument);
        if (journal != null) {
            journal.append(instrument);         // reference data is replayed like any other input
        }

        // Release what was waiting, here and now, so a replay reaching this record releases at the
        // same point. Only events for this instrument: another instrument's hold is not unblocked
        // by this description, and retrying it would merely re-record why it is stuck.
        List<IngestionResult> released = new java.util.ArrayList<>();
        for (EventLedger.Entry held : ledger.inState(EventState.HELD)) {
            if (instrument.instrumentId().equals(instrumentIdOf(held.payload()))) {
                released.add(reoffer(held.payload()));
            }
        }
        return ReferenceOutcome.of(true, released);
    }

    /** The instrument an event concerns, or null for one that concerns none. */
    private static String instrumentIdOf(Datum payload) {
        if (payload instanceof Execution e) return e.instrumentId();
        if (payload instanceof Cost c) return c.instrumentId();
        if (payload instanceof CorpAction a) return a.instrumentId();
        if (payload instanceof EventVoid v) return v.instrumentId();
        return null;
    }

    /** Whether any tracker holds accounting for this instrument, under any strategy. */
    private boolean hasTrackerFor(String instrumentId) {
        return trackers.keySet().stream()
                .anyMatch(id -> id.instrumentId().equals(instrumentId));
    }

    // ------------------------------------------------------------------
    // Recovery
    // ------------------------------------------------------------------

    /**
     * Capture everything needed to resume, coherently with the journal.
     *
     * <p>The order is the contract. The journal is synced <b>first</b>, so every record this
     * checkpoint will reference is already on disk; then state and position are read as one
     * observation, which is possible because a manager is single-threaded and nothing can be
     * appended in between. A checkpoint naming a position beyond the durable one could, after a
     * crash, restore a state that refers forward to events the journal no longer contains.
     *
     * <p>What a publisher still owes needs no list of its own: every booking not yet published is
     * an unannounced update, which this captures, and with one published view per booking
     * "built and failed to send" and "never offered" are the same obligation.
     *
     * @throws IllegalStateException if no journal is attached, since a checkpoint whose boundary
     *         names no journal cannot be replayed from
     */
    public ManagerCheckpoint checkpoint() {
        if (journal == null) {
            throw new IllegalStateException(
                    "cannot checkpoint without a journal: the boundary would name no journal to "
                    + "replay from, so the file would restore a state with no way to catch up");
        }
        journal.sync();
        long boundary = journal.durablePosition();

        Map<String, PositionSnapshot> accounting = new LinkedHashMap<>();
        for (Map.Entry<AccountingIdentity, PositionTracker> e : trackers.entrySet()) {
            accounting.put(e.getKey().key(), e.getValue().snapshot());
        }

        List<ManagerCheckpoint.LedgerRecord> ledgerRecords = new java.util.ArrayList<>();
        for (EventLedger.Entry e : ledger.entries()) {
            ledgerRecords.add(new ManagerCheckpoint.LedgerRecord(
                    e.eventId(), e.typeId(), e.sourceId(), e.eventTime(), e.state(), e.detail(),
                    ManagerCheckpoint.encode(e.payload()), e.bookedSeq()));
        }

        List<ManagerCheckpoint.IncidentRecord> incidentRecords = new java.util.ArrayList<>();
        for (Quarantine.Entry e : quarantine.incidents()) {
            incidentRecords.add(new ManagerCheckpoint.IncidentRecord(
                    e.receiptId(), e.claimedEventId(), e.typeId(), e.sourceId(), e.eventTime(),
                    e.reason(), ManagerCheckpoint.encode(e.payload())));
        }

        List<String> instrumentRecords = new java.util.ArrayList<>();
        for (Instrument i : instrumentsInForce.values()) {
            instrumentRecords.add(ManagerCheckpoint.encode(i));
        }

        List<ManagerCheckpoint.UnannouncedUpdate> unannouncedRecords = new java.util.ArrayList<>();
        for (PositionUpdate u : unannounced.values()) {
            unannouncedRecords.add(new ManagerCheckpoint.UnannouncedUpdate(
                    u.eventId(), u.identity().key(), u.eventTime(), u.positionPoint(),
                    u.snapshot(), u.mark()));
        }

        return new ManagerCheckpoint(ManagerCheckpoint.CURRENT_VERSION, journal.journalId(),
                                     boundary, accounting, ledgerRecords, incidentRecords,
                                     instrumentRecords, new LinkedHashMap<>(marks),
                                     new LinkedHashMap<>(valuationFloor), unannouncedRecords,
                                     null, new LinkedHashMap<>(replacementSlots));
    }

    /**
     * Rebuild a manager from a checkpoint and replay the journal past its boundary.
     *
     * <p>Replay is re-offering, not a second application path. Every record after the boundary goes
     * back through the ordinary {@code accept} overloads, so the decisions are reached by the same
     * code that reached them the first time rather than by a recovery-only branch that could
     * disagree with it. The kernel's applied-event ids, restored with each tracker, are what make
     * re-offering an already-applied event a duplicate rather than a double count.
     *
     * <p>Releases are reproduced by retrying to convergence at the end. A held event becomes
     * bookable when its instrument arrives, and in a live run the publisher triggers that; here the
     * loop does, which reaches the same fixed point because the journal order is fixed.
     */
    public static PositionManager restore(ManagerCheckpoint checkpoint, EventJournal journal) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(journal, "journal");

        PositionManager m = new PositionManager();
        m.attachJournal(journal);

        // Reference data first: nothing else can be interpreted without it.
        for (Datum d : ManagerCheckpoint.decodeAll(checkpoint.instruments())) {
            Instrument i = (Instrument) d;
            m.catalog.accept(i);
            m.instrumentsInForce.put(i.instrumentId(), i);
        }
        for (Map.Entry<String, Mark> e : checkpoint.marks().entrySet()) {
            m.marks.put(e.getKey(), e.getValue());
        }
        // The floor before the trackers, so a quote replayed after the boundary is judged against
        // it rather than slipping in while the map is still empty.
        for (Map.Entry<String, Long> e : checkpoint.valuationFloors().entrySet()) {
            m.valuationFloor.put(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, PositionSnapshot> e : checkpoint.accounting().entrySet()) {
            m.trackers.put(AccountingIdentity.parse(e.getKey()),
                           PositionTracker.restore(e.getValue()));
        }
        // Exactly as recorded, application order included. Re-booking instead would issue fresh
        // sequence numbers in file order, inventing an order for history that never recorded one.
        for (ManagerCheckpoint.LedgerRecord r : checkpoint.ledger()) {
            m.ledger.restore(new EventLedger.Entry(r.eventId(), r.typeId(), r.sourceId(),
                    r.eventTime(), r.state(), r.detail(), ManagerCheckpoint.decode(r.payload()),
                    r.bookedSeq()));
        }
        m.replacementSlots.putAll(checkpoint.replacementSlots());
        for (ManagerCheckpoint.IncidentRecord r : checkpoint.incidents()) {
            m.quarantine.recordIncident(r.claimedEventId(), r.typeId(), r.sourceId(),
                                        r.eventTime(), r.reason(),
                                        ManagerCheckpoint.decode(r.payload()));
        }
        for (ManagerCheckpoint.UnannouncedUpdate u : checkpoint.unannounced()) {
            m.unannounced.put(u.eventId(), new PositionUpdate(
                    u.eventId(), AccountingIdentity.parse(u.accountingKey()), u.eventTime(),
                    u.positionPoint(), u.snapshot(), u.mark()));
        }

        // Replay strictly after the boundary, through the ordinary entry points.
        EventJournal attached = m.journal;
        m.journal = null;        // replayed records are already in the journal at their positions
        try {
            for (Datum d : journal.readFrom(checkpoint.journalPosition(), checkpoint.journalId())) {
                m.reoffer(d);
            }
            // No trailing retryAll. Releases now happen where their instrument record is, so a
            // sweep at the end would apply a held event at a different point in the sequence from
            // the live run, which is exactly the divergence this arrangement removes.
        } finally {
            m.journal = attached;
        }
        return m;
    }

    // ------------------------------------------------------------------
    // Valuation
    // ------------------------------------------------------------------

    /**
     * Take a market observation as the mark for its instrument.
     *
     * <p><b>Touches no tracker.</b> A quote changes valuation, not booked cost, and that is
     * structural here rather than a convention: this method reaches no {@code PositionTracker}, it
     * returns a {@link MarkResult} rather than an {@link IngestionResult}, and nothing can book
     * except {@code book()}. {@code IngestionResult} would not even be expressible, since an
     * applied one must carry a {@link PositionUpdate}.
     *
     * <p>Rejections are reported and dropped rather than held. The quarantine is keyed by event id
     * and a quote has none, because nothing deduplicates it; more to the point a quote is
     * superseded by the next one, so dropping a malformed observation loses something that will be
     * replaced in moments, where dropping a fill loses a unique fact forever.
     */
    public MarkResult accept(Quote q) {
        Objects.requireNonNull(q, "quote");

        Optional<InstrumentSpec> spec = catalog.specFor(q.instrumentId());
        if (spec.isEmpty()) {
            return MarkResult.rejected(
                    "no description published for instrument '" + q.instrumentId()
                    + "', so the quote cannot be checked against its settlement currency");
        }
        if (!sameCurrency(spec.get().currency(), q.currency())) {
            return MarkResult.rejected(
                    "quote is in " + q.currency() + " but instrument '" + q.instrumentId()
                    + "' settles in " + spec.get().currency()
                    + ", so this market cannot become its mark");
        }

        Optional<Mark> candidate = Mark.from(q);
        if (candidate.isEmpty()) {
            return MarkResult.rejected(
                    "a one-sided market yields no mid: bid=" + q.bidPrice() + " ask=" + q.askPrice()
                    + ". Marking at whichever side is present would change policy with liquidity, "
                    + "which is worse than reporting no valuation");
        }

        Long floor = valuationFloor.get(q.instrumentId());
        if (floor != null && q.quoteTime() <= floor) {
            return MarkResult.rejected(
                    "a corporate action at " + floor + " changed this instrument's units, so a "
                    + "quote at " + q.quoteTime() + " is not eligible to mark it: its price is in "
                    + "the old units. Temporal eligibility is a proxy for post-split pricing, not "
                    + "proof of it, and it is the strongest rule a timestamp supports.");
        }

        Mark held = marks.get(q.instrumentId());
        if (held != null && q.quoteTime() <= held.markTime()) {
            // Out-of-order quotes are ordinary. An older observation must not displace a newer
            // mark, for the same reason a stale instrument description must not displace a newer
            // one: it would silently revalue everything priced since.
            return MarkResult.superseded(
                    "a mark at " + held.markTime() + " is already in force, so a quote at "
                    + q.quoteTime() + " changes nothing");
        }

        marks.put(q.instrumentId(), candidate.get());
        if (journal != null) {
            // Journalled because it changed state. A quote has no event id and so never reaches
            // preCheck, which is how an earlier version lost every mark taken after a checkpoint:
            // the restored manager reported every position unvalued until the next quote arrived.
            // Only an accepted quote is recorded; a rejected or superseded one changed nothing, so
            // replaying it would add nothing to reproduce.
            journal.append(q);
        }
        return MarkResult.accepted();
    }

    /**
     * The time before which quotes are ineligible for an instrument, if a corporate action has
     * set one.
     */
    public Optional<Long> valuationFloorFor(String instrumentId) {
        return Optional.ofNullable(
                valuationFloor.get(Objects.requireNonNull(instrumentId, "instrumentId")));
    }

    /** The mark in force for an instrument, or empty if it has none. */
    public Optional<Mark> markFor(String instrumentId) {
        return Optional.ofNullable(marks.get(Objects.requireNonNull(instrumentId, "instrumentId")));
    }

    /**
     * The published state of one position, valued at the mark in force.
     *
     * <p>Empty if nothing has been booked against the identity. A position with no mark still
     * yields a state: its booked facts are present and its valuation reports {@code NO_QUOTE},
     * which is the distinction between unavailable and zero that the legacy type could not make.
     */
    public Optional<PositionState> positionStateFor(AccountingIdentity identity,
                                                    String positionPoint, long stateTime,
                                                    long publicationTime) {
        return trackerFor(identity).map(t -> PositionStates.of(
                identity, t, marks.get(identity.instrumentId()), positionPoint, stateTime,
                publicationTime));
    }

    /** Every identity holding a position in this instrument, so a new mark can revalue them. */
    public java.util.List<AccountingIdentity> identitiesHolding(String instrumentId) {
        Objects.requireNonNull(instrumentId, "instrumentId");
        java.util.List<AccountingIdentity> found = new java.util.ArrayList<>();
        for (AccountingIdentity id : trackers.keySet()) {
            if (id.instrumentId().equals(instrumentId)) found.add(id);
        }
        return found;
    }

    // ------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------

    /**
     * Book a fill.
     *
     * <p>Checks, in order, and each failure quarantines rather than throwing: that the routing key
     * agrees with the identity fields beside it, that the side code is one the kernel knows, that
     * the instrument has a published description, that the fill's currency is that instrument's,
     * and that any commission is one the kernel will accept.
     */
    public IngestionResult accept(Execution e) {
        Objects.requireNonNull(e, "execution");
        EventHeader h = new EventHeader(e.eventId(), Execution.TYPE_ID, e.sourceId(),
                                        e.eventTime(), e.accountingKey(), e.strategyId(),
                                        e.portfolioId(), e.instrumentId());

        Optional<IngestionResult> settled = preCheck(h, e);
        if (settled.isPresent()) return settled.get();

        Optional<Side> side = parseSide(e.side());
        if (side.isEmpty()) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "side '" + e.side() + "' is not a direction the kernel knows; expected BUY or "
                    + "SELL. The old seven-value encoding also asserted open/close intent, which "
                    + "is computed here rather than declared");
        }

        Optional<InstrumentSpec> spec = catalog.specFor(e.instrumentId());
        if (spec.isEmpty()) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "no description published for instrument '" + e.instrumentId() + "', so its "
                    + "multiplier, currency and quantity scale are unknown. The fill is real and "
                    + "is kept: an unknown instrument is not a reason to drop it");
        }
        if (!sameCurrency(spec.get().currency(), e.currency())) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "fill is in " + e.currency() + " but instrument '" + e.instrumentId()
                    + "' settles in " + spec.get().currency() + ". applyTrade does not check "
                    + "currency, so booking this would silently mix denominations");
        }
        if (e.quantity() <= 0) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "quantity " + e.quantity() + " is not positive; direction belongs in the side "
                    + "field, not in the sign of the quantity");
        }
        if (e.commission() != null && e.commission().signum() < 0) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "commission " + e.commission().toPlainString() + " is a rebate, and the "
                    + "kernel refuses a negative fee. Representable on the wire, not yet bookable: "
                    + "the rebate policy is open");
        }

        AccountingIdentity identity = identityOf(e.strategyId(), e.portfolioId(),
                                                 e.instrumentId());
        Optional<IngestionResult> drift = checkSpecAgreement(h, e, identity, spec.get());
        if (drift.isPresent()) return drift.get();

        PositionTracker tracker = trackerFor(identity, spec.get());
        return book(h, e, identity, PositionUpdate.TRADE, () -> applyToTracker(tracker, e));
    }

    /**
     * Book a charge.
     *
     * <p>Routed to {@code applyFeeInCurrency}, which is the definition of {@link Cost} rather than
     * a property of any particular charge: it reduces cash and accumulates the fees term. A
     * non-positive amount is held, because the kernel's {@code requirePositive} refuses both a
     * rebate and a zero charge, and an unknown charge should be absent rather than zero in any
     * case.
     */
    public IngestionResult accept(Cost c) {
        Objects.requireNonNull(c, "cost");
        EventHeader h = new EventHeader(c.eventId(), Cost.TYPE_ID, c.sourceId(), c.eventTime(),
                                        c.accountingKey(), c.strategyId(), c.portfolioId(),
                                        c.instrumentId());

        Optional<IngestionResult> settled = preCheck(h, c);
        if (settled.isPresent()) return settled.get();

        Optional<InstrumentSpec> spec = catalog.specFor(c.instrumentId());
        if (spec.isEmpty()) {
            return hold(c, c.eventId(), Cost.TYPE_ID, c.sourceId(), c.eventTime(),
                    "no description published for instrument '" + c.instrumentId()
                    + "', so the charge cannot be checked against its settlement currency");
        }
        if (!sameCurrency(spec.get().currency(), c.currency())) {
            return hold(c, c.eventId(), Cost.TYPE_ID, c.sourceId(), c.eventTime(),
                    "charge is in " + c.currency() + " but instrument '" + c.instrumentId()
                    + "' settles in " + spec.get().currency());
        }
        if (c.amount().signum() <= 0) {
            return hold(c, c.eventId(), Cost.TYPE_ID, c.sourceId(), c.eventTime(),
                    "amount " + c.amount().toPlainString() + " is not positive, and the kernel "
                    + "refuses a non-positive fee. A rebate or refund is representable but not "
                    + "yet bookable, and an unknown charge is absent rather than zero. "
                    + "Explanation given: " + c.explanation());
        }

        AccountingIdentity identity = identityOf(c.strategyId(), c.portfolioId(),
                                                 c.instrumentId());
        Optional<IngestionResult> drift = checkSpecAgreement(h, c, identity, spec.get());
        if (drift.isPresent()) return drift.get();

        PositionTracker tracker = trackerFor(identity, spec.get());
        return book(h, c, identity, PositionUpdate.CASH_FLOW, () -> applyToTracker(tracker, c));
    }

    /**
     * Apply a corporate action.
     *
     * <p><b>Narrowly scoped on purpose: an exact whole-unit split, and nothing else yet.</b> Each
     * refusal below names what it is waiting for, so the boundary of what is implemented is
     * visible in the quarantine rather than only in a document.
     *
     * <p>A split is the one case whose booking is unambiguous. It scales the quantity and preserves
     * the cost basis, so no figure is rounded and the reconciliation identity does not move, which
     * is a consequence of D2's decision to hold signed notional rather than a per-unit VWAP.
     */
    public IngestionResult accept(CorpAction a) {
        Objects.requireNonNull(a, "corpAction");
        EventHeader h = new EventHeader(a.eventId(), CorpAction.TYPE_ID, a.sourceId(),
                                        a.eventTime(), a.accountingKey(), a.strategyId(),
                                        a.portfolioId(), a.instrumentId());

        Optional<IngestionResult> settled = preCheck(h, a);
        if (settled.isPresent()) return settled.get();

        if (a.supersedesEventId() != null) {
            return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                    "this revises event '" + a.supersedesEventId() + "'. Applying the revision "
                    + "without excluding what it replaces would apply both. A revision is a void "
                    + "plus a replacement, which replay with exclusion supports (D7): publish an "
                    + "EventVoid for '" + a.supersedesEventId() + "' naming this action as its "
                    + "replacement, with no supersedesEventId here. Applying a revision directly "
                    + "is not yet supported.");
        }
        // Absent means zero. Both amount fields postdate the first version of this type, so a
        // payload written before them has neither, and zero is the true value there: the terms it
        // predates could not have been non-zero. That is what lets an old split record replay
        // rather than read as corruption.
        BigDecimal gross = a.grossIncomeAmount() == null ? BigDecimal.ZERO : a.grossIncomeAmount();
        BigDecimal withheld = a.withholdingAmount() == null
                ? BigDecimal.ZERO : a.withholdingAmount();

        boolean hasCashEffect = a.cashAddend().signum() != 0
                || gross.signum() != 0
                || withheld.signum() != 0;
        boolean hasShareEffect = a.sharePreUnit() != a.shareAftUnit() || a.shareAddend() != 0;

        if (hasCashEffect && hasShareEffect) {
            return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                    "this action has both a cash and a share effect, which v1 does not support. "
                    + "Booking it would have to be one indivisible operation over both, and the "
                    + "kernel has one for each separately: splitting it into two bookings could "
                    + "leave the books half-posted if the second were refused. Held rather than "
                    + "half-applied. Explanation given: " + a.explanation());
        }
        if (hasCashEffect) {
            if (withheld.signum() < 0) {
                return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                        "withholding of " + withheld.toPlainString() + " is negative. "
                        + "A positive value is tax deducted at source; a refund or reclaim is a "
                        + "different event whose signed semantics are deliberately undefined in "
                        + "v1. Explanation given: " + a.explanation());
            }
            if (isVersionOneCashPayload(a)) {
                // A declared compatibility break, named as one so the receipt does not blame the
                // publisher for a field it could not have sent. The amounts and their currencies
                // all postdate this type's first version, so a cash-bearing payload written then
                // carries a net movement and nothing else. Migration is impossible rather than
                // unimplemented: splitting a net into a gross and a withholding is a guess, the
                // two terms land in different places in the reconciliation identity, and a guess
                // there would misstate performance while leaving the identity whole, which is the
                // one error class the identity exists to catch. Share-only payloads of that
                // vintage do migrate, because absent amounts are genuinely zero there.
                return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                        "this is a version-one corporate-action payload with a cash effect: net "
                        + a.cashAddend().toPlainString() + " and no gross, withholding or "
                        + "currency, none of which existed when it was written. Support for it "
                        + "is a declared compatibility break, not a gap: a net cannot be split "
                        + "into income and tax without guessing, and the two are booked to "
                        + "different terms. Share-only payloads of that version still replay. "
                        + "Republish this action in the current format.");
            }
            String missing = firstMissingCashCurrency(a);
            if (missing != null) {
                return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                        "a cash effect with no " + missing + " cannot be checked against the "
                        + "instrument's settlement currency, and booking it would assume a "
                        + "denomination the message never stated. Each of the three amounts "
                        + "carries its own currency, zero withholding included, so a forgotten "
                        + "field is distinguishable from a genuine zero. Explanation given: "
                        + a.explanation());
            }
            String malformed = firstMalformedCashCurrency(a);
            if (malformed != null) {
                // Checked before any comparison, because the comparisons are case-insensitive and
                // would equate GBP with GBp. Those are not the same denomination: one is pounds
                // and the other pence, and the pence convention is not an ISO 4217 code at all.
                // Equating them would turn a hundredfold error into a silent pass, so a code that
                // is not three uppercase letters is refused rather than compared.
                return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                        malformed + " is not an ISO 4217 code: three letters, all of one case, "
                        + "are expected. A minor-unit convention such as GBp for pence is not a "
                        + "currency code, and is refused rather than read case-insensitively as "
                        + "its major unit, which would understate the amount a hundredfold.");
            }
            if (!a.grossIncomeCurrency().equalsIgnoreCase(a.withholdingCurrency())
                    || !a.grossIncomeCurrency().equalsIgnoreCase(a.cashCurrency())) {
                // Checked before the subtraction below, because an identity across amounts in
                // different denominations is not an identity: gross 100 GBP less withholding 15
                // GBp is not 85 of anything. An adapter reading gross and tax from different feed
                // fields is exactly how that arises, and one shared currency field could not
                // express the disagreement, so it could not detect it.
                return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                        "the three cash amounts are denominated differently: gross in "
                        + a.grossIncomeCurrency() + ", withholding in " + a.withholdingCurrency()
                        + ", net in " + a.cashCurrency() + ". One payment has one denomination, "
                        + "and the amounts cannot be checked against each other across two. Only "
                        + "the publisher can say which is right.");
            }
            BigDecimal expectedNet = gross.subtract(withheld);
            if (expectedNet.compareTo(a.cashAddend()) != 0) {
                // Three amounts that can disagree are three chances for the books to be wrong in
                // a way nothing detects afterwards, so the redundancy is checked.
                return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                        "the amounts disagree: cashAddend " + a.cashAddend().toPlainString()
                        + " is not grossIncomeAmount " + gross.toPlainString()
                        + " minus withholdingAmount " + withheld.toPlainString()
                        + ", which is " + expectedNet.toPlainString()
                        + ". Only the publisher can say which is right.");
            }

            Optional<InstrumentSpec> cashSpec = catalog.specFor(a.instrumentId());
            if (cashSpec.isEmpty()) {
                return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                        "no description published for instrument '" + a.instrumentId()
                        + "', so the distribution cannot be checked against its settlement "
                        + "currency");
            }
            if (!sameCurrency(cashSpec.get().currency(), a.cashCurrency())) {
                return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                        "the distribution is paid in " + a.cashCurrency() + " but instrument '"
                        + a.instrumentId() + "' settles in " + cashSpec.get().currency()
                        + ". Converting would need an FX rate and a conversion policy that does "
                        + "not exist, so it is held rather than booked at a guessed rate. This is "
                        + "ordinary for an ADR.");
            }
            AccountingIdentity cashIdentity = identityOf(a.strategyId(), a.portfolioId(),
                                                         a.instrumentId());
            if (trackers.get(cashIdentity) == null) {
                return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                        "no position is held in '" + a.instrumentId() + "', so there is nothing "
                        + "for this distribution to be paid on. Held rather than ignored: a fill "
                        + "executed before the record date can still arrive.");
            }
            Optional<IngestionResult> cashDrift =
                    checkSpecAgreement(h, a, cashIdentity, cashSpec.get());
            if (cashDrift.isPresent()) return cashDrift.get();

            PositionTracker cashTracker = trackerFor(cashIdentity, cashSpec.get());
            return book(h, a, cashIdentity, PositionUpdate.CORPORATE_ACTION,
                        () -> applyToTracker(cashTracker, a));
        }
        if (a.shareAddend() != 0) {
            return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                    "a share addend of " + a.shareAddend() + " adds quantity at no cost, which is "
                    + "a pure quantity transform like a split but needs its own kernel entry "
                    + "point: it cannot be expressed as a ratio, since adding 5 units to 7 is not "
                    + "a whole-unit ratio of anything. Not yet implemented. Explanation given: "
                    + a.explanation());
        }
        if (a.sharePreUnit() == a.shareAftUnit()) {
            return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                    "every corrective factor is neutral, so this action has no effect on the "
                    + "position: ratio " + a.shareAftUnit() + " for " + a.sharePreUnit()
                    + ", no share addend, no cash. Held rather than booked as a no-op, because an "
                    + "action that does nothing is more likely a mapping error in the adapter "
                    + "than a real event. Explanation given: " + a.explanation());
        }

        Optional<InstrumentSpec> spec = catalog.specFor(a.instrumentId());
        if (spec.isEmpty()) {
            return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                    "no description published for instrument '" + a.instrumentId() + "'");
        }

        AccountingIdentity identity = identityOf(a.strategyId(), a.portfolioId(),
                                                 a.instrumentId());
        if (trackers.get(identity) == null) {
            // A split of a position we do not hold has no arithmetic effect, but it must not be
            // discarded: a fill executed before the ex-date can still arrive, and whether it is
            // quoted in pre- or post-split terms is the open interpretation question. Booking the
            // split now and the fill later would apply the ratio to one and not the other.
            return hold(a, a.eventId(), CorpAction.TYPE_ID, a.sourceId(), a.eventTime(),
                    "no position is held in '" + a.instrumentId() + "', so the split has no effect "
                    + "yet. Held rather than ignored: a fill executed before the ex-date can still "
                    + "arrive, and whether a late fill is quoted in pre- or post-split terms is an "
                    + "open interpretation question. Discarding the action would apply the ratio "
                    + "to neither.");
        }

        Optional<IngestionResult> drift = checkSpecAgreement(h, a, identity, spec.get());
        if (drift.isPresent()) return drift.get();

        PositionTracker tracker = trackerFor(identity, spec.get());
        // Withdrawing the valuation is PART of applying the split, not a step after it, because
        // book() captures the update at the end of this supplier: the point the split produces
        // must carry the new quantity and no mark. Done afterwards instead, the capture read the
        // mark that was still in force and the published state valued the post-split quantity at
        // the pre-split price, announcing invented profit as AVAILABLE -- the very thing the
        // withdrawal exists to prevent, surviving in the one place anybody would read it.
        return book(h, a, identity, PositionUpdate.CORPORATE_ACTION, () -> {
            if (!applyToTracker(tracker, a)) {
                return false;
            }
            // The mark is a price per unit, and the unit just changed. A mark taken at or before
            // the split is in the old units: keeping it reported 200 units still marked at the
            // pre-split 10, which is invented. Nor is there an exact adjusted mark to compute:
            // dividing the old price by the ratio presumes the market agrees, and the inverse of a
            // 3-for-1 does not terminate. So that valuation is withdrawn until a quote arrives in
            // post-split terms, and the position reports NO_QUOTE meanwhile, which is the
            // distinction valuationStatus exists to make. The floor outlives the mark, so a
            // pre-split quote arriving late is still refused.
            //
            // A mark taken AFTER the split's effective time is already in post-split units and
            // stays (D7): a late-arriving or replacement split must not discard a valid valuation.
            valuationFloor.merge(a.instrumentId(), a.eventTime(), Math::max);
            Mark held = marks.get(a.instrumentId());
            if (held != null && held.markTime() <= valuationFloor.get(a.instrumentId())) {
                marks.remove(a.instrumentId());
            }
            return true;
        });
    }

    /**
     * Invalidate a booked event by replay with exclusion (D7).
     *
     * <p>No composition of the kernel's entry points reverses a fill that later fills have built on:
     * the allocation it performed against the exposure of the moment is not recoverable from the
     * current state, and an opposite-side trade manufactures realized PnL instead of unwinding one.
     * So the position is rebuilt: a fresh tracker with the same instrument spec, re-applying every
     * event booked against it, in the order it was applied, without the voided one. The result is
     * the books as though that event had never been booked, which the reconciliation identity is
     * asserted against after every step of the replay.
     *
     * <p>Nothing is deleted. The voided event stays in the ledger as {@code VOIDED} with its payload,
     * the void is booked like any event, and a replacement is an ordinary event of its own. A
     * replacement on the same position takes the voided event's place in application order, whether
     * it arrived before the void or arrives after it.
     *
     * <p>Each case below is decided explicitly:
     * <ul>
     *   <li>a target never received is held: a reconciliation item, since it means the original was
     *       missed. If it arrives later it is recorded voided and never booked;</li>
     *   <li>a target that is held, never booked, is voided without touching any position;</li>
     *   <li>a target already voided settles the void without effect;</li>
     *   <li>voiding a void, voiding a target of another position, and voiding history recorded
     *       before application order was (pre-version-5 checkpoints) are held, each saying why;</li>
     *   <li>a replay the kernel refuses (a split made fractional by the removal, say) is held and
     *       leaves the books exactly as they were.</li>
     * </ul>
     */
    public IngestionResult accept(EventVoid v) {
        Objects.requireNonNull(v, "eventVoid");
        EventHeader h = new EventHeader(v.eventId(), EventVoid.TYPE_ID, v.sourceId(),
                                        v.eventTime(), v.accountingKey(), v.strategyId(),
                                        v.portfolioId(), v.instrumentId());
        Optional<IngestionResult> settled = preCheck(h, v);
        if (settled.isPresent()) return settled.get();

        String target = v.voidedEventId();
        String replacement = v.replacedByEventId();
        if (target == null || target.isBlank()) {
            return hold(v, v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(),
                    "names no event to void");
        }
        if (target.equals(v.eventId()) || target.equals(replacement)) {
            return hold(v, v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(),
                    "voids '" + target + "' with itself as the void or the replacement");
        }
        Optional<EventLedger.Entry> found = ledger.entry(target);
        if (found.isEmpty()) {
            return hold(v, v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(),
                    "voids '" + target + "', which was never received. A reconciliation item: "
                    + "it is strong evidence that the original was missed. Held; if '" + target
                    + "' arrives it is recorded voided and never booked");
        }
        EventLedger.Entry t = found.get();
        if (t.payload() instanceof EventVoid) {
            return hold(v, v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(),
                    "voids '" + target + "', which is itself a void. Voiding a void is not "
                    + "supported (D7): reinstate the original as a new event instead");
        }
        if (!isBookable(t.payload())) {
            return hold(v, v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(),
                    "voids '" + target + "', a " + t.typeId() + ", which is not a booking");
        }
        AccountingIdentity identity = identityOfPayload(t.payload());
        if (!identity.equals(identityOf(v.strategyId(), v.portfolioId(), v.instrumentId()))) {
            return hold(v, v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(),
                    "the void is for " + identityOf(v.strategyId(), v.portfolioId(),
                    v.instrumentId()).key() + " but '" + target + "' was booked against "
                    + identity.key() + ". Only the publisher can say which is right");
        }
        switch (t.state()) {
            case VOIDED:
                return settleWithoutEffect(v, "'" + target + "' is already voided");
            case HELD:
                ledger.markVoided(target);
                return settleWithoutEffect(v, "'" + target + "' was held and never booked, so it "
                        + "is recorded voided and no position moves");
            default:
                break;
        }
        if (t.bookedSeq() == null || historyHasNoOrder(identity)) {
            return hold(v, v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(),
                    "the history of " + identity.key() + " was restored from a checkpoint older "
                    + "than version 5, which did not record the order events were applied in. "
                    + "Replaying it in a guessed order could misallocate realized PnL, so the void "
                    + "is held (D7)");
        }

        // Where the replacement goes: into the voided event's slot if it is booked on this
        // position; awaited if it has not arrived; otherwise an ordinary event where it stands.
        long slot = t.bookedSeq();
        Map<String, Long> reorders = new LinkedHashMap<>();
        boolean awaitReplacement = false;
        if (replacement != null && !replacement.isBlank()) {
            Optional<EventLedger.Entry> r = ledger.entry(replacement);
            if (r.isPresent() && r.get().state() == EventState.VOIDED) {
                return hold(v, v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(),
                        "names '" + replacement + "' as the replacement, which is itself voided");
            }
            if (r.isPresent() && ledger.isInBooks(replacement)
                    && identityOfPayload(r.get().payload()).equals(identity)) {
                reorders.put(replacement, slot);
            } else if (r.isEmpty() || r.get().state() == EventState.HELD) {
                awaitReplacement = true;
            }
        }

        String point = PositionUpdate.correctionOf(pointOf(t.payload()));
        boolean awaiting = awaitReplacement;
        return book(h, v, identity, point, () -> {
            PositionTracker rebuilt = rebuild(identity, java.util.Set.of(target), reorders);
            // Committed only once the replay has succeeded, so a refusal leaves the books as they
            // were and the void held.
            ledger.markVoided(target);
            reorders.forEach(ledger::reorder);
            if (awaiting) {
                replacementSlots.put(replacement, slot);
            }
            unannounced.remove(target);              // a voided event's point is never announced
            trackers.put(identity, rebuilt);
            recomputeValuation(identity.instrumentId());
            return true;
        });
    }

    /** Book a void that moves no position, and settle it: there is nothing to announce. */
    private IngestionResult settleWithoutEffect(EventVoid v, String detail) {
        ledger.book(v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(), v);
        ledger.markPublished(v.eventId());
        return IngestionResult.voided(detail);
    }

    /** Whether a position's booked history includes events whose application order is unknown. */
    private boolean historyHasNoOrder(AccountingIdentity identity) {
        for (EventLedger.Entry e : ledger.entries()) {
            if (ledger.isInBooks(e.eventId()) && isBookable(e.payload())
                    && identityOfPayload(e.payload()).equals(identity) && e.bookedSeq() == null) {
                return true;
            }
        }
        return false;
    }

    /**
     * A position as though {@code excluded} had never been booked: a fresh tracker with the same
     * spec, re-applying every event in its books in application order, with {@code reorders}
     * moving events to other slots. Built aside; the caller swaps it in.
     *
     * @throws IllegalArgumentException if the kernel refuses an event in the new order
     */
    private PositionTracker rebuild(AccountingIdentity identity, java.util.Set<String> excluded,
                                    Map<String, Long> reorders) {
        PositionTracker current = trackers.get(identity);
        if (current == null) {
            throw new IllegalStateException("no tracker to rebuild for " + identity.key());
        }
        List<EventLedger.Entry> history = new java.util.ArrayList<>();
        for (EventLedger.Entry e : ledger.entries()) {
            if (ledger.isInBooks(e.eventId()) && !excluded.contains(e.eventId())
                    && isBookable(e.payload()) && identityOfPayload(e.payload()).equals(identity)) {
                history.add(e);
            }
        }
        history.sort(java.util.Comparator.comparingLong(
                e -> reorders.getOrDefault(e.eventId(), e.bookedSeq())));
        PositionTracker rebuilt = PositionTracker.startingFlat(current.instrument());
        for (EventLedger.Entry e : history) {
            applyToTracker(rebuilt, e.payload());
        }
        return rebuilt;
    }

    /**
     * After a rebuild, the valuation floor is what the splits still in the books say, and a mark
     * taken at or before it is in the old units and is withdrawn (D7).
     *
     * <p>The quotes reflect the market, not the books: a mark after a voided split that never
     * happened is in the market's real units and stays; a replacement split effective later than the
     * mark makes the mark pre-split, and it goes.
     */
    private void recomputeValuation(String instrumentId) {
        Long floor = null;
        for (EventLedger.Entry e : ledger.entries()) {
            if (ledger.isInBooks(e.eventId()) && e.payload() instanceof CorpAction a
                    && a.instrumentId().equals(instrumentId)
                    && a.sharePreUnit() != a.shareAftUnit()) {
                floor = floor == null ? a.eventTime() : Math.max(floor, a.eventTime());
            }
        }
        if (floor == null) {
            valuationFloor.remove(instrumentId);
            return;
        }
        valuationFloor.put(instrumentId, floor);
        Mark mark = marks.get(instrumentId);
        if (mark != null && mark.markTime() <= floor) {
            marks.remove(instrumentId);
        }
    }

    /** A held void waiting for this event to arrive, if any. */
    private Optional<EventLedger.Entry> heldVoidFor(String eventId) {
        for (EventLedger.Entry e : ledger.inState(EventState.HELD)) {
            if (e.payload() instanceof EventVoid v && eventId.equals(v.voidedEventId())) {
                return Optional.of(e);
            }
        }
        return Optional.empty();
    }

    // ------------------------------------------------------------------
    // Inspection
    // ------------------------------------------------------------------

    /** The tracker for an identity, or empty if nothing has been booked against it. */
    public Optional<PositionTracker> trackerFor(AccountingIdentity identity) {
        return Optional.ofNullable(trackers.get(Objects.requireNonNull(identity, "identity")));
    }

    /** Every tracker, keyed by identity, in the order each was first booked. Unmodifiable. */
    public Map<AccountingIdentity, PositionTracker> trackers() {
        return Collections.unmodifiableMap(trackers);
    }

    /**
     * Where a received event has got to: {@code HELD}, {@code BOOKED} or {@code PUBLISHED}.
     *
     * <p>Empty means never received. Note that an event id can be {@code BOOKED} while incidents
     * contend over it: an incident is not a state of an event id, because the identity is what is
     * in doubt. See {@link #quarantine()} for those.
     */
    public Optional<EventState> stateOf(String eventId) {
        return ledger.stateOf(eventId);
    }

    /** The lifecycle record, as a whole. */
    public EventLedger ledger() {
        return ledger;
    }

    /**
     * Record that a booked event has been announced. Called by whatever owns the topic.
     *
     * <p>Published is a state here rather than a counter in the publisher, because a publication
     * can fail after a booking succeeds and the difference must be visible afterwards: an event
     * left {@code BOOKED} is one some subscriber never heard about.
     */
    public boolean markPublished(String eventId) {
        unannounced.remove(eventId);
        return ledger.markPublished(eventId);
    }

    /** Events booked but never announced: the ones a subscriber is missing. */
    public java.util.List<EventLedger.Entry> bookedButUnpublished() {
        return ledger.inState(EventState.BOOKED);
    }

    /**
     * What a subscriber is owed, derived from the ledger, for events this run booked but never
     * announced.
     *
     * <p>Every booking not yet published, whatever the reason: a publication that failed, or a
     * booking replay performed which no publisher ever saw. Without them a restored run would be
     * silently ahead of its subscribers, since the events are already applied and a redelivery is
     * a duplicate that republishes nothing. An update leaves only when its event is marked
     * published, so this is the complete list of what is owed.
     */
    public List<PositionUpdate> unannouncedUpdates() {
        return List.copyOf(unannounced.values());
    }

    public Quarantine quarantine() {
        return quarantine;
    }

    public InstrumentCatalog catalog() {
        return catalog;
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /**
     * Retry a held event, now that whatever blocked it may have changed.
     *
     * <p>Resolution is the manager's operation, not the quarantine's, because only this class
     * knows whether a retry succeeded. The entry is removed when the booking is applied and kept
     * when it is not, so a held event and a booked event can never both be true of one id, which
     * they previously could: an unknown-instrument fill that was quarantined and later redelivered
     * was applied and still showed as held.
     *
     * @return the outcome of re-offering it, or empty if that id is not held
     */
    public Optional<IngestionResult> retry(String eventId) {
        Objects.requireNonNull(eventId, "eventId");
        return ledger.entry(eventId)
                .filter(en -> en.state() == EventState.HELD)
                .map(en -> reoffer(en.payload()));
    }

    /**
     * Retry every held event, in the order they arrived.
     *
     * @return how many became applied
     */
    public int retryAll() {
        int applied = 0;
        // Held entries only. An incident is not waiting on anything a retry could change, and
        // re-offering one would merely record a second incident.
        for (EventLedger.Entry entry : ledger.inState(EventState.HELD)) {    // a copy
            IngestionResult r = reoffer(entry.payload());
            if (r.wasApplied()) applied++;
        }
        return applied;
    }

    private IngestionResult reoffer(Datum payload) {
        if (payload instanceof Execution e) return accept(e);
        if (payload instanceof Cost c) return accept(c);
        if (payload instanceof EventVoid v) return accept(v);
        if (payload instanceof CorpAction a) return accept(a);
        if (payload instanceof Instrument i) {
            accept(i);
            return IngestionResult.quarantined("reference data, not a booking");
        }
        if (payload instanceof Quote q) {
            accept(q);
            return IngestionResult.quarantined("a quote changes valuation, not booked cost");
        }
        throw new IllegalStateException(
                "a payload of type " + payload.getClass().getName() + " has no re-offer path; "
                + "every type this manager journals must be one it can replay");
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /** The fields every bookable event carries, so the checks below need one parameter. */
    private record EventHeader(String eventId, String typeId, String sourceId, long eventTime,
                               String accountingKey, String strategyId, String portfolioId,
                               String instrumentId) {}

    /**
     * The checks that apply to every event before any type-specific validation.
     *
     * <p>Three things, in this order, and the order matters.
     *
     * <p><b>A usable event id.</b> It is the key of everything below, and the kernel would throw
     * on a blank one, so it is checked here where a bad one can be held instead.
     *
     * <p><b>A changed payload under a seen id is a conflict, not a duplicate.</b> Previously the
     * second of two events sharing an id was reported as a harmless redelivery whatever it
     * contained, so a venue resending a fill with a corrected quantity was discarded in silence.
     * Worse, with different attribution it was not a duplicate at all: the kernel's applied-id set
     * is per tracker, so the id landed on a <em>second</em> tracker and booked a position that
     * never existed. Both need a set held above the trackers, which is what
     * {@code offeredByEventId} is.
     *
     * <p><b>An identical redelivery of something already applied is benign.</b> Reported as a
     * duplicate without troubling the kernel.
     *
     * @return a settled outcome, or empty to continue with validation
     */
    private Optional<IngestionResult> preCheck(EventHeader h, Datum payload) {
        // Write-ahead, and on EVERY offer rather than only the first.
        //
        // Two measured failures came from being cleverer than this. Skipping the append when the
        // event id was already known meant a conflicting payload was never journalled, and
        // returning before the append meant a blank-id event was not either: two incidents live
        // became zero after a restore. Skipping it on a re-offer meant an operator retry's
        // application point was nowhere in the journal, so a replay could not reproduce when the
        // release happened.
        //
        // The journal records offers in the order they were made, and a retry is an offer. The
        // cost is a duplicated record when a feed redelivers a blocked event, which replay handles
        // as the duplicate it is.
        if (journal != null) {
            journal.append(payload);
        }

        if (h.eventId() == null || h.eventId().isBlank()) {
            // Retained as an incident under a generated receipt. A missing deduplication identity
            // stops it being booked; it must not stop the evidence of receipt being kept, which an
            // earlier version got wrong by dropping the payload outright.
            String reason = "business identity unresolved: the event id is blank, so this cannot "
                    + "be deduplicated and cannot be booked. Retained for reconciliation. Type "
                    + h.typeId() + " from source '" + h.sourceId() + "'";
            String receipt = quarantine.recordIncident(h.eventId(), h.typeId(), h.sourceId(),
                                                       h.eventTime(), reason, payload);
            return Optional.of(IngestionResult.quarantined(reason + " [" + receipt + "]"));
        }

        Datum prior = ledger.payloadOf(h.eventId()).orElse(null);
        if (prior != null && !prior.equals(payload)) {
            // An incident with its own receipt, because the event id is precisely what is in
            // dispute. Two conflicting payloads under one id are two things to reconcile, and
            // deriving a storage key from that id lost one of them.
            String reason = "event id '" + h.eventId() + "' was already seen carrying a different "
                    + "payload. A redelivery must be identical; a changed event under one identity "
                    + "is a conflict only its publisher can resolve. Note this is not merely a "
                    + "double count: with different attribution the kernel's per-tracker id set "
                    + "would not recognise it at all, and it would book a second position. "
                    + "Previously seen: " + prior + " | now: " + payload;
            String receipt = quarantine.recordIncident(h.eventId(), h.typeId(), h.sourceId(),
                                                       h.eventTime(), reason, payload);
            return Optional.of(IngestionResult.quarantined(reason + " [" + receipt + "]"));
        }
        if (ledger.isBooked(h.eventId())) {
            return Optional.of(IngestionResult.duplicate(h.eventId()));
        }
        if (!(payload instanceof EventVoid)) {
            Optional<EventLedger.Entry> awaiting = heldVoidFor(h.eventId());
            if (awaiting.isPresent()) {
                // The void came first (D7). This event is recorded voided and never booked, and the
                // void it was waiting on is settled now that its target exists.
                ledger.voidOnArrival(h.eventId(), h.typeId(), h.sourceId(), h.eventTime(), payload);
                reoffer(awaiting.get().payload());
                return Optional.of(IngestionResult.voided("'" + h.eventId() + "' arrived after the "
                        + "void '" + awaiting.get().eventId() + "' cancelling it, so it is recorded "
                        + "voided and never booked"));
            }
        }

        // Last, and after recording: the routing key must agree with the identity fields beside
        // it. Recorded first so that a corrected resend of a malformed event is seen as what it
        // is, a changed payload under one identity, rather than slipping through as a fresh event.
        return checkIdentity(payload, h.accountingKey(), h.strategyId(), h.portfolioId(),
                             h.instrumentId(), h.eventId(), h.typeId(), h.sourceId(),
                             h.eventTime());
    }

    /**
     * An existing tracker must still be using the spec the event was validated against.
     *
     * <p>Belt and braces behind {@link #accept(Instrument)}, which refuses a conflicting update in
     * the first place. A tracker is created once with the spec in force at the time and keeps it,
     * while validation reads the catalog's current entry, so without this the two could diverge
     * and a fill would be checked against a multiplier the arithmetic is not using. Measured
     * before the fix: a multiplier changed from 1 to 1000 between two fills left the catalog on
     * 1000, the tracker on 1, and two purchases at 10 costing 20.
     */
    private Optional<IngestionResult> checkSpecAgreement(EventHeader h, Datum payload,
                                                         AccountingIdentity identity,
                                                         InstrumentSpec validatedAgainst) {
        PositionTracker existing = trackers.get(identity);
        if (existing != null && !existing.instrument().equals(validatedAgainst)) {
            return Optional.of(hold(payload, h.eventId(), h.typeId(), h.sourceId(), h.eventTime(),
                    "the tracker for " + identity.key() + " holds spec " + existing.instrument()
                    + " while this event was validated against " + validatedAgainst
                    + ". Booking it would apply arithmetic under one spec that was checked under "
                    + "another. Changing an accounting spec needs a migration that rebuilds the "
                    + "tracker; until then the event is held"));
        }
        return Optional.empty();
    }

    /**
     * Apply a booking, translating the kernel's expected refusals into a held event.
     *
     * <p>This is what makes "external input never throws" true rather than aspirational. The
     * kernel validates things this class cannot fully anticipate, the clearest being int64
     * overflow: a position at {@code Long.MAX_VALUE} plus one more unit is refused by
     * {@code requirePublishable}, and before this that {@code IllegalArgumentException} escaped
     * the manager entirely. Beacon catches an actor's exception and continues the run, so such an
     * event was neither booked nor recorded, leaving the manager quietly behind the feed.
     *
     * <p>{@link IllegalArgumentException} means the input was refused and is held.
     * {@link IllegalStateException} is <b>not</b> caught: that is the reconciliation identity
     * failing, which is a defect in the kernel rather than a property of the data, and the run
     * must not continue past it.
     *
     * @param booking returns whether the kernel applied it, false meaning already applied there
     */
    private IngestionResult book(EventHeader h, Datum payload, AccountingIdentity identity,
                                 String positionPoint, Supplier<Boolean> booking) {
        boolean applied;
        try {
            applied = booking.get();
        } catch (IllegalArgumentException refused) {
            return hold(payload, h.eventId(), h.typeId(), h.sourceId(), h.eventTime(),
                    "the kernel refused this event: " + refused.getMessage());
        }
        if (!applied) {
            // The kernel had it already while this manager did not: possible after a restore.
            ledger.book(h.eventId(), h.typeId(), h.sourceId(), h.eventTime(), payload);
            return IngestionResult.duplicate(h.eventId());
        }
        if (journal != null && syncEachBooking) {
            // Cross the durability barrier before the result can be announced. An applied result
            // carries a PositionUpdate and whoever receives it publishes immediately, so without
            // this a host failure could lose an event subscribers had already been told about.
            // Syncing only at checkpoint time protects the checkpoint and nothing in between.
            //
            // One force per booked event, which is the simple and correct arrangement. Batching is
            // available without giving the property up, by holding updates until durablePosition
            // covers their record, and is an optimisation to make when the cost is measured
            // rather than assumed.
            journal.sync();
        }
        // One transition, so held-and-booked cannot both be true: the ledger is the only place
        // either is recorded, and it refuses to move backwards.
        ledger.book(h.eventId(), h.typeId(), h.sourceId(), h.eventTime(), payload);
        String point = positionPoint;
        Long slot = replacementSlots.remove(h.eventId());
        if (slot != null && isBookable(payload)) {
            point = intoSlot(h.eventId(), payload, identity, slot, positionPoint);
        }
        // Captured here, at the application boundary, because this is the only moment the
        // intermediate state exists. Reading the tracker later gives whatever it has become.
        PositionUpdate update = new PositionUpdate(
                h.eventId(), identity, h.eventTime(), point,
                trackers.get(identity).snapshot(), marks.get(identity.instrumentId()));
        unannounced.put(h.eventId(), update);
        return IngestionResult.applied(update);
    }

    /**
     * Move a replacement that arrived after its void into the slot of the event it corrects, and
     * rebuild its position (D7). It was booked where it arrived; this replays it in place.
     *
     * <p>Only on the same position: a slot is a place in one position's history. A replacement on
     * another position, or one the kernel refuses in the earlier slot, stays where it arrived.
     *
     * @return the point to publish: a correction when it moved into the slot
     */
    private String intoSlot(String eventId, Datum payload, AccountingIdentity identity, long slot,
                            String positionPoint) {
        EventLedger.Entry corrected = null;
        for (EventLedger.Entry e : ledger.entries()) {
            if (e.state() == EventState.VOIDED && e.bookedSeq() != null && e.bookedSeq() == slot) {
                corrected = e;
            }
        }
        if (corrected == null || !identityOfPayload(corrected.payload()).equals(identity)) {
            return positionPoint;
        }
        PositionTracker rebuilt;
        try {
            rebuilt = rebuild(identity, java.util.Set.of(), Map.of(eventId, slot));
        } catch (IllegalArgumentException refused) {
            return positionPoint;
        }
        ledger.reorder(eventId, slot);
        trackers.put(identity, rebuilt);
        recomputeValuation(identity.instrumentId());
        return PositionUpdate.correctionOf(pointOf(corrected.payload()));
    }

    /**
     * The routing key must agree with the identity fields beside it.
     *
     * <p>The key is redundant by construction, carried so that routing agrees with the accounting
     * identity rather than with a topic's name. Redundancy only helps while it is checked: a key
     * disagreeing with its own fields would deliver an event to another position's tracker, and
     * both positions would then be wrong while each remained internally consistent.
     */
    private Optional<IngestionResult> checkIdentity(Datum payload, String accountingKey,
                                                    String strategyId, String portfolioId,
                                                    String instrumentId, String eventId,
                                                    String typeId, String sourceId,
                                                    long eventTime) {
        String expected;
        try {
            expected = identityOf(strategyId, portfolioId, instrumentId).key();
        } catch (IllegalArgumentException ex) {
            return Optional.of(hold(payload, eventId, typeId, sourceId, eventTime,
                    "identity fields are not a usable accounting identity: " + ex.getMessage()));
        }
        if (!expected.equals(accountingKey)) {
            return Optional.of(hold(payload, eventId, typeId, sourceId, eventTime,
                    "accountingKey '" + accountingKey + "' disagrees with the identity fields, "
                    + "which encode to '" + expected + "'. Booking it would credit another "
                    + "position's tracker"));
        }
        return Optional.empty();
    }

    /**
     * Apply one validated event to a tracker: the single kernel step, shared by live booking and by
     * replay with exclusion, so a rebuild applies every event exactly as it was applied the first
     * time (D7).
     *
     * @return whether the kernel applied it, false meaning that tracker had it already
     * @throws IllegalArgumentException if the kernel refuses it
     */
    private static boolean applyToTracker(PositionTracker t, Datum payload) {
        if (payload instanceof Execution e) {
            Side side = parseSide(e.side()).orElseThrow(() ->
                    new IllegalArgumentException("side '" + e.side() + "' is not BUY or SELL"));
            BigDecimal quantity = BigDecimal.valueOf(e.quantity());
            var outcome = e.commission() == null
                    ? t.applyTrade(side, quantity, e.price(), e.eventId())
                    : t.applyTrade(side, quantity, e.price(), e.commission(), e.eventId());
            return outcome.kind()
                    != com.inventzia.pulse.finance.position.TradeOutcome.Kind.IGNORED_DUPLICATE;
        }
        if (payload instanceof Cost c) {
            return t.applyFeeInCurrency(c.amount(), c.currency(), c.eventId());
        }
        if (payload instanceof CorpAction a) {
            if (a.sharePreUnit() != a.shareAftUnit()) {
                return t.applySplit(a.sharePreUnit(), a.shareAftUnit(), a.eventId());
            }
            BigDecimal gross = a.grossIncomeAmount() == null ? BigDecimal.ZERO : a.grossIncomeAmount();
            BigDecimal withheld = a.withholdingAmount() == null
                    ? BigDecimal.ZERO : a.withholdingAmount();
            return t.applyCashDistribution(gross, withheld, a.eventId());
        }
        throw new IllegalArgumentException("no kernel step for " + payload.getClass().getName());
    }

    /** Whether this payload is applied to a tracker: a fill, a charge or a corporate action. */
    private static boolean isBookable(Datum payload) {
        return payload instanceof Execution || payload instanceof Cost
               || payload instanceof CorpAction;
    }

    /** The position a bookable event is applied to. */
    private static AccountingIdentity identityOfPayload(Datum payload) {
        if (payload instanceof Execution e) {
            return identityOf(e.strategyId(), e.portfolioId(), e.instrumentId());
        }
        if (payload instanceof Cost c) {
            return identityOf(c.strategyId(), c.portfolioId(), c.instrumentId());
        }
        if (payload instanceof CorpAction a) {
            return identityOf(a.strategyId(), a.portfolioId(), a.instrumentId());
        }
        throw new IllegalArgumentException("not a bookable event: " + payload.getClass().getName());
    }

    /** The point a bookable event publishes when it is booked. */
    private static String pointOf(Datum payload) {
        if (payload instanceof Execution) return PositionUpdate.TRADE;
        if (payload instanceof Cost) return PositionUpdate.CASH_FLOW;
        return PositionUpdate.CORPORATE_ACTION;
    }

    private static AccountingIdentity identityOf(String strategyId, String portfolioId,
                                                 String instrumentId) {
        return new AccountingIdentity(strategyId, portfolioId, instrumentId);
    }

    private static Optional<Side> parseSide(String code) {
        if (code == null) return Optional.empty();
        return switch (code.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "BUY" -> Optional.of(Side.BUY);
            case "SELL" -> Optional.of(Side.SELL);
            default -> Optional.empty();
        };
    }

    /**
     * The tracker for an identity, created flat on first use.
     *
     * <p>Creation is lazy because a tracker's existence means "something has been booked against
     * this position", and pre-creating one per known instrument would make an untouched position
     * indistinguishable from a flat one that has traded.
     */
    private PositionTracker trackerFor(AccountingIdentity identity, InstrumentSpec spec) {
        return trackers.computeIfAbsent(identity, id -> PositionTracker.startingFlat(spec));
    }

    /**
     * A description of the first cash currency that is not a well-formed ISO 4217 code, or null
     * if all three are. The code is also the unit: GBP and GBp differ by a factor of a hundred,
     * so a code outside the standard cannot be compared with one inside it.
     */
    private static String firstMalformedCashCurrency(CorpAction a) {
        if (!ISO_4217.matcher(a.grossIncomeCurrency()).matches()) {
            return "grossIncomeCurrency '" + a.grossIncomeCurrency() + "'";
        }
        if (!ISO_4217.matcher(a.withholdingCurrency()).matches()) {
            return "withholdingCurrency '" + a.withholdingCurrency() + "'";
        }
        if (!ISO_4217.matcher(a.cashCurrency()).matches()) {
            return "cashCurrency '" + a.cashCurrency() + "'";
        }
        return null;
    }

    private static final java.util.regex.Pattern ISO_4217 =
            java.util.regex.Pattern.compile("[A-Z]{3}|[a-z]{3}");

    /**
     * Whether a currency code arriving from outside denotes the same currency as a settled
     * {@link InstrumentSpec} currency, which is already normalised to upper case.
     *
     * <p>Comparison is case-insensitive, so a feed writing {@code usd} is accepted: that is a
     * formatting slip with one reading. A MIXED-case code is not, because that is where
     * minor-unit conventions live: {@code GBp} means pence and {@code GBP} means pounds, and
     * comparing them case-insensitively would read a hundredfold error as a match. A code that
     * is not three letters of one case therefore matches nothing and is reported as a mismatch
     * against the instrument, naming both codes.
     */
    /**
     * Whether this is a corporate action written before the income, withholding and currency
     * fields existed, carrying a cash effect expressed only as a net movement.
     *
     * <p>Distinguished from a current message that forgot a field by requiring that ALL five
     * postdating fields are absent: a publisher omitting one sent the others, and deserves the
     * message that names what is missing rather than one about a format it is not using.
     */
    private static boolean isVersionOneCashPayload(CorpAction a) {
        return a.cashAddend().signum() != 0
                && a.grossIncomeAmount() == null && a.withholdingAmount() == null
                && a.grossIncomeCurrency() == null && a.withholdingCurrency() == null
                && a.cashCurrency() == null;
    }

    private static boolean sameCurrency(String settled, String declared) {
        return declared != null && ISO_4217.matcher(declared).matches()
                && settled.equalsIgnoreCase(declared);
    }

    /**
     * The name of the first cash currency this action leaves unstated, or null if all three are
     * present. Checked as a group because one payment has one denomination: a message that states
     * two of the three has not said less, it has said something inconsistent with being one
     * payment.
     */
    private static String firstMissingCashCurrency(CorpAction a) {
        if (a.grossIncomeCurrency() == null || a.grossIncomeCurrency().isBlank()) {
            return "grossIncomeCurrency";
        }
        if (a.withholdingCurrency() == null || a.withholdingCurrency().isBlank()) {
            return "withholdingCurrency";
        }
        if (a.cashCurrency() == null || a.cashCurrency().isBlank()) return "cashCurrency";
        return null;
    }

    private IngestionResult hold(Datum payload, String eventId, String typeId, String sourceId,
                                 long eventTime, String reason) {
        ledger.hold(eventId, typeId, sourceId, eventTime, reason, payload);
        return IngestionResult.quarantined(reason);
    }
}
