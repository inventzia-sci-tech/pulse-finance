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
import com.inventzia.pulse.beacon.core.ComponentFailure;
import com.inventzia.pulse.beacon.core.GatewayStatus;
import com.inventzia.pulse.beacon.core.MultiClientEngine;
import com.inventzia.pulse.beacon.core.RunListener;
import com.inventzia.pulse.beacon.core.RunOutcome;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.beacon.core.examples.RunUtils;
import com.inventzia.pulse.beacon.core.gateway.periodic.HeartBeatGateway;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.manager.PositionManagerActor.FailurePolicy;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.common.EventOutcome;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An accounting actor whose books stop must be able to stop the run.
 *
 * <p>The actor's {@link FailurePolicy} says what it does with its books; the
 * {@link ActorFailurePolicy} it is registered under says what the run does about it. These tests
 * drive a real engine through the one combination that matters, HALT registered ESSENTIAL, and the
 * two that must leave the run alone: HALT registered ISOLATE, which keeps the behaviour from before
 * Beacon could fail a run for an actor, and CONTINUE, whose accounting is advisory.
 *
 * <p>The run is three beats: a good fill, then a fill in a currency the instrument does not settle
 * in, which the manager quarantines and a deliberately broken {@code onNotApplied} turns into an
 * internal failure, then another good fill.
 */
class EssentialAccountingActorTest {

    private static final long START = 1_000L;
    private static final long END = 100_000L;
    private static final long FIRST_BEAT = 2_000L;
    private static final long PERIOD = 5_000L;

    private static final Topic<HeartBeat> BEATS = new Topic<>("beats", HeartBeat.class);
    private static final Topic<Instrument> INSTRUMENTS = new Topic<>("instruments", Instrument.class);
    private static final Topic<Execution> FILLS = new Topic<>("fills", Execution.class);
    private static final Topic<PositionState> POSITIONS = new Topic<>("positions", PositionState.class);
    private static final Topic<EventOutcome> OUTCOMES = new Topic<>("outcomes", EventOutcome.class);

    private static final AccountingIdentity ALPHA = new AccountingIdentity("alpha", "book1", "CL");
    private static final String MANAGER = "positions";

    @Test
    void aHaltedEssentialAccountingActorFailsTheRunAndNothingRunsOnItsStoppedBooks() throws Exception {
        Run run = new Run(FailurePolicy.HALT, ActorFailurePolicy.ESSENTIAL);

        RunOutcome outcome = run.execute();

        assertThat(run.engine.status()).isEqualTo(GatewayStatus.STOPPED);
        assertThat(outcome.runStatus()).isEqualTo("failed");
        assertThat(outcome.failedComponents()).containsExactly(MANAGER);
        assertThat(outcome.fatalFailures()).singleElement().satisfies(f -> {
            assertThat(f.kind()).isEqualTo(ComponentFailure.Kind.ACTOR);
            assertThat(f.detail()).contains("halted").contains("Execution");
            assertThat(f.cause()).isInstanceOf(IllegalStateException.class);
        });

        assertThat(run.manager.isHalted()).isTrue();
        assertThat(run.manager.manager().trackerFor(ALPHA).orElseThrow().signedPosition())
                .as("the books stand where they were").isEqualByComparingTo(new BigDecimal("10"));
        assertThat(run.downstream.positions).extracting(PositionState::signedPosition)
                .as("downstream saw the position before the failure and nothing after it")
                .containsExactly(10L);
        assertThat(run.source.beatsSeen).as("the run stopped dispatching at the failure").isEqualTo(2);
        // Pinned rather than hidden: nothing is dispatched once the run has failed, so the
        // ACTOR_FAILED outcome published on the way out is not delivered. The run's own outcome,
        // asserted above, is where the failure is reported.
        assertThat(run.downstream.outcomes).extracting(EventOutcome::outcome)
                .doesNotContain(PositionManagerActor.Outcomes.ACTOR_FAILED);
    }

    @Test
    void aHaltedIsolatedAccountingActorIsRecordedAndTheRunCarriesOnAsBefore() throws Exception {
        Run run = new Run(FailurePolicy.HALT, ActorFailurePolicy.ISOLATE);

        RunOutcome outcome = run.execute();

        assertThat(outcome.runStatus()).isEqualTo("completed");
        assertThat(outcome.failures()).as("no longer only a log line").singleElement().satisfies(f -> {
            assertThat(f.componentName()).isEqualTo(MANAGER);
            assertThat(f.fatal()).isFalse();
        });
        assertThat(run.manager.isHalted()).isTrue();
        assertThat(run.manager.refusedWhileHaltedCount()).as("the third fill was refused").isEqualTo(1);
        assertThat(run.downstream.positions).extracting(PositionState::signedPosition).containsExactly(10L);
        assertThat(run.downstream.outcomes).extracting(EventOutcome::outcome)
                .contains(PositionManagerActor.Outcomes.ACTOR_FAILED,
                          PositionManagerActor.Outcomes.REFUSED_WHILE_HALTED);
    }

    @Test
    void advisoryAccountingDoesNotFailTheRunEvenWhenRegisteredEssential() throws Exception {
        Run run = new Run(FailurePolicy.CONTINUE, ActorFailurePolicy.ESSENTIAL);

        RunOutcome outcome = run.execute();

        assertThat(outcome.runStatus()).isEqualTo("completed");
        assertThat(outcome.failures()).as("CONTINUE does not escalate").isEmpty();
        assertThat(run.manager.isHalted()).isFalse();
        assertThat(run.downstream.positions).extracting(PositionState::signedPosition)
                .as("the third fill was booked").containsExactly(10L, 15L);
        assertThat(run.downstream.outcomes).extracting(EventOutcome::outcome)
                .contains(PositionManagerActor.Outcomes.ACTOR_FAILED);
    }

    // ------------------------------------------------------------------
    // Harness and doubles
    // ------------------------------------------------------------------

    private static final class Run {
        final MultiClientEngine engine = new MultiClientEngine("engine", START, END);
        final HeartBeatGateway beat = new HeartBeatGateway("beat", BEATS, "B", PERIOD, FIRST_BEAT,
                                                           START, END);
        final Source source = new Source("source");
        final BreakingOnEuro manager;
        final Downstream downstream = new Downstream("downstream");

        Run(FailurePolicy actorPolicy, ActorFailurePolicy registration) {
            manager = new BreakingOnEuro(actorPolicy);
            engine.registerPublisher(beat, BEATS, List.of("B"));
            engine.registerActor(source, Map.of(BEATS, List.of("B")),
                                 Map.of(INSTRUMENTS, List.of("CL"), FILLS, List.of(ALPHA.key())));
            engine.registerActor(manager,
                                 Map.of(INSTRUMENTS, List.of("CL"), FILLS, List.of(ALPHA.key())),
                                 Map.of(POSITIONS, List.of(ALPHA.key()), OUTCOMES, List.of(MANAGER)),
                                 true, registration);
            engine.registerActor(downstream,
                                 Map.of(POSITIONS, List.of(ALPHA.key()), OUTCOMES, List.of(MANAGER)),
                                 Map.of());
        }

        RunOutcome execute() throws Exception {
            AtomicReference<RunOutcome> outcome = new AtomicReference<>();
            engine.addRunListener(new RunListener() {
                @Override public void onRunTerminated(RunOutcome o) { outcome.set(o); }
            });
            Thread engineThread = new Thread(engine, "engine");
            engineThread.setUncaughtExceptionHandler((t, ex) -> { /* a failed run rethrows */ });
            engineThread.start();
            RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);
            new Thread(beat, "beat").start();
            engineThread.join(15_000);
            assertThat(engineThread.isAlive()).as("the run ended").isFalse();
            assertThat(outcome.get()).as("the outcome was reported").isNotNull();
            return outcome.get();
        }
    }

    /** Beat 1: the instrument and a good fill. Beat 2: a fill in EUR. Beat 3: another good fill. */
    private static final class Source extends AbstractActor {
        int beatsSeen;

        Source(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            long t = payload.getDatumTime();
            switch (++beatsSeen) {
                case 1 -> {
                    publish(INSTRUMENTS, TestInstruments.of("CL", t, "FUT", "USD", BigDecimal.ONE, 0,
                                                        2, "NYMEX", null, "Energy", "Crude", "WTI"));
                    publish(FILLS, fill("f1", 10L, "USD", t));
                }
                case 2 -> publish(FILLS, fill("f2", 1L, "EUR", t));
                case 3 -> publish(FILLS, fill("f3", 5L, "USD", t));
                default -> { }
            }
        }

        private static Execution fill(String eventId, long qty, String currency, long t) {
            return new Execution(ALPHA.key(), t, eventId, "CL", "alpha", "book1", "ibkr",
                                 "BUY", qty, new BigDecimal("50"), currency, "v-" + eventId,
                                 null, null, null, null, null, null, null, null, null);
        }
    }

    /**
     * The manager, with a downstream hook that breaks on the quarantined EUR fill: the shape of an
     * internal failure, as opposed to bad input, which the manager quarantines without failing.
     */
    private static final class BreakingOnEuro extends PositionManagerActor {
        BreakingOnEuro(FailurePolicy policy) {
            super(MANAGER, new PositionManager(), POSITIONS, OUTCOMES, policy);
        }

        @Override
        protected void onNotApplied(IngestionResult result, Datum payload) {
            if (payload instanceof Execution e && "f2".equals(e.eventId())) {
                throw new IllegalStateException("the downstream handler refused a quarantine");
            }
        }
    }

    private static final class Downstream extends AbstractActor {
        final List<PositionState> positions = new CopyOnWriteArrayList<>();
        final List<EventOutcome> outcomes = new CopyOnWriteArrayList<>();

        Downstream(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (payload instanceof PositionState p) positions.add(p);
            else if (payload instanceof EventOutcome o) outcomes.add(o);
        }
    }
}
