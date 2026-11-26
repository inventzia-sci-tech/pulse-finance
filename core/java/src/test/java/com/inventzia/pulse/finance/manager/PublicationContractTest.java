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

import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.schemas.Position;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.common.EventOutcome;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The contract between booking a point and publishing it.
 *
 * <p>Three things it has to get right, each of which was wrong in a way that read as success:
 * which time a point is routed on, which outputs a delivery is measured against, and what the
 * valuation says on a point that invalidated its own mark.
 */
class PublicationContractTest {

    private static final AccountingIdentity CL_ALPHA =
            new AccountingIdentity("alpha", "book1", "CL");
    private static final Topic<Position> POSITIONS = new Topic<>("positions", Position.class);
    private static final Topic<PositionState> STATES = new Topic<>("states", PositionState.class);
    private static final Topic<EventOutcome> OUTCOMES =
            new Topic<>("outcomes", EventOutcome.class);
    private static final Topic<Execution> FILLS = new Topic<>("fills", Execution.class);
    private static final Topic<Instrument> INSTRUMENTS =
            new Topic<>("instruments", Instrument.class);
    private static final Topic<CorpAction> ACTIONS = new Topic<>("actions", CorpAction.class);
    private static final Topic<Quote> QUOTES = new Topic<>("quotes", Quote.class);

    // ------------------------------------------------------------------
    // The two times
    // ------------------------------------------------------------------

    @Test
    void aPointPublishedAsItIsBookedCarriesTheSameTimeTwice() {
        Both a = new Both();
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(a.positions).singleElement().satisfies(p -> {
            assertThat(p.positionTime()).isEqualTo(1_100L);
            assertThat(p.publicationTime()).isEqualTo(1_100L);
        });
        assertThat(a.states).singleElement().satisfies(s -> {
            assertThat(s.stateTime()).isEqualTo(1_100L);
            assertThat(s.publicationTime()).isEqualTo(1_100L);
        });
    }

    @Test
    void aDelayedPointKeepsItsAccountingTimeAndTakesANewPublicationTime() {
        Both a = new Both();
        a.onEvent(FILLS, fill("f1", 10, 1_100L));         // held: no instrument yet
        a.onEvent(INSTRUMENTS, instrument(9_000L));       // released here

        assertThat(a.positions).singleElement().satisfies(p -> {
            assertThat(p.positionTime()).as("when the fill happened").isEqualTo(1_100L);
            assertThat(p.publicationTime()).as("when it was told").isEqualTo(9_000L);
        });
        assertThat(a.states).singleElement().satisfies(s -> {
            assertThat(s.stateTime()).isEqualTo(1_100L);
            assertThat(s.publicationTime()).isEqualTo(9_000L);
        });
    }

    @Test
    void aRepublishedPointTakesAFreshPublicationTimeAndKeepsItsAccountingTime() {
        // A retry is visibly a retry, not a second position at a second moment.
        Both a = new Both();
        a.failing = true;
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        assertThat(a.positions).isEmpty();

        a.failing = false;
        a.onEvent(QUOTES, quote(5_000L, "60", "62"));     // moves the clock on
        assertThat(a.republishUnpublished()).isOne();

        Position p = a.positions.get(a.positions.size() - 1);
        assertThat(p.positionTime()).isEqualTo(1_100L);
        assertThat(p.publicationTime()).isEqualTo(5_000L);
    }

    @Test
    void aFutureDatedBookingNeverPublishesBeforeItsOwnAccountingTime() {
        // Nothing forbids an event timed ahead of the dispatch clock, and publishing it at "now"
        // would put publicationTime before positionTime and break the schema's own promise.
        Both a = new Both();
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 9_999L));

        Position p = a.positions.get(0);
        assertThat(p.publicationTime()).isGreaterThanOrEqualTo(p.positionTime());
    }

    @Test
    void aPointRecoveredFromACheckpointIsOfferedUnderThisRunsClock(@TempDir Path dir) {
        // It carries the publication time of the attempt that failed, which is in the previous
        // run. Re-offering it under that time is refused as acausal on a real bus, which would
        // make a recovered publication permanently unsendable -- the very defect the two times
        // exist to remove, reappearing at the one moment recovery depends on.
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(dir.resolve("j.jsonl")));
        Both a = new Both(PositionManagerActor.FailurePolicy.HALT, m);
        a.failing = true;
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        assertThat(a.owedCount()).isOne();

        Path file = dir.resolve("manager.json");
        m.checkpoint(a.pendingForCheckpoint()).writeTo(file);
        m.journal().orElseThrow().close();

        // A fresh run over the same books, starting well after the point was booked.
        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("j.jsonl")));
        Both next = new Both(PositionManagerActor.FailurePolicy.HALT, restored);
        next.onStartUp(9_000L);

        assertThat(next.adoptRecoveredPublications()).isOne();

        assertThat(next.positions).singleElement().satisfies(p -> {
            assertThat(p.positionTime()).as("still the fill's own time").isEqualTo(1_100L);
            assertThat(p.publicationTime()).as("offered under the new run's clock")
                    .isEqualTo(9_000L);
        });
        assertThat(restored.bookedButUnpublished()).isEmpty();
    }

    // ------------------------------------------------------------------
    // Delivery is measured against the configured outputs
    // ------------------------------------------------------------------

    @Test
    void anActorPublishingOnlyStatesStillMarksItsEventsPublished() {
        // It never did: delivery was keyed to the compact view, so every event such an actor
        // handled sat in bookedButUnpublished() as a gap that did not exist.
        StatesOnly a = new StatesOnly();
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(a.states).hasSize(1);
        assertThat(a.manager().stateOf("f1")).contains(EventState.PUBLISHED);
        assertThat(a.manager().bookedButUnpublished()).isEmpty();
    }

    @Test
    void anActorWithNoOutputsOwesNobodyAnything() {
        // An empty duty, discharged. Left BOOKED instead, a book-only actor would accumulate an
        // un-clearable backlog in the ledger and an unbounded unannounced map in the manager.
        PositionManagerActor a = new PositionManagerActor("books", new PositionManager());
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(a.manager().stateOf("f1")).contains(EventState.PUBLISHED);
        assertThat(a.manager().bookedButUnpublished()).isEmpty();
        assertThat(a.manager().unannouncedUpdates()).isEmpty();
    }

    @Test
    void anEventIsNotPublishedWhileAConfiguredOutputIsStillMissingIt() {
        // The reverse error: the compact view went out, the state did not, and the books said
        // the event was published while a configured subscriber was missing points.
        Both a = new Both();
        a.failStates = true;
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(a.positions).hasSize(1);
        assertThat(a.states).isEmpty();
        assertThat(a.manager().stateOf("f1")).contains(EventState.BOOKED);
        assertThat(a.manager().bookedButUnpublished())
                .extracting(EventLedger.Entry::eventId).containsExactly("f1");
        assertThat(a.owedCount()).isOne();
    }

    @Test
    void onlyTheOutputStillMissingItIsRetried() {
        // Re-sending the half that already arrived would publish it twice.
        Both a = new Both();
        a.failStates = true;
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        assertThat(a.positions).hasSize(1);

        a.failStates = false;
        assertThat(a.republishUnpublished()).isOne();

        assertThat(a.positions).as("not sent a second time").hasSize(1);
        assertThat(a.states).hasSize(1);
        assertThat(a.manager().stateOf("f1")).contains(EventState.PUBLISHED);
    }

    @Test
    void aFailedStateIsRetainedRatherThanDropped() {
        // It used to be dropped, on the reasoning that the next mark supersedes it -- true of a
        // mark-driven point, false of a booking's, whose cash and realized PnL totals as they
        // stood at that event are restated by nothing later.
        Both a = new Both();
        a.failStates = true;
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(a.unpublishedStates()).singleElement()
                .satisfies(s -> assertThat(s.stateTime()).isEqualTo(1_100L));
        assertThat(a.unpublished()).as("the compact view did arrive, so it is not owed").isEmpty();
    }

    // ------------------------------------------------------------------
    // The split invalidates its valuation before the point is captured
    // ------------------------------------------------------------------

    @Test
    void theStatePublishedForASplitReportsNoValuation() {
        // The withdrawal used to happen after book() captured the update, so the captured mark
        // was the pre-split one: the published state valued the post-split quantity at the
        // pre-split price and announced invented profit as AVAILABLE -- in the one place anybody
        // would read it. Only the state stream carries valuation, so only it showed this.
        Both a = new Both();
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.onEvent(QUOTES, quote(1_200L, "60", "62"));
        a.states.clear();

        a.onEvent(ACTIONS, split("ca-1", 1_300L));

        PositionState s = a.states.get(0);
        assertThat(s.positionPoint()).isEqualTo("CACT");
        assertThat(s.signedPosition()).as("the split applied").isEqualTo(20L);
        assertThat(s.valuationStatus()).as("the unit changed, so the mark is gone")
                .isEqualTo("NO_QUOTE");
        assertThat(s.markPrice()).isNull();
        assertThat(s.unrealizedPnl()).isNull();
    }

    @Test
    void aPostSplitQuoteValuesItAgain() {
        Both a = new Both();
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.onEvent(ACTIONS, split("ca-1", 1_300L));
        a.states.clear();

        a.onEvent(QUOTES, quote(1_400L, "30", "32"));

        assertThat(a.states).singleElement().satisfies(s -> {
            assertThat(s.valuationStatus()).isEqualTo("AVAILABLE");
            assertThat(s.markPrice()).isEqualByComparingTo(new BigDecimal("31"));
            assertThat(s.signedPosition()).isEqualTo(20L);
        });
    }

    // ------------------------------------------------------------------
    // The failure policy
    // ------------------------------------------------------------------

    @Test
    void theDefaultPolicyHaltsTheActorOnAnInternalFailure() {
        Breaking a = new Breaking(PositionManagerActor.FailurePolicy.HALT);
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        assertThat(a.manager().trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));

        a.setBreaking(true);
        a.onEvent(FILLS, misdenominated("f2", 1_200L));

        assertThat(a.isHalted()).isTrue();
        assertThat(a.manager().trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("the books stand where they were").isEqualByComparingTo(new BigDecimal("10"));
        assertThat(a.failure()).containsInstanceOf(IllegalStateException.class);
        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .contains(PositionManagerActor.Outcomes.ACTOR_FAILED);
    }

    @Test
    void aHaltedActorRefusesLaterEventsRatherThanBookingThem() {
        // Books that stop are a problem somebody fixes; books that keep moving after an internal
        // failure are a problem nobody sees until they are reconciled against something else.
        Breaking a = new Breaking(PositionManagerActor.FailurePolicy.HALT);
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.setBreaking(true);
        a.onEvent(FILLS, misdenominated("f1", 1_100L));
        a.setBreaking(false);

        a.onEvent(FILLS, fill("f2", 7, 1_200L));
        a.onEvent(FILLS, fill("f3", 3, 1_300L));

        assertThat(a.manager().trackerFor(CL_ALPHA)).as("nothing booked after the halt").isEmpty();
        assertThat(a.refusedWhileHaltedCount()).isEqualTo(2);
        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .as("reported once, not once per refused event")
                .containsExactly(PositionManagerActor.Outcomes.QUARANTINED,
                                 PositionManagerActor.Outcomes.ACTOR_FAILED,
                                 PositionManagerActor.Outcomes.REFUSED_WHILE_HALTED);
    }

    @Test
    void theContinuePolicyKeepsBookingAfterAnInternalFailure() {
        Breaking a = new Breaking(PositionManagerActor.FailurePolicy.CONTINUE);
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.setBreaking(true);
        a.onEvent(FILLS, misdenominated("f1", 1_100L));
        a.setBreaking(false);

        a.onEvent(FILLS, fill("f2", 7, 1_200L));

        assertThat(a.isHalted()).isFalse();
        assertThat(a.refusedWhileHaltedCount()).isZero();
        assertThat(a.manager().trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("the later fill was booked").isEqualByComparingTo(new BigDecimal("7"));
        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .containsExactly(PositionManagerActor.Outcomes.QUARANTINED,
                                 PositionManagerActor.Outcomes.ACTOR_FAILED);
    }

    @Test
    void anExplicitRetryCannotBookWhileHalted() {
        // A halt that covered only the feed was not a halt at all: an operator releasing a held
        // event booked straight through a latch that said the books had stopped, which is worse
        // than not halting, because the latch is what anybody looking would trust. Measured
        // before the guard: halted=true, and retry("split") doubled the position from 10 to 20.
        Breaking a = new Breaking(PositionManagerActor.FailurePolicy.HALT);
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.onEvent(ACTIONS, split("split", 1_100L));       // held: no position in CL yet
        a.onEvent(FILLS, fill("f1", 10, 1_200L));
        assertThat(a.manager().quarantine().isHeld("split")).isTrue();

        a.setBreaking(true);
        a.onEvent(FILLS, misdenominated("bad", 1_300L));  // quarantine -> onNotApplied throws
        a.setBreaking(false);
        assertThat(a.isHalted()).isTrue();

        assertThat(a.retry("split")).isEmpty();
        assertThat(a.retryAll()).isZero();

        assertThat(a.manager().trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("the split did not apply, so the books stand where the halt left them")
                .isEqualByComparingTo(new BigDecimal("10"));
        assertThat(a.manager().quarantine().isHeld("split"))
                .as("and it is still held, for whoever resolves the halt").isTrue();
        assertThat(a.refusedWhileHaltedCount()).isEqualTo(2);
    }

    @Test
    void publicationRepairIsStillAllowedWhileHalted() {
        // Deliberately not covered by the guard: republishing moves nothing in the books, it
        // finishes delivering points already booked. Refusing it would freeze the books and
        // leave subscribers permanently behind them, which helps nobody.
        Breaking a = new Breaking(PositionManagerActor.FailurePolicy.HALT);
        a.onEvent(INSTRUMENTS, instrument(1_000L));
        a.failing = true;
        a.onEvent(FILLS, fill("f1", 10, 1_100L));         // booked, publication refused
        a.failing = false;
        assertThat(a.owedCount()).isOne();

        a.setBreaking(true);
        a.onEvent(FILLS, misdenominated("bad", 1_300L));
        a.setBreaking(false);
        assertThat(a.isHalted()).isTrue();

        assertThat(a.republishUnpublished()).as("the gap is closed even though booking stopped")
                .isOne();
        assertThat(a.positions).hasSize(1);
        assertThat(a.manager().bookedButUnpublished()).isEmpty();
    }

    @Test
    void quarantiningBadInputIsNotAnInternalFailure() {
        // The distinction the policy rests on. A fill for an unknown instrument is a thing feeds
        // do; halting on it would stop the books over a message that was handled correctly.
        Breaking a = new Breaking(PositionManagerActor.FailurePolicy.HALT);
        a.onEvent(FILLS, fill("f1", 10, 1_100L));         // no instrument: quarantined

        assertThat(a.quarantinedCount()).isOne();
        assertThat(a.isHalted()).isFalse();
        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .containsExactly(PositionManagerActor.Outcomes.QUARANTINED);
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    /** Publishes both outputs, and can be made to refuse either. */
    private static class Both extends PositionManagerActor {
        final List<Position> positions = new ArrayList<>();
        final List<PositionState> states = new ArrayList<>();
        final List<EventOutcome> outcomes = new ArrayList<>();
        boolean failing;
        boolean failStates;

        Both() { this(FailurePolicy.HALT, new PositionManager()); }

        Both(FailurePolicy policy, PositionManager manager) {
            super("manager", manager, POSITIONS, STATES, OUTCOMES, policy);
        }

        @Override protected void emit(Position p) {
            if (failing) throw new IllegalStateException("position output unavailable");
            positions.add(p);
        }

        @Override protected void emitState(PositionState s) {
            if (failing || failStates) throw new IllegalStateException("state output unavailable");
            states.add(s);
        }

        @Override protected void emitOutcome(EventOutcome o) { outcomes.add(o); }

    }

    /** Publishes states only. */
    private static final class StatesOnly extends PositionManagerActor {
        final List<PositionState> states = new ArrayList<>();

        StatesOnly() { super("manager", new PositionManager(), null, STATES); }

        @Override protected void emitState(PositionState s) { states.add(s); }
    }

    /**
     * Fails where an internal failure actually arises: in the actor's own extension code.
     *
     * <p>Not from {@code emit}, which was the first thing tried and is wrong -- a publication
     * that throws is caught, counted and retained, which is the designed behaviour and not a
     * failure of the actor at all. {@code onNotApplied} is a documented seam that runs inside the
     * handling, and a deployment that throws from it is exactly the case that used to escape into
     * Beacon and be swallowed.
     */
    private static final class Breaking extends Both {
        private boolean breaking;

        Breaking(FailurePolicy policy) { super(policy, new PositionManager()); }

        void setBreaking(boolean b) { breaking = b; }

        @Override protected void onNotApplied(IngestionResult result, Datum payload) {
            if (breaking) {
                throw new IllegalStateException("the downstream handler refused a quarantine");
            }
        }
    }

    /** A fill in a currency the instrument does not settle in, so the manager quarantines it. */
    private static Execution misdenominated(String eventId, long at) {
        return new Execution(CL_ALPHA.key(), at, eventId, "CL", "alpha", "book1", "ibkr",
                             "BUY", 1L, new BigDecimal("50"), "EUR", "venue-" + eventId,
                             null, null, null, null, null, null, null, null, null);
    }

    private static Instrument instrument(long at) {
        return new Instrument("CL", at, "FUT", "USD", BigDecimal.ONE, 0,
                              2, "NYMEX", null, "Energy", "Crude", "WTI");
    }

    private static Execution fill(String eventId, long qty, long at) {
        return new Execution(CL_ALPHA.key(), at, eventId, "CL", "alpha", "book1", "ibkr",
                             "BUY", qty, new BigDecimal("50"), "USD", "venue-" + eventId,
                             null, null, null, null, null, null, null, null, null);
    }

    private static Quote quote(long at, String bid, String ask) {
        return new Quote("CL", at, "feed", "USD", new BigDecimal(bid), new BigDecimal(ask),
                         null, null, null);
    }

    private static CorpAction split(String eventId, long at) {
        return new CorpAction(CL_ALPHA.key(), at, eventId, "CA-1", null, "CL", "alpha", "book1",
                              "ibkr", "2-for-1 split", 1L, 2L, 0L, BigDecimal.ZERO,
                              null, null, null, null, null);
    }
}
