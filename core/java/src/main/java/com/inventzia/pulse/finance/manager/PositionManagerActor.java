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

import com.inventzia.pulse.finance.universe.UniverseActor;
import com.inventzia.pulse.beacon.core.ActorFailurePolicy;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.common.EventOutcome;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The pulse-beacon binding for {@link PositionManager}: subscribes, dispatches, publishes.
 *
 * <p>Deliberately thin. Every decision about whether an event can be booked, and what to do when
 * it cannot, belongs to the manager, which is testable without an engine. This class contributes
 * exactly three things an engine needs and the manager cannot supply: dispatch by payload type,
 * publication of the resulting {@link PositionState}, and reporting through the engine's own
 * reporter.
 *
 * <p>That split is why the manager exists separately at all. The old
 * {@code MonoStrategyPositionManager} was both at once, which is how it came to hold a 350-line
 * {@code switch} on {@code getDatumIntId()} that could only be exercised by standing up a
 * publish-subscribe engine around it.
 *
 * <h2>Dispatch</h2>
 *
 * <p>{@code onEvent} is handed a {@code Topic<P>} and a payload, so the type test is on the
 * payload. One {@code instanceof} per datum, each delegating to the matching {@code accept}
 * overload, and an unrecognised payload is reported rather than ignored: a subscription nobody
 * handles is a configuration error that would otherwise look like a quiet feed.
 *
 * <h2>Publication: one view per position</h2>
 *
 * <p>Publication is optional. Constructed without a topic, this actor books and publishes nothing,
 * which is useful and is the configuration the tests mostly use.
 *
 * <p>There is one published view, the full {@link PositionState}: one per booking, and one per
 * position whenever a new mark revalues it, told apart by {@code positionPoint} ({@code ID_MARK}
 * for a revaluation). It used to be accompanied by a compact {@code Position} carrying a subset of
 * the same fields, and every event then owed two publications that could succeed and fail
 * independently, which is where most of the recovery defects came from. A subscriber that wants
 * bookings only filters on {@code positionPoint}.
 *
 * <p>A published state carries the full accounting identity: the same
 * {@code accountingKey} the input events are routed by, plus {@code strategyId},
 * {@code portfolioId} and {@code instrumentId} as separate fields. That matters because Beacon
 * routes one-to-one per {@code (topic, key)}: an earlier version of the schema keyed on
 * {@code instrumentId} alone, so one topic admitted a single publisher per instrument and two
 * strategies holding CL produced indistinguishable payloads. The identity the manager keeps
 * internally now survives into the published view rather than being discarded at the last step.
 *
 * <h2>What a quarantined event does here, for now</h2>
 *
 * <p>It is reported through {@link #onNotApplied}, and the run continues. That is deliberate and
 * separate from failure: a quarantined event is bad <em>input</em>, which the manager handles by
 * holding it with a reason, so nothing the actor relies on has stopped holding. Every
 * non-application is counted and reported, and the counts are readable.
 *
 * <h2>What an internal failure does to the run</h2>
 *
 * <p>Two policies, deliberately kept apart. This actor's {@link FailurePolicy} decides what it does
 * with its own books. The {@link ActorFailurePolicy} it is registered under in Beacon decides what
 * the <em>run</em> does about it. Under {@link FailurePolicy#HALT} the actor stops booking and reports
 * the failure to the engine through {@code failTerminally}; registered
 * {@link ActorFailurePolicy#ESSENTIAL}, which is how an accounting actor should be registered, that
 * fails the run, so nothing downstream keeps running on books that have stopped.
 */
public class PositionManagerActor extends UniverseActor {

    private final PositionManager manager;
    private final Topic<PositionState> stateTopic;      // nullable: publication is optional
    private final Topic<EventOutcome> outcomeTopic;     // nullable: reporting is optional too

    /**
     * The dispatch time of whatever is being handled, which is "now" as far as the bus is
     * concerned.
     *
     * <p>An outcome is a fact about the present, not about the event it concerns: a fill held on
     * Monday and released on Tuesday is released on Tuesday. It is also what keeps the report
     * publishable at all, since the bus refuses an event stamped before the current simulation
     * time, and the held event's own time is exactly that.
     */
    private long dispatchTime;

    private long applied;
    private long duplicates;
    private long quarantined;
    private long unhandled;
    private long voided;

    /** An actor that books events and publishes nothing. */
    public PositionManagerActor(String name, PositionManager manager) {
        this(name, manager, null);
    }

    /**
     * @param stateTopic where to publish a {@link PositionState} after each applied booking and
     *                   each revaluation, or {@code null} to book without publishing. See the note
     *                   on routing above
     */
    public PositionManagerActor(String name, PositionManager manager,
                                Topic<PositionState> stateTopic) {
        this(name, manager, stateTopic, null);
    }

    /**
     * @param outcomeTopic where to report what the manager did with events that produced no
     *                     state -- held, released, refused, or booked and not published -- or
     *                     {@code null} to leave those to the log. See {@link EventOutcome}: a
     *                     recording holds what travelled the bus, and everything the manager
     *                     declines to do travels nothing
     */
    public PositionManagerActor(String name, PositionManager manager,
                                Topic<PositionState> stateTopic, Topic<EventOutcome> outcomeTopic) {
        this(name, manager, stateTopic, outcomeTopic, FailurePolicy.HALT);
    }

    /**
     * @param failurePolicy what to do when this actor cannot carry out its own contract. See
     *                      {@link FailurePolicy}: the default is {@link FailurePolicy#HALT},
     *                      because books that stop are a problem somebody fixes and books that
     *                      keep moving after an internal failure are one nobody sees
     */
    public PositionManagerActor(String name, PositionManager manager,
                                Topic<PositionState> stateTopic, Topic<EventOutcome> outcomeTopic,
                                FailurePolicy failurePolicy) {
        super(name);
        this.manager = Objects.requireNonNull(manager, "manager");
        this.stateTopic = stateTopic;
        this.outcomeTopic = outcomeTopic;
        this.failurePolicy = Objects.requireNonNull(failurePolicy, "failurePolicy");
    }

    // ------------------------------------------------------------------
    // Persistence
    // ------------------------------------------------------------------

    private ManagerStore store;
    private boolean adoptedRecovered;
    private long bookings;

    /**
     * Persist this actor's books through {@code store} for the run: start checkpoint at start-up,
     * periodic checkpoints if configured, the final one at shutdown, and every published state in
     * the store's CSV. Call before the engine starts.
     *
     * @param store a store whose {@link ManagerStore#openManager()} produced this actor's manager
     * @return this actor
     */
    public PositionManagerActor attachStore(ManagerStore store) {
        Objects.requireNonNull(store, "store");
        if (store.manager() != manager) {
            throw new IllegalArgumentException("the store persists a different manager: build the "
                    + "actor over store.openManager(), so what is checkpointed is what is booked");
        }
        this.store = store;
        return this;
    }

    /** The store persisting this actor, if one is attached. */
    public Optional<ManagerStore> store() {
        return Optional.ofNullable(store);
    }

    @Override
    protected void onShutDown(long timeMillis) {
        if (store != null) {
            store.finish();
        }
    }

    @Override
    protected void onAbort() {
        if (store != null) {
            store.abort();
        }
    }

    /**
     * A universe record has reached the view. Only an instrument concerns the books: it goes
     * through the same path as before, journalled and able to release held fills. Identifiers,
     * memberships, restrictions and broker mappings stay in the view for whoever needs them.
     */
    @Override
    protected <P extends Datum> void onUniverseChange(Topic<P> topic, P record) {
        if (record instanceof Instrument) {
            process(topic, record);
        }
    }

    @Override
    protected <P extends Datum> void onData(Topic<P> topic, P payload) {
        process(topic, payload);
    }

    private <P extends Datum> void process(Topic<P> topic, P payload) {
        dispatchTime = payload.getDatumTime();
        // A resumed run owes what its predecessor booked and never delivered. Discharged on the
        // first dispatch rather than at start-up, so the points go out on a running bus under this
        // run's clock, ahead of anything this run books.
        if (store != null && !adoptedRecovered) {
            adoptedRecovered = true;
            adoptRecoveredPublications();
        }
        long bookedBefore = bookings;
        try {
            handleEvent(topic, payload);
        } finally {
            if (store != null && bookings > bookedBefore) {
                store.booked((int) (bookings - bookedBefore));
            }
        }
    }

    private <P extends Datum> void handleEvent(Topic<P> topic, P payload) {
        // Reported once, not once per event: a halted actor on a busy feed would otherwise
        // publish a report per message about a condition that has not changed since the first
        // one. The count is what says how much went by.
        if (refuseWhileHalted("an event from '" + topic.name() + "'")) {
            return;
        }
        try {
            handle(topic, payload);
        } catch (RuntimeException broken) {
            fail(broken, payload);
        }
    }

    /**
     * Refuse a booking entry point while halted, and say so once.
     *
     * <p>Every path that can <b>book</b> goes through this: the feed, and the explicit retries.
     * A halt that only covered the feed was not a halt at all -- an operator releasing a held
     * event, or a sweep of everything held, booked straight through a latch that said the books
     * had stopped, which is worse than not halting at all because the latch is what anybody
     * looking would trust.
     *
     * <p><b>Publication repair is deliberately not covered.</b> {@link #republishUnpublished()}
     * and {@link #adoptRecoveredPublications()} move nothing in the books: they finish delivering
     * points that were already booked, which is how a halted actor stops owing subscribers the
     * state it reached before it stopped. Refusing those would freeze the books and leave
     * subscribers permanently behind them, which helps nobody.
     *
     * @return whether the caller should refuse
     */
    private boolean refuseWhileHalted(String what) {
        if (!isHalted()) {
            return false;
        }
        refusedWhileHalted++;
        if (refusedWhileHalted == 1) {
            report(Outcomes.REFUSED_WHILE_HALTED,
                   "this actor halted on " + failure + " and is not booking; refused " + what,
                   null);
        }
        return true;
    }

    /**
     * Note an internal failure and apply the policy.
     *
     * <p>Distinct from everything {@code accept} does: external input never throws, it quarantines.
     * Reaching here means something the actor relies on did not hold.
     */
    private void fail(RuntimeException broken, Datum payload) {
        if (failure == null) {
            failure = broken;
        }
        log.severe(name() + ": internal failure while handling " + payload.getClass().getName()
                + ": " + broken + ". Policy " + failurePolicy + ". "
                + (failurePolicy == FailurePolicy.HALT
                   ? "Booking has stopped; the books stand at the last state arrived at properly, "
                     + "and the engine is told. Registered ESSENTIAL, the run fails."
                   : "Continuing, because the policy says the accounting is advisory."));
        report(Outcomes.ACTOR_FAILED,
               "internal failure: " + broken + ". Policy " + failurePolicy
               + (failurePolicy == FailurePolicy.HALT ? "; this actor has stopped booking"
                                                      : "; this actor is continuing"),
               payload);
        if (failurePolicy == FailurePolicy.CONTINUE) {
            failure = null;      // noted and published, but not latched: the next event is tried
            return;              // advisory accounting: nothing for the run to act on
        }
        // The books have stopped, so the run is told. What it does about that is the registration's
        // ActorFailurePolicy, not this actor's decision. Under ESSENTIAL nothing further is
        // dispatched, which includes the ACTOR_FAILED outcome just published: the run's own outcome
        // carries the same failure, naming this actor and the cause.
        failTerminally("halted on an internal failure while handling "
                       + payload.getClass().getSimpleName() + "; booking has stopped", broken);
    }

    private <P extends Datum> void handle(Topic<P> topic, P payload) {
        if (payload instanceof Execution e) {
            record(publishIfApplied(e.eventId(), manager.accept(e)), topic, payload);
        } else if (payload instanceof Cost c) {
            record(publishIfApplied(c.eventId(), manager.accept(c)), topic, payload);
        } else if (payload instanceof CorpAction a) {
            record(publishIfApplied(a.eventId(), manager.accept(a)), topic, payload);
        } else if (payload instanceof EventVoid v) {
            // A void that moved a position publishes the corrected state, as a COR- point (D7).
            record(publishIfApplied(v.eventId(), manager.accept(v)), topic, payload);
        } else if (payload instanceof Quote q) {
            MarkResult r = manager.accept(q);
            switch (r.kind()) {
                case ACCEPTED -> {
                    marksAccepted++;
                    // The mark is updated either way. Publishing a state per holder on every quote is
                    // optional and off by default (D6): valuation is published at scheduled points.
                    if (publishOnEveryQuote) {
                        for (AccountingIdentity id : manager.identitiesHolding(q.instrumentId())) {
                            publishState(id, PositionPoints.MARK, q.quoteTime());
                        }
                    }
                }
                case SUPERSEDED -> marksSuperseded++;
                case REJECTED -> {
                    marksRejected++;
                    log.warn(name() + ": rejected a quote for " + q.instrumentId() + " on '"
                            + topic.name() + "': " + r.detail()
                            + ". Not retained: the next quote supersedes it.");
                    report(Outcomes.QUOTE_REFUSED, r.detail(), q);
                }
            }
        } else if (payload instanceof Instrument i) {
            // Reference data, not an event: it publishes no position and, unlike the event paths,
            // a malformed description throws rather than being quarantined. See
            // PositionManager.accept(Instrument) for why the asymmetry is deliberate.
            // The manager releases what was waiting, because the release must happen at the same
            // point in the sequence live and replayed. This actor only announces the results: it
            // used to decide the moment, and a restore then released after the whole journal had
            // replayed, which gave +50 realised PnL live against -50 restored.
            ReferenceOutcome outcome = manager.accept(i);
            log.largeInfo(() -> name() + ": instrument " + i.instrumentId()
                    + (outcome.effective() ? " is now effective"
                                           : " ignored, a newer description holds"));
            for (IngestionResult released : outcome.released()) {
                announce(released);
            }
            if (outcome.appliedCount() > 0) {
                log.largeInfo(() -> name() + ": released " + outcome.appliedCount()
                        + " held event(s) after " + i.instrumentId() + " took effect");
            }
        } else if (payload instanceof HeartBeat beat && topic.equals(valuationTopic)) {
            valuationPoint(beat);
        } else {
            unhandled++;
            String why = "no handler for payload type " + payload.getClass().getName()
                    + " on topic '" + topic.name() + "'. A subscription nobody handles looks "
                    + "like a quiet feed, so it is reported rather than ignored.";
            log.warn(name() + ": " + why);
            report(Outcomes.UNHANDLED, why, payload);
        }
    }

    // ------------------------------------------------------------------
    // Valuation points (D6)
    // ------------------------------------------------------------------

    private Topic<HeartBeat> valuationTopic;
    private boolean publishOnEveryQuote;
    private boolean checkpointAtEod = true;
    private long valuationPoints;

    /**
     * Value every position at scheduled points: each {@link HeartBeat} on {@code topic}, keyed
     * {@code SOD}, {@code EOD} or {@code IDY} by a {@link ValuationClockGateway}, publishes one state
     * per position at the beat's time, valued at the latest mark known for its instrument.
     *
     * @return this actor
     */
    public PositionManagerActor valuationTopic(Topic<HeartBeat> topic) {
        this.valuationTopic = Objects.requireNonNull(topic, "topic");
        return this;
    }

    /**
     * Also publish a state per holder on every accepted quote, as {@code ID_MARK}. Off by default
     * (D6): on a live feed it floods the bus and the CSV, and scheduled points value the portfolio at
     * one common time instead.
     *
     * @return this actor
     */
    public PositionManagerActor publishOnEveryQuote(boolean publish) {
        this.publishOnEveryQuote = publish;
        return this;
    }

    /**
     * Checkpoint at every end-of-day point when a store is attached, so each day boundary is a resume
     * point. On by default.
     *
     * @return this actor
     */
    public PositionManagerActor checkpointAtEod(boolean checkpoint) {
        this.checkpointAtEod = checkpoint;
        return this;
    }

    /** How many valuation points this actor has handled. */
    public long valuationPointCount() {
        return valuationPoints;
    }

    /**
     * One state per position, all at the point's time, each at its instrument's latest mark.
     *
     * <p>Every position the manager holds, flat ones included, so an end of day reports the realized
     * PnL of a position closed during the day; an instrument never quoted is {@code NO_QUOTE}. Like a
     * revaluation, a failed publication is counted and not retained: the next point restates it.
     */
    private void valuationPoint(HeartBeat beat) {
        ValuationSchedule.Kind kind;
        try {
            kind = ValuationSchedule.Kind.valueOf(beat.beatKey());
        } catch (IllegalArgumentException notAPoint) {
            unhandled++;
            report(Outcomes.UNHANDLED, "a beat keyed '" + beat.beatKey() + "' on the valuation topic "
                    + "is not a valuation point: the keys are " + ValuationClockGateway.KEYS, beat);
            return;
        }
        long at = beat.beatTime();
        for (AccountingIdentity id : List.copyOf(manager.trackers().keySet())) {
            publishState(id, kind.name(), at);
        }
        valuationPoints++;
        if (kind == ValuationSchedule.Kind.EOD && checkpointAtEod && store != null) {
            store.checkpoint();
        }
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /**
     * Retry one blocked event, publishing the position point if it books.
     *
     * <p>Use this rather than {@code manager().retry(...)}. The manager books but cannot publish,
     * so going straight to it produced a release that no subscriber ever heard about, made
     * permanent by the fact that a later redelivery is a duplicate and republishes nothing. This
     * overload exists so that releasing from the quarantine and receiving from the feed announce
     * the position identically.
     */
    public Optional<IngestionResult> retry(String eventId) {
        if (refuseWhileHalted("retry of '" + eventId + "'")) {
            return Optional.empty();
        }
        return manager.retry(eventId).map(r -> publishIfApplied(eventId, r));
    }

    /**
     * Retry every blocked event, publishing each that books.
     *
     * @return how many became applied
     */
    public int retryAll() {
        if (refuseWhileHalted("retry of every held event")) {
            return 0;
        }
        int applied = 0;
        for (EventLedger.Entry entry : manager.ledger().inState(EventState.HELD)) {
            Optional<IngestionResult> r = retry(entry.eventId());
            if (r.isPresent() && r.get().wasApplied()) applied++;
        }
        return applied;
    }

    /**
     * Announce a result the manager produced without this actor having offered the event.
     *
     * <p>A release is the case: the manager applies it while handling an instrument, so the event
     * id is on the result's own update rather than in hand here.
     */
    private void announce(IngestionResult released) {
        if (released.update() != null) {
            // Reported before the state goes out, so the stream reads in the order the facts
            // happened: this event was being held, and here is the point it produced.
            PositionUpdate u = released.update();
            bookings++;
            report(Outcomes.RELEASED,
                   "a held event was retried and booked; the state point it produced follows",
                   manager.ledger().payloadOf(u.eventId()).orElse(null));
            publishUpdate(u);
        }
    }

    /**
     * Take the run's start as the clock before any event has been dispatched.
     *
     * <p>Without it, a point recovered from a checkpoint and re-offered by
     * {@link #adoptRecoveredPublications()} -- which runs before the first dispatch -- would be
     * published under the accounting time of a transition in the <em>previous</em> run, which on
     * this run's clock is the past. The run start is the earliest moment this run can legitimately
     * publish anything, and it is exactly what a recovered point should be offered under.
     */
    @Override
    protected void onStartUp(long timeMillis) {
        dispatchTime = Math.max(dispatchTime, timeMillis);
        if (store != null) {
            store.start();
        }
    }

    /**
     * The time to publish under: now, or the accounting time if that is somehow later.
     *
     * <p>The bus refuses an event stamped before the current simulation time, which is what made
     * a release across a tick boundary unsendable while the two times were one field. The max is
     * a guard against a booking whose business time runs ahead of the dispatch clock -- a
     * future-dated event, which nothing forbids -- where publishing at "now" would put
     * publicationTime before the accounting time and break the ordering the schema promises.
     */
    private long publicationTime(long accountingTime) {
        return Math.max(dispatchTime, accountingTime);
    }

    /**
     * Publish one booking's state from what it captured, not from the tracker's current state,
     * and mark it published only if it reached the bus.
     *
     * <p>The distinction is the whole point of the update carrying a snapshot. Two held purchases
     * released together each announce what the position was when they applied; reading the live
     * tracker made both report the final figure. The point is rebuilt under a fresh publication
     * time on every attempt, while its accounting time is a property of the transition and does
     * not move.
     *
     * <p>An actor with no output discharges an empty duty and is marked published: there is
     * nobody it is owed to. Left BOOKED instead, a book-only actor would accumulate an
     * un-clearable backlog in the ledger and an unbounded {@code unannounced} map in the manager,
     * both describing subscribers that do not exist.
     *
     * @return whether the event is now published
     */
    private boolean publishUpdate(PositionUpdate u) {
        if (manager.stateOf(u.eventId()).filter(st -> st == EventState.VOIDED).isPresent()) {
            return true;         // voided since it was booked: its point is never announced (D7)
        }
        if (stateTopic != null && !attemptState(stateOf(u))) {
            unpublished.add(u);
            String why = "booked but failed to publish " + u.identity().key() + " at "
                    + u.eventTime() + ". The booking stands and the point is retained; the event "
                    + "remains BOOKED rather than PUBLISHED, so what a subscriber is missing stays "
                    + "answerable.";
            log.warn(name() + ": " + why);
            reportAbout(Outcomes.PUBLICATION_FAILED, why, u.eventId(), u.identity(), u.eventTime());
            return false;
        }
        manager.markPublished(u.eventId());
        return true;
    }

    /** The state a booking captured, built under this attempt's publication time. */
    private PositionState stateOf(PositionUpdate u) {
        // Rebuilt from the captured snapshot, so the arithmetic stays the kernel's.
        return PositionStates.of(u.identity(), PositionTracker.restore(u.snapshot()), u.mark(),
                                 u.positionPoint(), u.eventTime(), publicationTime(u.eventTime()));
    }

    private IngestionResult publishIfApplied(String eventId, IngestionResult r) {
        if (r.update() != null) {
            bookings++;
            // Published is a state, not a tally: an event left BOOKED is one some subscriber never
            // heard about, and that has to be answerable afterwards. publishUpdate marks it.
            publishUpdate(r.update());
        }
        return r;
    }

    /** Codes from the original's PositionPoint vocabulary, saying why a state point exists. */
    private static final class PositionPoints {
        static final String MARK = "ID_MARK";
        private PositionPoints() {}
    }

    /**
     * Publish the state of one position after a new mark revalued it.
     *
     * <p>Not a booking, so there is no captured state and no event to mark published: a mark
     * revalues what is already booked, and the live tracker is exactly what is wanted. Nor is a
     * failure retained: the next mark supersedes a revaluation, which is not true of a booking's
     * point.
     */
    private boolean publishState(AccountingIdentity identity, String positionPoint,
                                 long stateTime) {
        if (stateTopic == null) {
            return false;
        }
        return manager.positionStateFor(identity, positionPoint, stateTime,
                                        publicationTime(stateTime))
                .map(this::attemptState)
                .orElse(false);
    }

    /**
     * Hand a built {@link PositionState} to the bus.
     *
     * <p>A seam, for the same reason {@code EventRecorderGateway} in pulse-beacon is not final:
     * {@link #publish} is final and throws unless an engine has registered the actor, so without
     * this the only way to verify what gets published would be to stand up an engine, and the
     * thing under test is the projection from tracker to datum rather than the bus.
     */
    protected void emitState(PositionState state) {
        publish(stateTopic, state);
    }

    public long markAcceptedCount()   { return marksAccepted; }
    public long markSupersededCount() { return marksSuperseded; }
    public long markRejectedCount()   { return marksRejected; }

    private long marksAccepted;
    private long marksSuperseded;
    private long marksRejected;

    /**
     * Hand one state to the bus.
     *
     * <p>Retention on failure is the caller's: a booking's point is retained, because it carries
     * the cash, realized PnL and fee totals as they stood at that event and no later point restates
     * them as they were; a revaluation is not, because the next mark supersedes it.
     *
     * @return whether it reached the bus
     */
    private boolean attemptState(PositionState state) {
        try {
            emitState(state);
        } catch (RuntimeException failed) {
            publishFailures++;
            log.warn(name() + ": the state output refused " + state.accountingKey()
                    + " at " + state.stateTime() + ": " + failed);
            return false;
        }
        if (store != null) {
            store.published(state);      // the analysis trail holds what reached the bus
        }
        return true;
    }

    /**
     * State points that were booked but never reached the bus, oldest first. A copy.
     *
     * <p>Built from the original immutable updates, not from current state. Those are different
     * things: republishing today's figures under yesterday's event time would announce a position
     * point that never happened, and would lose the intermediate ones entirely.
     */
    public List<PositionState> unpublished() {
        List<PositionState> out = new ArrayList<>();
        for (PositionUpdate u : unpublished) {
            out.add(stateOf(u));
        }
        return out;
    }

    /** How many booked points are owed to the state output. */
    public int owedCount() {
        return unpublished.size();
    }

    /**
     * Publish what a restored manager owes, so a restart does not lose it.
     *
     * <p>Every booking the manager has not marked published is an unannounced update: a point a
     * previous run built and failed to send, or a booking replay performed that no publisher saw.
     * Both are owed to the state output and both are published here, exactly as they were captured,
     * through the same path a live booking takes. Without this a restored run would be silently
     * ahead of its subscribers, since those events are applied and a redelivery is a duplicate that
     * republishes nothing.
     *
     * <p>Call this once after {@code PositionManager.restore}, after the run has started (so the
     * points go out under this run's clock) and before the first event is booked.
     *
     * @return how many state points it published
     */
    public int adoptRecoveredPublications() {
        int published = 0;
        for (PositionUpdate u : manager.unannouncedUpdates()) {
            if (publishUpdate(u)) {
                published++;
            }
        }
        return published;
    }

    /**
     * Try again to publish what was retained, oldest first.
     *
     * <p>Each success moves its event to {@code PUBLISHED}, so the ledger and the subscribers agree
     * afterwards. Those that fail again stay retained, in order.
     *
     * @return how many were published
     */
    public int republishUnpublished() {
        List<PositionUpdate> pending = List.copyOf(unpublished);
        unpublished.clear();
        int published = 0;
        for (PositionUpdate u : pending) {
            if (manager.stateOf(u.eventId()).filter(st -> st == EventState.VOIDED).isPresent()) {
                continue;        // voided since it failed: dropped, not repaired (D7)
            }
            if (publishUpdate(u)) {
                published++;
                reportAbout(Outcomes.PUBLICATION_REPAIRED,
                            "a retained state point reached the bus on a later attempt, so the "
                            + "gap this event left is closed",
                            u.eventId(), u.identity(), u.eventTime());
            }
        }
        return published;
    }

    /**
     * Publication failures, booking and revaluation alike.
     *
     * <p>Booking precedes publication deliberately: publishing a state the kernel had not accepted
     * would announce something that does not exist. A booking whose publication then fails is
     * retained in {@link #unpublished()} and stays BOOKED until {@link #republishUnpublished()} or
     * a restart's {@link #adoptRecoveredPublications()} delivers it; a redelivery of the event
     * would not, because it is correctly classified as a duplicate.
     */
    private long publishFailures;
    private final List<PositionUpdate> unpublished = new ArrayList<>();

    public long publishFailureCount() { return publishFailures; }

    private <P extends Datum> void record(IngestionResult r, Topic<P> topic, P payload) {
        switch (r.kind()) {
            case APPLIED -> applied++;
            case IGNORED_DUPLICATE -> {
                duplicates++;
                log.largeInfo(() -> name() + ": duplicate on '" + topic.name() + "': " + r.detail());
                onNotApplied(r, payload);
            }
            case QUARANTINED -> {
                quarantined++;
                log.warn(name() + ": quarantined an event from '" + topic.name() + "': "
                        + r.detail());
                report(Outcomes.QUARANTINED, r.detail(), payload);
                onNotApplied(r, payload);
            }
            case VOIDED -> {
                // Settled by a void without moving a position: nothing to publish, so reported.
                voided++;
                log.info(name() + ": " + r.detail());
                report(Outcomes.VOIDED, r.detail(), payload);
            }
        }
    }

    /**
     * Called for every event that was not applied, duplicates included.
     *
     * <p>A hook rather than a listener interface, because the failure paths worth testing are
     * easiest to observe by substituting the behaviour, and because what this should eventually do
     * is an open question: failing the run on a quarantined event depends on essential-actor
     * failure propagation in pulse-beacon and on D5. The default does nothing beyond the counting
     * and reporting already done by the caller.
     */
    protected void onNotApplied(IngestionResult result, Datum payload) {
        // Intentionally empty.
    }

    // ------------------------------------------------------------------
    // Reporting what produced no position
    // ------------------------------------------------------------------

    /**
     * What this actor does when it cannot carry out its own contract.
     *
     * <p>Not about bad input. A fill for an unknown instrument, a charge in the wrong currency, a
     * distribution in a currency the instrument does not settle in: those are things feeds do,
     * they are quarantined with a reason, and the run is expected to continue. This is about the
     * other kind -- the kernel refusing something that should be impossible, the ledger refusing a
     * backwards transition, the journal failing to make a booking durable. Those mean the actor is
     * no longer doing what the rest of the system believes it is doing.
     *
     * <p>Before this policy existed such a failure escaped {@code onEvent} into Beacon, which
     * isolated it: the engine carried on dispatching to an actor whose books had stopped being
     * trustworthy, and the only trace was a log line. That is the worst of the options, because it
     * looks like success.
     */
    public enum FailurePolicy {
        /**
         * Report it and carry on. Appropriate where the accounting is advisory and an incomplete
         * set of books is better than none.
         */
        CONTINUE,

        /**
         * Stop booking. The books are frozen at the last state that was arrived at properly,
         * every later event is refused, and the condition is counted, logged and published as an
         * {@code ACTOR_FAILED} outcome.
         *
         * <p>The default, because this is an accounting actor: books that stop are a problem
         * somebody fixes, while books that keep moving after an internal failure are a problem
         * nobody sees until they are reconciled against something else.
         *
         * <p>The halt is also reported to the engine with {@code failTerminally}. Registered
         * {@link ActorFailurePolicy#ESSENTIAL}, the run then fails and nothing further is
         * dispatched, so no downstream actor runs on positions that have stopped. Registered
         * {@link ActorFailurePolicy#ISOLATE}, the failure is recorded on the run's outcome as
         * non-fatal and the run continues with this actor halted, as it always did.
         */
        HALT
    }

    private final FailurePolicy failurePolicy;
    private RuntimeException failure;
    private long refusedWhileHalted;

    /** The failure that halted this actor, if one did. */
    public java.util.Optional<RuntimeException> failure() {
        return java.util.Optional.ofNullable(failure);
    }

    /** Whether this actor has stopped booking because of an internal failure. */
    public boolean isHalted() {
        return failure != null && failurePolicy == FailurePolicy.HALT;
    }

    /** How many events were refused because the actor had halted. */
    public long refusedWhileHaltedCount() {
        return refusedWhileHalted;
    }

    /** The policy in force. */
    public FailurePolicy failurePolicy() {
        return failurePolicy;
    }

    /** The outcome codes, which are the published contract of {@link EventOutcome#outcome()}. */
    public static final class Outcomes {
        public static final String QUARANTINED = "QUARANTINED";
        public static final String RELEASED = "RELEASED";
        public static final String PUBLICATION_FAILED = "PUBLICATION_FAILED";
        public static final String PUBLICATION_REPAIRED = "PUBLICATION_REPAIRED";
        public static final String QUOTE_REFUSED = "QUOTE_REFUSED";
        public static final String UNHANDLED = "UNHANDLED";
        /** The actor failed internally and, under HALT, has stopped booking. */
        public static final String ACTOR_FAILED = "ACTOR_FAILED";
        /**
         * A void settled without moving a position: its target was never booked, or the target
         * arrived after the void and was recorded voided (D7).
         */
        public static final String VOIDED = "VOIDED";
        /** An event arrived after the actor had halted, and was not booked. */
        public static final String REFUSED_WHILE_HALTED = "REFUSED_WHILE_HALTED";

        private Outcomes() {}
    }

    /**
     * Report an outcome about an event, carrying whatever of its identity the payload states.
     *
     * <p>Does nothing without an outcome topic, so the reporting is opt-in and costs an absent
     * check when it is off.
     */
    private void report(String outcome, String detail, Datum about) {
        if (outcomeTopic == null) {
            return;
        }
        String eventId = "", sourceId = "", accountingKey = "";
        String strategyId = "", portfolioId = "", instrumentId = "", typeId = "";
        Long eventTime = null;
        // No common interface over the event families, and inventing one for this would put a
        // reporting concern into the datum contract. Four branches, each naming its own fields.
        if (about instanceof Execution e) {
            eventId = e.eventId(); sourceId = e.sourceId(); accountingKey = e.accountingKey();
            strategyId = e.strategyId(); portfolioId = e.portfolioId();
            instrumentId = e.instrumentId(); eventTime = e.eventTime();
            typeId = Execution.TYPE_ID;
        } else if (about instanceof Cost c) {
            eventId = c.eventId(); sourceId = c.sourceId(); accountingKey = c.accountingKey();
            strategyId = c.strategyId(); portfolioId = c.portfolioId();
            instrumentId = c.instrumentId(); eventTime = c.eventTime();
            typeId = Cost.TYPE_ID;
        } else if (about instanceof CorpAction a) {
            eventId = a.eventId(); sourceId = a.sourceId(); accountingKey = a.accountingKey();
            strategyId = a.strategyId(); portfolioId = a.portfolioId();
            instrumentId = a.instrumentId(); eventTime = a.eventTime();
            typeId = CorpAction.TYPE_ID;
        } else if (about instanceof EventVoid v) {
            eventId = v.eventId(); sourceId = v.sourceId(); accountingKey = v.accountingKey();
            instrumentId = v.instrumentId(); eventTime = v.eventTime();
            typeId = EventVoid.TYPE_ID;
        } else if (about instanceof Quote q) {
            // A quote is booked to nobody, so it has an instrument and no accounting identity.
            sourceId = q.sourceId(); instrumentId = q.instrumentId(); eventTime = q.quoteTime();
            typeId = Quote.TYPE_ID;
        } else if (about != null) {
            typeId = about.getClass().getName();
        }
        emitOutcomeSafely(new EventOutcome(
                name(), dispatchTime, outcome, detail,
                blankToNull(eventId), eventTime, blankToNull(typeId), blankToNull(sourceId),
                blankToNull(accountingKey), blankToNull(strategyId), blankToNull(portfolioId),
                blankToNull(instrumentId)));
    }

    /**
     * Report an outcome about a position point rather than about an incoming event.
     *
     * <p>The publication outcomes have no payload to read an identity from: by then the event has
     * become a {@link PositionState}, and the original is in the ledger. The identity is taken
     * from the position, and the event's own type and source from the ledger where it still holds
     * them, so a report about a failed publication says as much as one about a refusal.
     */
    private void reportAbout(String outcome, String detail, String eventId,
                             AccountingIdentity identity, long accountingTime) {
        if (outcomeTopic == null) {
            return;
        }
        // The publication outcomes have no incoming payload to read an identity from: by then the
        // event has become a point, and the original is in the ledger. The identity comes from
        // the update; the event's own type and source from the ledger, which still holds them.
        Datum original = manager.ledger().payloadOf(eventId).orElse(null);
        String typeId = null, sourceId = null;
        if (original instanceof Execution e) {
            typeId = Execution.TYPE_ID; sourceId = e.sourceId();
        } else if (original instanceof Cost c) {
            typeId = Cost.TYPE_ID; sourceId = c.sourceId();
        } else if (original instanceof CorpAction a) {
            typeId = CorpAction.TYPE_ID; sourceId = a.sourceId();
        }
        emitOutcomeSafely(new EventOutcome(
                name(), dispatchTime, outcome, detail,
                blankToNull(eventId), accountingTime, typeId, sourceId,
                blankToNull(identity.key()), blankToNull(identity.strategyId()),
                blankToNull(identity.portfolioId()), blankToNull(identity.instrumentId())));
    }

    private static String blankToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    /**
     * Publish an outcome, and never let doing so disturb the run it is describing.
     *
     * <p>The one place in this class where a publication failure is swallowed rather than
     * retained. A position point that does not reach a subscriber is a gap in the books, which is
     * why {@link #attempt} keeps it; a report that does not reach one is a gap in the commentary.
     * Retaining those would also mean a failing bus produced an ever-growing queue of reports
     * about its own failure, each of which would fail.
     */
    private void emitOutcomeSafely(EventOutcome outcome) {
        try {
            emitOutcome(outcome);
        } catch (RuntimeException failed) {
            outcomeFailures++;
            log.warn(name() + ": could not report a " + outcome.outcome() + " outcome: " + failed
                    + ". The booking and the quarantine are unaffected; only the commentary is.");
        }
    }

    /** A seam, for the same reason {@link #emit} is one. */
    protected void emitOutcome(EventOutcome outcome) {
        publish(outcomeTopic, outcome);
    }

    private long outcomeFailures;

    /** How many outcome reports could not be published. */
    public long outcomeFailureCount() { return outcomeFailures; }

    // ------------------------------------------------------------------
    // Counts, so a run's outcome is readable rather than inferred from logs
    // ------------------------------------------------------------------

    public long appliedCount()     { return applied; }
    public long duplicateCount()   { return duplicates; }
    public long quarantinedCount() { return quarantined; }
    public long voidedCount()      { return voided; }
    public long unhandledCount()   { return unhandled; }

    /** The manager this actor delegates to, for inspection after a run. */
    public PositionManager manager() { return manager; }
}
