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

import com.inventzia.pulse.beacon.core.AbstractActor;
import com.inventzia.pulse.beacon.core.ActorFailurePolicy;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.schemas.Position;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.common.EventOutcome;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The pulse-beacon binding for {@link PositionManager}: subscribes, dispatches, publishes.
 *
 * <p>Deliberately thin. Every decision about whether an event can be booked, and what to do when
 * it cannot, belongs to the manager, which is testable without an engine. This class contributes
 * exactly three things an engine needs and the manager cannot supply: dispatch by payload type,
 * publication of the resulting {@link Position}, and reporting through the engine's own reporter.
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
 * <h2>Publication, and the routing limitation it currently has</h2>
 *
 * <p>Publication is optional. Constructed without a topic, this actor books and publishes nothing,
 * which is useful and is the configuration the tests mostly use.
 *
 * <p>A published {@link Position} carries the full accounting identity: the same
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
public class PositionManagerActor extends AbstractActor {

    private final PositionManager manager;
    private final Topic<Position> positionTopic;        // nullable: publication is optional
    private final Topic<PositionState> stateTopic;      // nullable, independently of the above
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

    /** An actor that books events and publishes nothing. */
    public PositionManagerActor(String name, PositionManager manager) {
        this(name, manager, null);
    }

    /**
     * @param positionTopic where to publish a {@link Position} after each applied booking, or
     *                      {@code null} to book without publishing. See the note on routing above
     */
    public PositionManagerActor(String name, PositionManager manager, Topic<Position> positionTopic) {
        this(name, manager, positionTopic, null);
    }

    /**
     * @param positionTopic where to publish the compact {@link Position}, or {@code null}
     * @param stateTopic    where to publish the full {@link PositionState}, which is the only one
     *                      carrying valuation, or {@code null}. Independent of the above: a
     *                      deployment may want either, both or neither
     */
    public PositionManagerActor(String name, PositionManager manager,
                                Topic<Position> positionTopic, Topic<PositionState> stateTopic) {
        this(name, manager, positionTopic, stateTopic, null);
    }

    /**
     * @param outcomeTopic where to report what the manager did with events that produced no
     *                     position -- held, released, refused, or booked and not published -- or
     *                     {@code null} to leave those to the log. See {@link EventOutcome}: a
     *                     recording holds what travelled the bus, and everything the manager
     *                     declines to do travels nothing
     */
    public PositionManagerActor(String name, PositionManager manager,
                                Topic<Position> positionTopic, Topic<PositionState> stateTopic,
                                Topic<EventOutcome> outcomeTopic) {
        this(name, manager, positionTopic, stateTopic, outcomeTopic, FailurePolicy.HALT);
    }

    /**
     * @param failurePolicy what to do when this actor cannot carry out its own contract. See
     *                      {@link FailurePolicy}: the default is {@link FailurePolicy#HALT},
     *                      because books that stop are a problem somebody fixes and books that
     *                      keep moving after an internal failure are one nobody sees
     */
    public PositionManagerActor(String name, PositionManager manager,
                                Topic<Position> positionTopic, Topic<PositionState> stateTopic,
                                Topic<EventOutcome> outcomeTopic, FailurePolicy failurePolicy) {
        super(name);
        this.manager = Objects.requireNonNull(manager, "manager");
        this.positionTopic = positionTopic;
        this.stateTopic = stateTopic;
        this.outcomeTopic = outcomeTopic;
        this.failurePolicy = Objects.requireNonNull(failurePolicy, "failurePolicy");
    }

    @Override
    public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
        dispatchTime = payload.getDatumTime();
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
            record(manager.accept(v), topic, payload);
        } else if (payload instanceof Quote q) {
            MarkResult r = manager.accept(q);
            switch (r.kind()) {
                case ACCEPTED -> {
                    marksAccepted++;
                    // A new mark revalues every position in the instrument, so each gets a state
                    // point explaining why: ID_MARK, the original's code for a mark-driven point.
                    for (AccountingIdentity id : manager.identitiesHolding(q.instrumentId())) {
                        publishState(id, PositionPoints.MARK, q.quoteTime());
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
     * The single place a booking becomes an announcement.
     *
     * <p>{@link IngestionResult} carries a {@link PositionUpdate} exactly when something was
     * booked, and its own constructor enforces that pairing, so there is no path on which a
     * booking silently fails to publish.
     */
    /**
     * Announce a result the manager produced without this actor having offered the event.
     *
     * <p>A release is the case: the manager applies it while handling an instrument, so the event
     * id is on the result's own update rather than in hand here.
     */
    private void announce(IngestionResult released) {
        if (released.update() != null) {
            // Reported before the position goes out, so the stream reads in the order the facts
            // happened: this event was being held, and here is the point it produced.
            PositionUpdate u = released.update();
            report(Outcomes.RELEASED,
                   "a held event was retried and booked; the position point it produced follows",
                   manager.ledger().payloadOf(u.eventId()).orElse(null));
            publishUpdate(u);
        }
    }

    /**
     * Publish one update from the state it captured, not from the tracker's current state.
     *
     * <p>The distinction is the whole point of the update carrying a snapshot. Two held purchases
     * released together each announce what the position was when they applied; reading the live
     * tracker made both report the final figure.
     *
     * @return whether the compact view reached the bus
     */
    private boolean publishUpdate(PositionUpdate u) {
        return publishUpdate(u, positionTopic != null, stateTopic != null);
    }

    /**
     * Build and deliver one point to the outputs named, from the state the update captured.
     *
     * <p>The two flags are what a retry needs: an event whose compact view went out and whose
     * state did not owes only the state, and re-sending the half that already arrived would
     * publish it twice.
     */
    private boolean publishUpdate(PositionUpdate u, boolean wantPosition, boolean wantState) {
        // Rebuilt from the captured snapshot, so the arithmetic stays the kernel's.
        PositionTracker asApplied = PositionTracker.restore(u.snapshot());
        long now = publicationTime(u.eventTime());
        Position position = !wantPosition ? null : new Position(
                u.identity().key(), u.identity().strategyId(), u.identity().portfolioId(),
                u.identity().instrumentId(), u.eventTime(), now,
                asApplied.signedPosition().longValueExact(),
                asApplied.vwap().orElse(BigDecimal.ZERO), u.positionPoint());
        PositionState state = !wantState ? null : PositionStates.of(
                u.identity(), asApplied, u.mark(), u.positionPoint(), u.eventTime(), now);
        return deliver(u, position, state);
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
    }

    private long publicationTime(long accountingTime) {
        return Math.max(dispatchTime, accountingTime);
    }

    /**
     * Deliver one point to every configured output, and mark it published only if all of them
     * took it.
     *
     * <p><b>Delivery is tracked against what is configured, not against one favoured output.</b>
     * Three things were wrong with keying it to the compact view alone. An actor publishing only
     * states never marked anything published, so every event it ever handled sat in
     * {@code bookedButUnpublished()} as a gap that did not exist. An actor publishing both marked
     * an event published when the compact view succeeded and the state did not, so a configured
     * subscriber was silently missing points the books said had gone out. And a failed state was
     * not retained, so it could not be repaired even once the bus recovered.
     *
     * <p>An actor with no outputs discharges an empty duty and is marked published: there is
     * nobody it is owed to. Left BOOKED instead, a book-only actor would accumulate an
     * un-clearable backlog in the ledger and an unbounded {@code unannounced} map in the manager,
     * both describing subscribers that do not exist.
     */
    private boolean deliver(PositionUpdate u, Position position, PositionState state) {
        boolean owesPosition = position != null && !attempt(position);
        boolean owesState = state != null && !attemptState(state);
        if (owesPosition || owesState) {
            unpublished.add(new Pending(u, owesPosition, owesState));
            String why = "booked but failed to publish " + u.identity().key() + " at "
                    + u.eventTime() + " to " + undelivered(owesPosition, owesState)
                    + ". The booking stands and the point is retained; the event remains BOOKED "
                    + "rather than PUBLISHED, so what a subscriber is missing stays answerable.";
            log.warn(name() + ": " + why);
            reportAbout(Outcomes.PUBLICATION_FAILED, why, u.eventId(), u.identity(), u.eventTime());
            return false;
        }
        manager.markPublished(u.eventId());
        return true;
    }

    private static String undelivered(boolean position, boolean state) {
        if (position && state) return "both of its outputs";
        return position ? "the position output" : "the state output";
    }

    private IngestionResult publishIfApplied(String eventId, IngestionResult r) {
        if (r.update() != null) {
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
     * Publish the full {@link PositionState} for one position, valued at the mark in force.
     *
     * <p>Separate from the {@link Position} path on purpose. {@code Position} is the compact view
     * the original published on every change; {@code PositionState} is the full one, and only it
     * carries valuation. A deployment may subscribe to either or both, so publication of each is
     * independently optional.
     */
    private boolean publishState(AccountingIdentity identity, String positionPoint,
                                 long stateTime) {
        if (stateTopic == null) {
            return false;
        }
        // Not a booking, so there is no captured state and no event to mark published: a mark
        // revalues what is already booked, and the live tracker is exactly what is wanted.
        return manager.positionStateFor(identity, positionPoint, stateTime,
                                        publicationTime(stateTime))
                .map(this::attemptState)
                .orElse(false);
    }

    /**
     * Hand a built {@link PositionState} to the bus. A seam, as {@link #emit} is.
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
     * Publish the tracker's state as a {@link Position}.
     *
     * <p>Follows the conversion contract the schema states on its own fields: the signed position
     * is an int64, which the kernel guarantees by refusing any trade that would overflow it before
     * committing, and an absent VWAP publishes as zero, with {@code signedPosition} being how a
     * reader tells "flat" from "acquired at zero".
     */
    /**
     * Publish the instrument's <em>current</em> position, for an occasion that is not a booking.
     *
     * <p>A new mark is the case: nothing was applied, so there is no captured state to report and
     * the live tracker is exactly what is wanted. Bookings go through {@link #publishUpdate},
     * which reports what it captured.
     */
    private boolean publishPosition(AccountingIdentity identity, long eventTime,
                                    String positionPoint, String eventId) {
        if (positionTopic == null) {
            // No topic: nothing is announced, and nothing claims to have been. The booking stays
            // BOOKED, which is the honest state for a manager with no subscribers.
            return false;
        }
        Optional<PositionTracker> tracker = manager.trackerFor(identity);
        if (tracker.isEmpty()) {
            return false;    // unreachable after an applied booking, which creates the tracker
        }
        PositionTracker t = tracker.get();
        return attempt(new Position(
                identity.key(),
                identity.strategyId(),
                identity.portfolioId(),
                identity.instrumentId(),
                eventTime,
                publicationTime(eventTime),
                t.signedPosition().longValueExact(),
                t.vwap().orElse(BigDecimal.ZERO),
                positionPoint));
    }

    /**
     * Hand a built {@link Position} to the bus.
     *
     * <p>A seam, for the same reason {@code EventRecorderGateway} in pulse-beacon is not final:
     * {@link #publish} is final and throws unless an engine has registered the actor, so without
     * this the only way to verify what gets published would be to stand up an engine, and the
     * thing under test is the projection from tracker to datum rather than the bus.
     */
    protected void emit(Position position) {
        publish(positionTopic, position);
    }

    /**
     * What a booking still owes its subscribers, kept until delivered.
     *
     * <p>Per output, not per event: an event whose compact view went out and whose state did not
     * owes only the state, and retrying the half that already arrived would publish it twice.
     * Either may be null, meaning that output is not configured or already has it.
     */
    private record Pending(PositionUpdate update, boolean owesPosition, boolean owesState) {
        String eventId() { return update.eventId(); }
    }

    /**
     * Hand one position to the bus.
     *
     * <p>Retention is not done here but in {@link #deliver}, which is the only place that knows
     * what the whole set of configured outputs is and therefore whether anything is still owed.
     *
     * @return whether it reached the bus
     */
    private boolean attempt(Position position) {
        try {
            emit(position);
            return true;
        } catch (RuntimeException failed) {
            publishFailures++;
            log.warn(name() + ": the position output refused " + position.accountingKey()
                    + " at " + position.positionTime() + ": " + failed);
            return false;
        }
    }

    /**
     * Hand one state to the bus.
     *
     * <p>Retained on failure exactly as a position is. It used to be dropped, on the reasoning
     * that a state point is a valuation snapshot the next mark supersedes -- which is true of a
     * mark-driven point and false of a booking-driven one: a booking's state carries the cash,
     * realized PnL and fee totals as they stood at that event, and no later point restates them
     * as they were. Dropping those made the state stream silently skip bookings.
     *
     * @return whether it reached the bus
     */
    private boolean attemptState(PositionState state) {
        try {
            emitState(state);
            return true;
        } catch (RuntimeException failed) {
            publishFailures++;
            log.warn(name() + ": the state output refused " + state.accountingKey()
                    + " at " + state.stateTime() + ": " + failed);
            return false;
        }
    }

    /**
     * Position points that were booked but never reached the bus, oldest first. A copy.
     *
     * <p>The original immutable updates, not a snapshot of current state. Those are different
     * things: republishing today's figures under yesterday's event time would announce a position
     * point that never happened, and would lose the intermediate ones entirely.
     */
    public List<Position> unpublished() {
        List<Position> out = new ArrayList<>();
        for (Pending p : unpublished) {
            if (p.owesPosition()) out.add(positionOf(p.update()));
        }
        return out;
    }

    /** State points that were booked but never reached the bus, oldest first. A copy. */
    public List<PositionState> unpublishedStates() {
        List<PositionState> out = new ArrayList<>();
        for (Pending p : unpublished) {
            if (p.owesState()) {
                PositionUpdate u = p.update();
                out.add(PositionStates.of(u.identity(), PositionTracker.restore(u.snapshot()),
                                          u.mark(), u.positionPoint(), u.eventTime(),
                                          publicationTime(u.eventTime())));
            }
        }
        return out;
    }

    /** How many points are owed to at least one configured output. */
    public int owedCount() {
        return unpublished.size();
    }

    private Position positionOf(PositionUpdate u) {
        PositionTracker t = PositionTracker.restore(u.snapshot());
        return new Position(u.identity().key(), u.identity().strategyId(),
                            u.identity().portfolioId(), u.identity().instrumentId(),
                            u.eventTime(), publicationTime(u.eventTime()),
                            t.signedPosition().longValueExact(),
                            t.vwap().orElse(BigDecimal.ZERO), u.positionPoint());
    }

    /**
     * Which outputs each owed event is still missing, for a checkpoint.
     *
     * <p>Flags, not built points. The points themselves are rebuilt from the unannounced updates
     * the manager already checkpoints, so storing them here too would be a second copy that could
     * disagree with the first. What could not be rebuilt, and what used to be lost, is which
     * outputs are outstanding: storing only the compact position meant recovery delivered that,
     * marked the event published, and dropped an outstanding state in silence -- and when only
     * the state had failed it stored nothing, so recovery published both and sent the position a
     * second time.
     */
    public List<ManagerCheckpoint.PendingPublication> pendingForCheckpoint() {
        List<ManagerCheckpoint.PendingPublication> out = new ArrayList<>();
        for (Pending p : unpublished) {
            out.add(new ManagerCheckpoint.PendingPublication(
                    p.eventId(), p.owesPosition(), p.owesState()));
        }
        return out;
    }

    /**
     * Adopt what a restored manager is carrying, so a restart does not lose it.
     *
     * <p>Two things, and they are different. The manager's recovered pending publications are the
     * <em>original</em> updates a previous run built and failed to send, which are republished
     * exactly as they were. Its unannounced updates are bookings that replay performed and no
     * publisher ever saw, which have to be built now: without them a restored run would be
     * silently ahead of its subscribers, since those events are applied and a redelivery is a
     * duplicate that republishes nothing.
     *
     * <p>Call this once after {@code PositionManager.restore}, before the engine starts
     * dispatching. Returns how many position points it published.
     */
    public int adoptRecoveredPublications() {
        Map<String, ManagerCheckpoint.PendingPublication> owed =
                manager.recoveredPendingPublications();
        int published = 0;
        // One loop, and the same delivery path a live retry takes. Every event a restored run
        // still owes is an unannounced update -- the manager clears that map only when an event
        // is marked published -- so the update is always there to rebuild from, and the recovered
        // flags say which outputs to rebuild for. An event with no flags was never published at
        // all: replay booked it and no publisher saw it, so every configured output is owed.
        for (PositionUpdate u : manager.unannouncedUpdates()) {
            ManagerCheckpoint.PendingPublication p = owed.get(u.eventId());
            boolean wantPosition = positionTopic != null && (p == null || p.owesPosition());
            boolean wantState = stateTopic != null && (p == null || p.owesState());
            if (publishUpdate(u, wantPosition, wantState)) {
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
        List<Pending> pending = List.copyOf(unpublished);
        unpublished.clear();
        int published = 0;
        for (Pending item : pending) {
            // Only the outputs still owed, rebuilt under a fresh publication time: the accounting
            // time is a property of the transition and does not move, while the bus time is when
            // this attempt happened, which is also what makes the attempt legal at all.
            if (publishUpdate(item.update(), item.owesPosition(), item.owesState())) {
                published++;
                PositionUpdate u = item.update();
                reportAbout(Outcomes.PUBLICATION_REPAIRED,
                            "a retained position point reached the bus on a later attempt, so "
                            + "the gap this event left is closed",
                            u.eventId(), u.identity(), u.eventTime());
            }
        }
        return published;
    }

    /**
     * Publication failures, which are <b>not</b> repaired by redelivery.
     *
     * <p>Booking precedes publication deliberately: publishing a position the kernel had not
     * accepted would announce state that does not exist. The consequence is that a publication
     * that fails after a successful booking is lost, because a redelivery of the same event is
     * correctly classified as a duplicate and republishes nothing. Counted rather than hidden, so
     * a run can be seen to have under-published; repairing it properly means republishing from
     * state, which belongs with the journal (D4b).
     */
    private long publishFailures;
    private final List<Pending> unpublished = new ArrayList<>();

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
     * become a {@link Position}, and the original is in the ledger. The identity is taken from
     * the position, and the event's own type and source from the ledger where it still holds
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
    public long unhandledCount()   { return unhandled; }

    /** The manager this actor delegates to, for inspection after a run. */
    public PositionManager manager() { return manager; }
}
