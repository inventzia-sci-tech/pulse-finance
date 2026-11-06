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
import com.inventzia.pulse.beacon.core.GatewayStatus;
import com.inventzia.pulse.beacon.core.MultiClientEngine;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.beacon.core.examples.RunUtils;
import com.inventzia.pulse.beacon.core.gateway.periodic.HeartBeatGateway;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.schemas.Position;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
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

    private static final Topic<HeartBeat> BEATS = new Topic<>("beats", HeartBeat.class);
    private static final Topic<Instrument> INSTRUMENTS = new Topic<>("instruments", Instrument.class);
    private static final Topic<Execution> FILLS = new Topic<>("fills", Execution.class);
    private static final Topic<Position> POSITIONS = new Topic<>("positions", Position.class);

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

    /** Receives published positions, recording the routing key the engine delivered them under. */
    private static final class Capturer extends AbstractActor {
        final List<Position> received = new CopyOnWriteArrayList<>();
        final List<String> routedKeys = new CopyOnWriteArrayList<>();

        Capturer(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (payload instanceof Position p) {
                received.add(p);
                routedKeys.add(p.getDatumKey());
            }
        }
    }
}
