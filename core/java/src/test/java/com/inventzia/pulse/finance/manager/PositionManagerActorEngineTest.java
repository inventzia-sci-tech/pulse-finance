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
import com.inventzia.pulse.beacon.core.GatewayStatus;
import com.inventzia.pulse.beacon.core.MultiClientEngine;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.beacon.core.examples.RunUtils;
import com.inventzia.pulse.beacon.core.gateway.periodic.HeartBeatGateway;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.schemas.Position;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.position.PositionSnapshot;
import com.inventzia.pulse.finance.position.PositionTracker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The actor inside a running engine, which the {@code emit}-override tests cannot reach.
 *
 * <p>Those tests verify the projection from tracker to datum, and deliberately bypass the bus:
 * {@code AbstractActor.publish} is final and throws until an engine registers the actor. What they
 * therefore do not prove is anything about <em>routing</em>, which is the part the published
 * schema's key decides and the part that was wrong until recently. With {@code Position} keyed on
 * {@code instrumentId}, two strategies holding one instrument published payloads a subscriber
 * could not tell apart; with the accounting identity as the key, they route separately and carry
 * their own attribution. That is only observable with a real engine in front of a real subscriber.
 *
 * <p>Shaped after pulse-beacon's own {@code CausalityTest}: a heartbeat gateway drives the clock,
 * a small actor turns each beat into the finance events under test, the manager actor consumes
 * them, and a capturing actor receives what it publishes.
 */
class PositionManagerActorEngineTest {

    private static final long START = 1_000L;
    private static final long END = 100_000L;
    private static final long FIRST_BEAT = 2_000L;
    private static final long BEAT_PERIOD = 5_000L;

    private static final Topic<HeartBeat> BEATS = new Topic<>("beats", HeartBeat.class);
    private static final Topic<Instrument> INSTRUMENTS = new Topic<>("instruments", Instrument.class);
    private static final Topic<Execution> FILLS = new Topic<>("fills", Execution.class);
    private static final Topic<Position> POSITIONS = new Topic<>("positions", Position.class);
    private static final Topic<PositionState> STATES = new Topic<>("states", PositionState.class);
    private static final Topic<CorpAction> ACTIONS = new Topic<>("actions", CorpAction.class);
    private static final Topic<Quote> QUOTES = new Topic<>("quotes", Quote.class);

    private static final AccountingIdentity ALPHA = new AccountingIdentity("alpha", "book1", "CL");
    private static final AccountingIdentity BETA = new AccountingIdentity("beta", "book1", "CL");

    @Test
    void twoStrategiesPublishSeparatelyRoutedPositionsThroughARealEngine() throws Exception {
        MultiClientEngine engine = new MultiClientEngine("engine", START, END);

        HeartBeatGateway beat = new HeartBeatGateway(
                "beat", BEATS, "B", 100_000L, FIRST_BEAT, START, END);
        Source source = new Source("source");
        PositionManagerActor manager =
                new PositionManagerActor("positions", new PositionManager(), POSITIONS);
        Capturer capturer = new Capturer("capturer");

        engine.registerPublisher(beat, BEATS, List.of("B"));
        engine.registerActor(source, Map.of(BEATS, List.of("B")),
                             Map.of(INSTRUMENTS, List.of("CL"),
                                    FILLS, List.of(ALPHA.key(), BETA.key())));
        // High priority: the manager must book before anything downstream of it runs.
        engine.registerActor(manager,
                             Map.of(INSTRUMENTS, List.of("CL"),
                                    FILLS, List.of(ALPHA.key(), BETA.key())),
                             Map.of(POSITIONS, List.of(ALPHA.key(), BETA.key())),
                             true);
        engine.registerActor(capturer,
                             Map.of(POSITIONS, List.of(ALPHA.key(), BETA.key())), Map.of());

        Thread engineThread = new Thread(engine, "engine");
        engineThread.start();
        RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);
        new Thread(beat, "beat").start();
        engineThread.join(15_000);

        assertThat(engine.status()).isIn(GatewayStatus.STOPPED, GatewayStatus.COMPLETE);

        // Both fills booked, into their own trackers.
        assertThat(manager.appliedCount()).isEqualTo(2);
        assertThat(manager.quarantinedCount()).isZero();
        assertThat(manager.publishFailureCount()).isZero();
        assertThat(manager.manager().trackers()).hasSize(2);

        // And the subscriber received two positions it can tell apart, which is the whole point:
        // same instrument, different accounting identity, delivered on their own routing keys.
        assertThat(capturer.received).hasSize(2);
        assertThat(capturer.received).extracting(Position::accountingKey)
                .containsExactlyInAnyOrder(ALPHA.key(), BETA.key());
        assertThat(capturer.received).extracting(Position::strategyId)
                .containsExactlyInAnyOrder("alpha", "beta");
        assertThat(capturer.received).extracting(Position::instrumentId)
                .containsExactly("CL", "CL");

        Position alphaPosition = capturer.received.stream()
                .filter(p -> p.accountingKey().equals(ALPHA.key())).findFirst().orElseThrow();
        assertThat(alphaPosition.signedPosition()).isEqualTo(10L);
        assertThat(alphaPosition.positionVwap()).isEqualByComparingTo(new BigDecimal("50"));
        assertThat(alphaPosition.positionPoint()).isEqualTo("ID_TRD");

        // The keys the capturer saw are the ones the engine routed on, not merely fields.
        assertThat(capturer.routedKeys).containsExactlyInAnyOrder(ALPHA.key(), BETA.key());
    }

    @Test
    void aQuarantinedFillReachesARealSubscriberWhenItIsReleased() throws Exception {
        // The one regression the emit-override tests cannot give: a release that actually travels
        // the bus to a subscriber. Previously manager.retry booked without publishing, so a
        // release was permanently invisible, and because the booking had succeeded a redelivery
        // was a duplicate that republished nothing either.
        //
        // The fill arrives before its instrument, so it is held; the instrument follows on the
        // same beat; the actor retries at end of run and the capturer must receive the position.
        MultiClientEngine engine = new MultiClientEngine("engine", START, END);

        HeartBeatGateway beat = new HeartBeatGateway(
                "beat", BEATS, "B", 100_000L, FIRST_BEAT, START, END);
        OutOfOrderSource source = new OutOfOrderSource("source");
        PositionManagerActor manager =
                new PositionManagerActor("positions", new PositionManager(), POSITIONS);
        Capturer capturer = new Capturer("capturer");

        engine.registerPublisher(beat, BEATS, List.of("B"));
        engine.registerActor(source, Map.of(BEATS, List.of("B")),
                             Map.of(INSTRUMENTS, List.of("CL"), FILLS, List.of(ALPHA.key())));
        engine.registerActor(manager,
                             Map.of(INSTRUMENTS, List.of("CL"), FILLS, List.of(ALPHA.key())),
                             Map.of(POSITIONS, List.of(ALPHA.key())), true);
        engine.registerActor(capturer, Map.of(POSITIONS, List.of(ALPHA.key())), Map.of());

        Thread engineThread = new Thread(engine, "engine");
        engineThread.start();
        RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);
        new Thread(beat, "beat").start();
        engineThread.join(15_000);

        // It was held when it arrived, because its instrument had not.
        assertThat(manager.quarantinedCount()).isEqualTo(1);

        // Then the instrument took effect and the actor released it, publishing on the live bus
        // while the engine was still running, which is the only moment it could.
        assertThat(capturer.received).hasSize(1);
        assertThat(capturer.received.get(0).accountingKey()).isEqualTo(ALPHA.key());
        assertThat(capturer.received.get(0).signedPosition()).isEqualTo(10L);
        assertThat(capturer.routedKeys).containsExactly(ALPHA.key());

        // And the lifecycle says so: published, not merely booked.
        assertThat(manager.manager().stateOf("ev-late")).contains(EventState.PUBLISHED);
        assertThat(manager.manager().bookedButUnpublished()).isEmpty();
        assertThat(manager.publishFailureCount()).isZero();
    }

    /** Publishes the fill before the instrument it needs, so the fill must be held. */
    private static final class OutOfOrderSource extends AbstractActor {
        OutOfOrderSource(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            long t = payload.getDatumTime();
            publish(FILLS, new Execution(ALPHA.key(), t, "ev-late", "CL", "alpha", "book1",
                                         "ibkr", "BUY", 10L, new BigDecimal("50"), "USD", "v-late",
                                         null, null, null, null, null, null, null, null, null));
            publish(INSTRUMENTS, new Instrument("CL", t, "FUT", "USD", new BigDecimal("1000"), 0,
                                                2, "NYMEX", null, "Energy", "Crude", "WTI"));
        }
    }

    /** Turns one heartbeat into an instrument description and one fill per strategy. */
    private static final class Source extends AbstractActor {
        Source(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            long t = payload.getDatumTime();
            publish(INSTRUMENTS, new Instrument("CL", t, "FUT", "USD", new BigDecimal("1000"), 0,
                                                2, "NYMEX", null, "Energy", "Crude", "WTI"));
            publish(FILLS, fill(ALPHA, "ev-alpha", 10L, t));
            publish(FILLS, fill(BETA, "ev-beta", 4L, t));
        }

        private static Execution fill(AccountingIdentity id, String eventId, long qty, long t) {
            return new Execution(id.key(), t, eventId, id.instrumentId(), id.strategyId(),
                                 id.portfolioId(), "ibkr", "BUY", qty, new BigDecimal("50"),
                                 "USD", "v-" + eventId,
                                 null, null, null, null, null, null, null, null, null);
        }
    }


    // ------------------------------------------------------------------
    // One run, every path: held fills, release, distribution, split, delayed quotes,
    // publication failure and repair, then a restart
    // ------------------------------------------------------------------

    @Test
    void oneRunExercisesEveryPathAndSurvivesARestart(@TempDir Path dir) throws Exception {
        // The scenario the unit tests cover only in pieces, driven through a real engine on a real
        // bus, so that routing, ordering and lifecycle are observed rather than assumed. What is
        // asserted is the accounting, the exact published sequence, what is in quarantine and what
        // is owed - not merely a final quantity, which every one of these paths can reach while
        // being wrong about how it got there.
        MultiClientEngine engine = new MultiClientEngine("engine", START, END);

        HeartBeatGateway beat = new HeartBeatGateway("beat", BEATS, "B", BEAT_PERIOD, FIRST_BEAT,
                                                     START, END);
        Scenario source = new Scenario("source");
        PositionManager m = new PositionManager();
        EventJournal journal = new EventJournal(dir.resolve("run.jsonl"));
        m.attachJournal(journal);
        Repairing manager = new Repairing("positions", m, POSITIONS);
        Capturer capturer = new Capturer("capturer");

        engine.registerPublisher(beat, BEATS, List.of("B"));
        engine.registerActor(source, Map.of(BEATS, List.of("B")),
                             Map.of(INSTRUMENTS, List.of("CL"),
                                    FILLS, List.of(ALPHA.key()),
                                    ACTIONS, List.of(ALPHA.key()),
                                    QUOTES, List.of("CL")));
        engine.registerActor(manager,
                             Map.of(INSTRUMENTS, List.of("CL"),
                                    FILLS, List.of(ALPHA.key()),
                                    ACTIONS, List.of(ALPHA.key()),
                                    QUOTES, List.of("CL")),
                             Map.of(POSITIONS, List.of(ALPHA.key())), true,
                             ActorFailurePolicy.ESSENTIAL);
        engine.registerActor(capturer, Map.of(POSITIONS, List.of(ALPHA.key())), Map.of());

        Thread engineThread = new Thread(engine, "engine");
        engineThread.start();
        RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);
        new Thread(beat, "beat").start();
        engineThread.join(20_000);
        assertThat(engine.status()).isIn(GatewayStatus.STOPPED, GatewayStatus.COMPLETE);

        // ---- the accounting ----
        PositionTracker t = m.trackerFor(ALPHA).orElseThrow();
        assertThat(t.signedPosition()).as("10 + 7, doubled by the split")
                .isEqualByComparingTo(new BigDecimal("34"));
        assertThat(t.cumulativeIncome()).isEqualByComparingTo(new BigDecimal("100"));
        assertThat(t.cumulativeWithholding()).isEqualByComparingTo(new BigDecimal("15"));
        assertThat(t.cash())
                .as("17 bought at 50 paid 850 out, and the distribution brought 85 net back")
                .isEqualByComparingTo(new BigDecimal("-765"));
        assertThat(t.reconciliationDiscrepancy(BigDecimal.ZERO))
                .as("the identity holds at mark zero, where it is mark-independent")
                .isEqualByComparingTo(BigDecimal.ZERO);

        // ---- valuation: the delayed pre-split quote never became the mark ----
        assertThat(m.valuationFloorFor("CL")).as("the split's event time")
                .contains(Scenario.splitAt);
        assertThat(manager.markRejectedCount())
                .as("the delayed pre-split quote, refused as priced in the old units").isOne();
        assertThat(m.markFor("CL")).isPresent();
        assertThat(m.markFor("CL").orElseThrow().price())
                .as("the post-split quote, mid of 30 and 32")
                .isEqualByComparingTo(new BigDecimal("31"));

        // ---- quarantine: what is held, and why ----
        assertThat(m.quarantine().held()).extracting(Quarantine.Entry::eventId)
                .as("only the foreign-currency distribution, which can never be booked here")
                .containsExactly("ca-eur");
        assertThat(m.quarantine().held().get(0).reason())
                .contains("paid in EUR").contains("settles in USD");
        assertThat(m.stateOf("f1")).contains(EventState.PUBLISHED);
        assertThat(m.stateOf("f2")).contains(EventState.PUBLISHED);

        // ---- nothing is owed: the failed publication was repaired on the bus ----
        assertThat(manager.publishFailureCount()).as("the distribution's first attempt").isOne();
        assertThat(manager.unpublished()).isEmpty();
        assertThat(m.bookedButUnpublished()).isEmpty();
        assertThat(m.unannouncedUpdates()).isEmpty();

        // ---- the exact published sequence, as it happened ----
        assertThat(capturer.received).extracting(Position::signedPosition)
                .as("10 and 17 as the two held fills released, 17 again when the distribution's "
                    + "failed publication was repaired, 34 after the split")
                .containsExactly(10L, 17L, 17L, 34L);
        assertThat(capturer.received).extracting(Position::positionPoint)
                .as("a paid distribution is a corporate-action point, not a cash-flow one: the "
                    + "cash-flow code is for external contributions and withdrawals")
                .containsExactly("ID_TRD", "ID_TRD", "CACT", "CACT");
        assertThat(capturer.received).extracting(Position::positionTime)
                .as("each under the event time of the transition it describes, the repaired one "
                    + "included: a republication is not a new position point")
                .isSorted();
        assertThat(capturer.routedKeys).as("every one on the accounting identity's key")
                .containsOnly(ALPHA.key());

        // ---- and a restart reproduces all of it ----
        PositionSnapshot before = t.snapshot();
        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        journal.close();

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("run.jsonl")));

        assertThat(restored.trackerFor(ALPHA).orElseThrow().snapshot())
                .as("every accumulator, not just the quantity")
                .isEqualTo(before);
        assertThat(restored.valuationFloorFor("CL")).contains(Scenario.splitAt);
        assertThat(restored.markFor("CL").orElseThrow().price())
                .isEqualByComparingTo(new BigDecimal("31"));
        assertThat(restored.quarantine().held()).extracting(Quarantine.Entry::eventId)
                .containsExactly("ca-eur");
        assertThat(restored.unannouncedUpdates()).isEmpty();
        assertThat(restored.bookedButUnpublished()).isEmpty();
    }

    @Test
    void aReleaseOnALaterTickReachesTheSubscriberUnderTwoTimes() throws Exception {
        // The defect this replaces: two correct rules used to collide. A deferred point must
        // report the position as it was, under the time of the transition it describes; and the
        // bus refuses an acausal publish, an event stamped before the current simulation time. A
        // fill held past its own tick and released when its instrument arrived was therefore
        // booked, retained, and permanently unsendable.
        //
        // Separating the two times dissolves it rather than trading one off against the other.
        // The point is published NOW, which is what makes it legal, and carries the accounting
        // time of the transition as an ordinary field, which is what keeps it true.
        MultiClientEngine engine = new MultiClientEngine("engine", START, END);

        HeartBeatGateway beat = new HeartBeatGateway("beat", BEATS, "B", BEAT_PERIOD, FIRST_BEAT,
                                                     START, END);
        LateInstrument source = new LateInstrument("source");
        PositionManagerActor manager =
                new PositionManagerActor("positions", new PositionManager(), POSITIONS);
        Capturer capturer = new Capturer("capturer");

        engine.registerPublisher(beat, BEATS, List.of("B"));
        engine.registerActor(source, Map.of(BEATS, List.of("B")),
                             Map.of(INSTRUMENTS, List.of("CL"), FILLS, List.of(ALPHA.key())));
        engine.registerActor(manager,
                             Map.of(INSTRUMENTS, List.of("CL"), FILLS, List.of(ALPHA.key())),
                             Map.of(POSITIONS, List.of(ALPHA.key())), true);
        engine.registerActor(capturer, Map.of(POSITIONS, List.of(ALPHA.key())), Map.of());

        Thread engineThread = new Thread(engine, "engine");
        engineThread.start();
        RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);
        new Thread(beat, "beat").start();
        engineThread.join(20_000);

        // Held on arrival, then booked when the instrument took effect a tick later.
        assertThat(manager.quarantinedCount()).isOne();
        assertThat(manager.manager().trackerFor(ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));

        // And delivered, which is the whole point.
        assertThat(capturer.received).extracting(Position::signedPosition).containsExactly(10L);
        Position published = capturer.received.get(0);
        assertThat(published.positionTime()).as("the fill's own time, on the first tick")
                .isEqualTo(FIRST_BEAT);
        assertThat(published.publicationTime()).as("the tick the instrument arrived on")
                .isEqualTo(FIRST_BEAT + BEAT_PERIOD);
        assertThat(published.publicationTime()).isGreaterThan(published.positionTime());

        // Nothing is owed, and the lifecycle agrees.
        assertThat(manager.publishFailureCount()).isZero();
        assertThat(manager.unpublished()).isEmpty();
        assertThat(manager.manager().bookedButUnpublished()).isEmpty();
        assertThat(manager.manager().stateOf("ev-held")).contains(EventState.PUBLISHED);
    }

    // ------------------------------------------------------------------
    // Recovery, into a real engine with both outputs
    // ------------------------------------------------------------------

    @Test
    void anEventThatOwedBothOutputsIsRecoveredToBothOfThem(@TempDir Path dir) throws Exception {
        Recovered r = crashAndRecover(dir, true, true);

        assertThat(r.positions).as("the position it never delivered").hasSize(1);
        assertThat(r.states).as("and the state, which used to be dropped in silence").hasSize(1);
        assertThat(r.positions.get(0).positionTime()).isEqualTo(FILL_AT);
        assertThat(r.positions.get(0).publicationTime())
                .as("offered under the recovering run's clock").isGreaterThanOrEqualTo(r.startedAt);
        assertThat(r.states.get(0).stateTime()).isEqualTo(FILL_AT);
        assertThat(r.states.get(0).publicationTime()).isGreaterThanOrEqualTo(r.startedAt);
        assertThat(r.manager.bookedButUnpublished()).isEmpty();
        assertThat(r.manager.unannouncedUpdates()).isEmpty();
        assertThat(r.owed).isZero();
    }

    @Test
    void anEventThatOwedOnlyTheStateIsNotSentTwiceToThePosition(@TempDir Path dir)
            throws Exception {
        // The compact view arrived in the first run. Recovery used to publish both, so a
        // subscriber that had already been told got told again -- a second position point at a
        // second moment for one booking.
        Recovered r = crashAndRecover(dir, false, true);

        assertThat(r.positions).as("already delivered before the crash, so not re-sent").isEmpty();
        assertThat(r.states).hasSize(1);
        assertThat(r.states.get(0).stateTime()).isEqualTo(FILL_AT);
        assertThat(r.states.get(0).publicationTime()).isGreaterThanOrEqualTo(r.startedAt);
        assertThat(r.manager.bookedButUnpublished()).isEmpty();
        assertThat(r.owed).isZero();
    }

    /** What a recovering engine delivered. */
    private record Recovered(List<Position> positions, List<PositionState> states,
                             PositionManager manager, int owed, long startedAt) {}

    private static final long FILL_AT = FIRST_BEAT;

    /**
     * Book one fill with the named outputs refusing it, checkpoint, then restore into a second
     * running engine that publishes both, and report what that engine delivered.
     */
    private Recovered crashAndRecover(Path dir, boolean failPosition, boolean failState)
            throws Exception {
        PositionManager first = new PositionManager();
        first.attachJournal(new EventJournal(dir.resolve("j.jsonl")));
        Refusing actor = new Refusing("positions", first, failPosition, failState);
        actor.onEvent(INSTRUMENTS, new Instrument("CL", 1_000L, "FUT", "USD", BigDecimal.ONE, 0,
                                                  2, "NYMEX", null, "Energy", "Crude", "WTI"));
        actor.onEvent(FILLS, oneFill());

        assertThat(actor.owedCount()).as("the crash leaves something owed").isOne();
        Path file = dir.resolve("manager.json");
        first.checkpoint(actor.pendingForCheckpoint()).writeTo(file);
        first.journal().orElseThrow().close();

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("j.jsonl")));

        long start = FILL_AT + 50_000L;
        long end = start + 40_000L;
        MultiClientEngine engine = new MultiClientEngine("recovery", start, end);
        HeartBeatGateway beat = new HeartBeatGateway("beat", BEATS, "B", BEAT_PERIOD,
                                                     start + 1_000L, start, end);
        Adopting adopting = new Adopting("positions", restored);
        Capturer capturer = new Capturer("capturer");

        engine.registerPublisher(beat, BEATS, List.of("B"));
        engine.registerActor(adopting, Map.of(BEATS, List.of("B")),
                Map.of(POSITIONS, List.of(ALPHA.key()), STATES, List.of(ALPHA.key())), true);
        engine.registerActor(capturer,
                Map.of(POSITIONS, List.of(ALPHA.key()), STATES, List.of(ALPHA.key())), Map.of());

        Thread engineThread = new Thread(engine, "engine");
        engineThread.start();
        RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);
        new Thread(beat, "beat").start();
        engineThread.join(20_000);

        return new Recovered(List.copyOf(capturer.received), List.copyOf(capturer.states),
                             restored, adopting.owedCount(), start);
    }

    private static Execution oneFill() {
        return new Execution(ALPHA.key(), FILL_AT, "ev-owed", "CL", "alpha", "book1", "ibkr",
                             "BUY", 10L, new BigDecimal("50"), "USD", "v",
                             null, null, null, null, null, null, null, null, null);
    }

    /** Refuses the named outputs, so the first run ends owing exactly those. */
    private static final class Refusing extends PositionManagerActor {
        private final boolean failPosition;
        private final boolean failState;

        Refusing(String name, PositionManager m, boolean failPosition, boolean failState) {
            super(name, m, POSITIONS, STATES);
            this.failPosition = failPosition;
            this.failState = failState;
        }

        @Override protected void emit(Position p) {
            if (failPosition) throw new IllegalStateException("position output unavailable");
        }

        @Override protected void emitState(PositionState s) {
            if (failState) throw new IllegalStateException("state output unavailable");
        }
    }

    /** Discharges what the previous run owed, on its first beat, on a running bus. */
    private static final class Adopting extends PositionManagerActor {
        private boolean done;

        Adopting(String name, PositionManager m) { super(name, m, POSITIONS, STATES); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            super.onEvent(topic, payload);
            if (!done) {
                done = true;
                adoptRecoveredPublications();
            }
        }
    }

    /** Publishes a fill on one tick and the instrument it needs on the next. */
    private static final class LateInstrument extends AbstractActor {
        private int step;

        LateInstrument(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            long t = payload.getDatumTime();
            if (step++ == 0) {
                publish(FILLS, new Execution(ALPHA.key(), t, "ev-held", "CL", "alpha", "book1",
                                             "ibkr", "BUY", 10L, new BigDecimal("50"), "USD",
                                             "v-held", null, null, null, null, null, null, null,
                                             null, null));
            } else if (step == 2) {
                publish(INSTRUMENTS, new Instrument("CL", t, "FUT", "USD", BigDecimal.ONE, 0,
                                                    2, "NYMEX", null, "Energy", "Crude", "WTI"));
            }
        }
    }

    /**
     * Fails the first publication attempt once, and repairs it on the same tick.
     *
     * <p>Repaired on the next event of that tick rather than the next beat, because a retained
     * update keeps the event time of the transition it describes and the bus refuses a publish
     * stamped before the current simulation time. Within the tick the republication travels the
     * real bus, which is what makes this a repair rather than a claim that one is retained.
     */
    private static final class Repairing extends PositionManagerActor {
        private boolean failed;

        Repairing(String name, PositionManager m, Topic<Position> topic) { super(name, m, topic); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (!unpublished().isEmpty()
                    && unpublished().get(0).positionTime() == payload.getDatumTime()) {
                republishUnpublished();
            }
            super.onEvent(topic, payload);
        }

        @Override
        protected void emit(Position position) {
            if (!failed && PositionUpdate.CORPORATE_ACTION.equals(position.positionPoint())) {
                // The distribution's publication, chosen because another event follows it on that
                // tick: a failure on the last publication of a tick could not be repaired causally
                // at all, which is the open defect this scenario deliberately does not rely on.
                failed = true;
                throw new IllegalStateException("subscriber unavailable");
            }
            super.emit(position);
        }
    }

    /**
     * One step per beat, in the order a day would deliver them.
     *
     * <p>Every event is stamped with the tick that carries it, because the bus refuses an acausal
     * publish: an event stamped before the current simulation time is rejected. That shapes the
     * scenario rather than being worked around. The two cases that look like exceptions are not:
     * the held fills are released on the tick they arrived on, by publishing their instrument
     * after them within that same tick, and the delayed quote is stamped exactly at the split's
     * event time, which is the valuation floor, so it is refused as pre-split pricing without
     * needing to be backdated.
     */
    private static final class Scenario extends AbstractActor {
        private int step;
        static volatile long splitAt;

        Scenario(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            long t = payload.getDatumTime();
            switch (step++) {
                case 0 -> {
                    // Two fills before any instrument description, so both are held; the
                    // description follows on the same tick and releases them in arrival order.
                    publish(FILLS, fill("f1", 10L, "50", t));
                    publish(FILLS, fill("f2", 7L, "50", t));
                    publish(INSTRUMENTS, instrument(t));
                }
                case 1 -> {
                    // One distribution that can never be booked here, one that can. The second's
                    // first publication fails; the quote behind it on the same tick is what the
                    // actor repairs on, so the republication is causal and travels the real bus.
                    publish(ACTIONS, distribution("ca-eur", t, "EUR", "100", "0", "100"));
                    publish(ACTIONS, distribution("ca-usd", t, "USD", "100", "15", "85"));
                    publish(QUOTES, quote(t, "60", "62"));
                }
                case 2 -> {
                    splitAt = t;
                    publish(ACTIONS, split("ca-split", t));
                    // Stamped at the floor itself: a quote priced in the old units, arriving after
                    // the action that changed them. Refused without being backdated.
                    publish(QUOTES, quote(t, "60", "62"));
                }
                case 3 -> publish(QUOTES, quote(t, "30", "32"));   // post-split, eligible
                default -> { }
            }
        }

        private static Execution fill(String eventId, long qty, String price, long t) {
            return new Execution(ALPHA.key(), t, eventId, "CL", "alpha", "book1", "ibkr",
                                 "BUY", qty, new BigDecimal(price), "USD", "v-" + eventId,
                                 null, null, null, null, null, null, null, null, null);
        }

        private static Instrument instrument(long t) {
            return new Instrument("CL", t, "FUT", "USD", BigDecimal.ONE, 0,
                                  2, "NYMEX", null, "Energy", "Crude", "WTI");
        }

        private static Quote quote(long t, String bid, String ask) {
            return new Quote("CL", t, "feed", "USD", new BigDecimal(bid), new BigDecimal(ask),
                             null, null, null);
        }

        private static CorpAction distribution(String eventId, long t, String ccy,
                                               String gross, String withheld, String net) {
            return new CorpAction(ALPHA.key(), t, eventId, "CA-" + eventId, null, "CL",
                                  "alpha", "book1", "ibkr", "cash distribution",
                                  1L, 1L, 0L, new BigDecimal(net), ccy, ccy, ccy,
                                  new BigDecimal(gross), new BigDecimal(withheld));
        }

        private static CorpAction split(String eventId, long t) {
            return new CorpAction(ALPHA.key(), t, eventId, "CA-" + eventId, null, "CL",
                                  "alpha", "book1", "ibkr", "2-for-1 split",
                                  1L, 2L, 0L, BigDecimal.ZERO, null, null, null, null, null);
        }
    }

    /** Receives published positions, recording the routing key the engine delivered them under. */
    private static final class Capturer extends AbstractActor {
        final List<Position> received = new CopyOnWriteArrayList<>();
        final List<PositionState> states = new CopyOnWriteArrayList<>();
        final List<String> routedKeys = new CopyOnWriteArrayList<>();

        Capturer(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (payload instanceof Position p) {
                received.add(p);
                routedKeys.add(p.getDatumKey());
            } else if (payload instanceof PositionState st) {
                states.add(st);
            }
        }
    }
}
