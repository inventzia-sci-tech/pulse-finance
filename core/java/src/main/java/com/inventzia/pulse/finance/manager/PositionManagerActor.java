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
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.schemas.Position;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.math.BigDecimal;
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
 * <p>It is reported through {@link #onNotApplied}, and the run continues. Failing the run instead
 * is a real option and is deliberately not taken yet: it depends on essential-actor failure
 * propagation in pulse-beacon, where {@code AbstractEngine.dispatchToActor} currently isolates a
 * failing actor and carries on, and on D5. Until that is settled, silently continuing would be
 * the worse error, so every non-application is counted and reported, and the counts are readable.
 */
public class PositionManagerActor extends AbstractActor {

    private final PositionManager manager;
    private final Topic<Position> positionTopic;   // nullable: publication is optional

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
        super(name);
        this.manager = Objects.requireNonNull(manager, "manager");
        this.positionTopic = positionTopic;
    }

    @Override
    public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
        if (payload instanceof Execution e) {
            record(handle(e, PositionPoints.TRADE), topic, payload);
        } else if (payload instanceof Cost c) {
            record(handle(c, PositionPoints.CASH_FLOW), topic, payload);
        } else if (payload instanceof EventVoid v) {
            record(manager.accept(v), topic, payload);
        } else if (payload instanceof Instrument i) {
            // Reference data, not an event: it publishes no position and, unlike the event paths,
            // a malformed description throws rather than being quarantined. See
            // PositionManager.accept(Instrument) for why the asymmetry is deliberate.
            boolean effective = manager.accept(i);
            log.largeInfo(() -> name() + ": instrument " + i.instrumentId()
                    + (effective ? " is now effective" : " ignored, a newer description holds"));
        } else {
            unhandled++;
            log.warn(name() + ": no handler for payload type "
                    + payload.getClass().getName() + " on topic '" + topic.name()
                    + "'. A subscription nobody handles looks like a quiet feed, so it is "
                    + "reported rather than ignored.");
        }
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /** Codes from the original's PositionPoint enum, saying why a position point exists. */
    private static final class PositionPoints {
        static final String TRADE = "ID_TRD";
        static final String CASH_FLOW = "CASHFLOW";
        private PositionPoints() {}
    }

    private IngestionResult handle(Execution e, String positionPoint) {
        IngestionResult r = manager.accept(e);
        if (r.wasApplied()) {
            publishPosition(new AccountingIdentity(e.strategyId(), e.portfolioId(),
                                                   e.instrumentId()),
                            e.eventTime(), positionPoint);
        }
        return r;
    }

    private IngestionResult handle(Cost c, String positionPoint) {
        IngestionResult r = manager.accept(c);
        if (r.wasApplied()) {
            publishPosition(new AccountingIdentity(c.strategyId(), c.portfolioId(),
                                                   c.instrumentId()),
                            c.eventTime(), positionPoint);
        }
        return r;
    }

    /**
     * Publish the tracker's state as a {@link Position}.
     *
     * <p>Follows the conversion contract the schema states on its own fields: the signed position
     * is an int64, which the kernel guarantees by refusing any trade that would overflow it before
     * committing, and an absent VWAP publishes as zero, with {@code signedPosition} being how a
     * reader tells "flat" from "acquired at zero".
     */
    private void publishPosition(AccountingIdentity identity, long eventTime,
                                 String positionPoint) {
        if (positionTopic == null) {
            return;
        }
        Optional<PositionTracker> tracker = manager.trackerFor(identity);
        if (tracker.isEmpty()) {
            return;    // unreachable after an applied booking, which creates the tracker
        }
        PositionTracker t = tracker.get();
        emit(new Position(
                identity.key(),
                identity.strategyId(),
                identity.portfolioId(),
                identity.instrumentId(),
                eventTime,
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
        try {
            publish(positionTopic, position);
        } catch (RuntimeException failed) {
            publishFailures++;
            log.warn(name() + ": booked but failed to publish " + position.accountingKey()
                    + " at " + position.positionTime() + ": " + failed
                    + ". The booking stands; this position point is lost, and a redelivery of the "
                    + "same event will be a duplicate and republish nothing.");
        }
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
    // Counts, so a run's outcome is readable rather than inferred from logs
    // ------------------------------------------------------------------

    public long appliedCount()     { return applied; }
    public long duplicateCount()   { return duplicates; }
    public long quarantinedCount() { return quarantined; }
    public long unhandledCount()   { return unhandled; }

    /** The manager this actor delegates to, for inspection after a run. */
    public PositionManager manager() { return manager; }
}
