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
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dispatch and publication: the two things the manager cannot do for itself.
 *
 * <p>Nothing here re-tests a booking decision, because those belong to {@link PositionManagerTest}
 * and are provable without an engine. What is tested here is that each payload type reaches the
 * right {@code accept}, that an applied booking publishes a {@link PositionState} carrying the
 * tracker's state under the schema's own conversion contract, and that a payload nobody handles is
 * reported rather than swallowed.
 *
 * <p>Publication is observed through the {@code emit} seam rather than a running engine:
 * {@code AbstractActor.publish} is final and throws until an engine registers the actor, and the
 * behaviour under test is the projection from tracker to datum, not the bus.
 */
class PositionManagerActorTest {

    private static final AccountingIdentity CL_ALPHA =
            new AccountingIdentity("alpha", "book1", "CL");
    private static final Topic<PositionState> POSITIONS = new Topic<>("positions", PositionState.class);

    /** Captures what would have been published, and what was not applied. */
    private static final class Capturing extends PositionManagerActor {
        final List<PositionState> published = new ArrayList<>();
        final List<IngestionResult> notApplied = new ArrayList<>();

        Capturing(PositionManager m, Topic<PositionState> topic) { super("positions", m, topic); }

        @Override protected void emitState(PositionState p) { published.add(p); }
        @Override protected void onNotApplied(IngestionResult r, Datum payload) {
            notApplied.add(r);
        }
    }

    private static Instrument clInstrument() {
        return TestInstruments.of("CL", 1_000L, "FUT", "USD", new BigDecimal("1000"), 0,
                              2, "NYMEX", null, "Energy", "Crude", "WTI Crude Futures");
    }

    private static Execution fill(String eventId, String side, long qty, String price) {
        return new Execution(
                CL_ALPHA.key(), 1_100L, eventId, "CL", "alpha", "book1", "ibkr",
                side, qty, new BigDecimal(price), "USD", "venue-" + eventId,
                null, null, null, null, null, null, null, null, null);
    }

    private static Capturing readyActor() {
        Capturing a = new Capturing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        return a;
    }

    @Test
    void aFillIsBookedAndPublishedAsATradePositionPoint() {
        Capturing a = readyActor();
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));

        assertThat(a.appliedCount()).isOne();
        assertThat(a.published).hasSize(1);

        PositionState p = a.published.get(0);
        assertThat(p.instrumentId()).isEqualTo("CL");
        assertThat(p.signedPosition()).isEqualTo(10L);
        assertThat(p.positionVwap()).isEqualByComparingTo(new BigDecimal("50"));
        assertThat(p.positionPoint()).as("the original's code for a trade-driven point")
                .isEqualTo("ID_TRD");
        assertThat(p.stateTime()).as("the event's own time, not a clock reading")
                .isEqualTo(1_100L);
    }

    @Test
    void aChargeIsBookedAndPublishedAsACashFlowPositionPoint() {
        Capturing a = readyActor();
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.published.clear();

        Cost c = new Cost(CL_ALPHA.key(), 1_200L, "fee-1", "CL", "alpha", "book1", "ibkr",
                          new BigDecimal("3.75"), "USD", "exchange clearing fee", null, null, null);
        a.onEvent(new Topic<>("costs", Cost.class), c);

        assertThat(a.published).hasSize(1);
        PositionState p = a.published.get(0);
        assertThat(p.positionPoint()).isEqualTo("CASHFLOW");
        assertThat(p.signedPosition()).as("a charge moves cash, not the position").isEqualTo(10L);
        assertThat(a.manager().trackerFor(CL_ALPHA).orElseThrow().cumulativeFees())
                .isEqualByComparingTo(new BigDecimal("3.75"));
    }

    @Test
    void aFlatPositionPublishesZeroVwapAsTheSchemaRequires() {
        // The conversion contract stated on PositionState's own fields: the kernel reports an absent
        // VWAP for a flat position because no average price exists, and this datum publishes 0,
        // as the original did. A reader tells "flat" from "acquired at zero" by signedPosition.
        Capturing a = readyActor();
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-2", "SELL", 10, "55"));

        PositionState flat = a.published.get(a.published.size() - 1);
        assertThat(flat.signedPosition()).isZero();
        assertThat(flat.positionVwap()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void withoutATopicItBooksAndPublishesNothing() {
        PositionManager m = new PositionManager();
        PositionManagerActor a = new PositionManagerActor("positions", m);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));

        assertThat(a.appliedCount()).isOne();
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));
        // publish() would have thrown, since nothing registered this actor with an engine. That it
        // does not is the point: publication is optional, not merely tolerated.
    }

    @Test
    void aQuarantinedEventPublishesNothingAndIsReported() {
        Capturing a = new Capturing(new PositionManager(), POSITIONS);   // no instrument published
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));

        assertThat(a.quarantinedCount()).isOne();
        assertThat(a.appliedCount()).isZero();
        assertThat(a.published).as("nothing was booked, so there is no position to announce")
                .isEmpty();
        assertThat(a.notApplied).hasSize(1);
        assertThat(a.notApplied.get(0).detail()).contains("no description published");
    }

    @Test
    void aVoidPublishesTheCorrectedPositionAsACorrectionPoint() {
        Capturing a = readyActor();
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.published.clear();

        EventVoid v = new EventVoid(CL_ALPHA.key(), 1_300L, "void-1", "CL", "alpha", "book1",
                                    "ibkr", "ev-1", Execution.TYPE_ID, null, null, "busted");
        a.onEvent(new Topic<>("voids", EventVoid.class), v);

        assertThat(a.published).singleElement().satisfies(st -> {
            assertThat(st.positionPoint()).isEqualTo("COR-TRD");
            assertThat(st.signedPosition()).isZero();
        });
        assertThat(a.manager().quarantine().isHeld("void-1")).isFalse();
    }

    @Test
    void aRedeliveredFillIsCountedAsADuplicateAndNotRepublished() {
        // Republishing an unchanged position would make a duplicate indistinguishable from a real
        // position point for any consumer counting them.
        Capturing a = readyActor();
        Execution e = fill("ev-1", "BUY", 10, "50");
        a.onEvent(new Topic<>("fills", Execution.class), e);
        a.onEvent(new Topic<>("fills", Execution.class), e);

        assertThat(a.appliedCount()).isOne();
        assertThat(a.duplicateCount()).isOne();
        assertThat(a.published).hasSize(1);
        assertThat(a.notApplied).hasSize(1);
        assertThat(a.notApplied.get(0).kind())
                .isEqualTo(IngestionResult.Kind.IGNORED_DUPLICATE);
    }

    @Test
    void referenceDataIsAcceptedAndPublishesNoPosition() {
        Capturing a = new Capturing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());

        assertThat(a.manager().catalog().specFor("CL")).isPresent();
        assertThat(a.published).as("an instrument is not a position point").isEmpty();
        assertThat(a.appliedCount()).as("reference data is not a booking").isZero();
    }

    @Test
    void aPayloadNobodyHandlesIsCountedRatherThanIgnored() {
        // A subscription with no handler otherwise looks exactly like a feed that went quiet.
        Capturing a = readyActor();
        a.onEvent(new Topic<>("heartbeat", HeartBeat.class), new HeartBeat("hb", 1L));

        assertThat(a.unhandledCount()).isOne();
        assertThat(a.appliedCount()).isZero();
        assertThat(a.published).isEmpty();
    }

    // ------------------------------------------------------------------
    // Every booking announces, including a quarantine release
    // ------------------------------------------------------------------

    @Test
    void anArrivingInstrumentReleasesWhatWasWaitingForItAndPublishes() {
        // A fill before its instrument is the ordinary out-of-order case. The description taking
        // effect is also the only moment the actor can still publish the release: an operator
        // calling retryAll() after a run has ended would book with no bus to announce on.
        Capturing a = new Capturing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        assertThat(a.published).isEmpty();
        assertThat(a.manager().stateOf("ev-1")).contains(EventState.HELD);

        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());

        assertThat(a.published).as("the release announced the position point").hasSize(1);
        assertThat(a.published.get(0).accountingKey()).isEqualTo(CL_ALPHA.key());
        assertThat(a.published.get(0).positionPoint()).isEqualTo("ID_TRD");
        assertThat(a.manager().stateOf("ev-1"))
                .as("published, not merely booked")
                .contains(EventState.PUBLISHED);
        assertThat(a.retry("ev-1")).as("nothing left to retry").isEmpty();
    }

    @Test
    void severalHeldFillsAreAllReleasedTogether() {
        Capturing a = new Capturing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-2", "BUY", 5, "50"));
        assertThat(a.manager().ledger().countInState(EventState.HELD)).isEqualTo(2);

        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());

        assertThat(a.published).hasSize(2);
        assertThat(a.manager().quarantine().size()).isZero();
        assertThat(a.manager().ledger().countInState(EventState.PUBLISHED)).isEqualTo(2);
    }

    @Test
    void aReleaseGoingStraightToTheManagerIsAnnouncedWhenTheActorAdoptsIt() {
        // The instrument given straight to the manager releases the fill there, so no publisher
        // saw it: the event is BOOKED and nothing was announced. That is exactly what
        // adoptRecoveredPublications is for, and the same situation replay leaves behind.
        PositionManager m = new PositionManager();
        Capturing a = new Capturing(m, POSITIONS);
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        assertThat(a.manager().stateOf("ev-1")).contains(EventState.HELD);

        m.accept(clInstrument());                       // not via the actor
        assertThat(a.published).isEmpty();
        assertThat(m.stateOf("ev-1")).contains(EventState.BOOKED);

        assertThat(a.adoptRecoveredPublications()).isOne();
        assertThat(a.published).hasSize(1);
        assertThat(m.stateOf("ev-1")).contains(EventState.PUBLISHED);
    }

    @Test
    void severalReleasesGoingStraightToTheManagerAreAllAdopted() {
        PositionManager m = new PositionManager();
        Capturing a = new Capturing(m, POSITIONS);
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-2", "BUY", 5, "50"));
        m.accept(clInstrument());

        assertThat(a.adoptRecoveredPublications()).isEqualTo(2);
        assertThat(a.published).hasSize(2);
        assertThat(m.bookedButUnpublished()).isEmpty();
    }

    @Test
    void anAppliedResultAlwaysCarriesTheUpdateToPublish() {
        // Enforced by IngestionResult's own constructor, so there is no path on which a booking
        // quietly fails to produce an announcement.
        PositionManager m = new PositionManager();
        m.accept(clInstrument());
        IngestionResult applied = m.accept(fill("ev-1", "BUY", 10, "50"));
        assertThat(applied.update()).isNotNull();
        assertThat(applied.update().identity()).isEqualTo(CL_ALPHA);
        assertThat(applied.update().positionPoint()).isEqualTo("ID_TRD");

        IngestionResult duplicate = m.accept(fill("ev-1", "BUY", 10, "50"));
        assertThat(duplicate.update()).as("nothing moved, so nothing to announce").isNull();
    }

    // ------------------------------------------------------------------
    // A failed publication is retained, not lost
    // ------------------------------------------------------------------

    @Test
    void aFailedPublicationIsRetainedAndCanBeRepublished() {
        Failing a = new Failing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));

        assertThat(a.appliedCount()).as("the booking stands").isOne();
        assertThat(a.publishFailureCount()).isOne();
        assertThat(a.unpublished()).hasSize(1);
        assertThat(a.unpublished().get(0).signedPosition()).isEqualTo(10L);

        a.failing = false;
        assertThat(a.republishUnpublished()).isOne();
        assertThat(a.unpublished()).isEmpty();
        assertThat(a.delivered).hasSize(1);
    }

    @Test
    void republicationSendsTheOriginalUpdateNotCurrentState() {
        // "Retrying the original immutable update is different from publishing whatever state
        // exists later": the retained point is the one that happened, at the time it happened.
        Failing a = new Failing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));

        a.failing = false;
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-2", "BUY", 7, "50"));
        assertThat(a.delivered).extracting(PositionState::signedPosition).containsExactly(17L);

        a.republishUnpublished();
        assertThat(a.delivered).extracting(PositionState::signedPosition)
                .as("the lost point reports 10, the position as it then stood, not today's 17")
                .containsExactly(17L, 10L);
    }

    @Test
    void aRepublicationThatFailsAgainStaysRetainedInOrder() {
        Failing a = new Failing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-2", "BUY", 1, "50"));

        assertThat(a.unpublished()).hasSize(2);
        assertThat(a.republishUnpublished()).isZero();
        assertThat(a.unpublished()).extracting(PositionState::signedPosition)
                .as("still both, still oldest first")
                .containsExactly(10L, 11L);
    }

    /** Publishes into a list, but fails while {@code failing} is set. */
    private static final class Failing extends PositionManagerActor {
        boolean failing = true;
        final List<PositionState> delivered = new ArrayList<>();

        Failing(PositionManager m, Topic<PositionState> topic) { super("positions", m, topic); }

        @Override protected void emitState(PositionState p) {
            if (failing) {
                super.emitState(p);         // publish() throws unregistered, exercising the real path
            } else {
                delivered.add(p);
            }
        }
    }

    // ------------------------------------------------------------------
    // Quotes and state points
    // ------------------------------------------------------------------

    @Test
    void aQuoteRepublishesEveryPositionInTheInstrumentAsAMarkPoint() {
        StateCapturing a = new StateCapturing(new PositionManager());
        a.publishOnEveryQuote(true);                     // off by default (D6)
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.states.clear();

        a.onEvent(new Topic<>("quotes", Quote.class),
                  new Quote("CL", 1_200L, "feed", "USD", new BigDecimal("60"),
                            new BigDecimal("62"), null, null, null));

        assertThat(a.markAcceptedCount()).isOne();
        assertThat(a.states).hasSize(1);
        PositionState s = a.states.get(0);
        assertThat(s.positionPoint()).as("the original's code for a mark-driven point")
                .isEqualTo("ID_MARK");
        assertThat(s.stateTime()).as("the quote's own time, not a clock reading").isEqualTo(1_200L);
        assertThat(s.valuationStatus()).isEqualTo("AVAILABLE");
        assertThat(s.unrealizedPnl()).isEqualByComparingTo(new BigDecimal("110000"));
    }

    @Test
    void aQuoteBooksNothing() {
        StateCapturing a = new StateCapturing(new PositionManager());
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        long appliedBefore = a.appliedCount();

        a.onEvent(new Topic<>("quotes", Quote.class),
                  new Quote("CL", 1_200L, "feed", "USD", new BigDecimal("60"),
                            new BigDecimal("62"), null, null, null));

        assertThat(a.appliedCount()).as("a quote changes valuation, not booked cost")
                .isEqualTo(appliedBefore);
        assertThat(a.manager().ledger().size()).as("and is not an event in the ledger").isOne();
    }

    @Test
    void aRejectedQuoteIsCountedAndPublishesNothing() {
        StateCapturing a = new StateCapturing(new PositionManager());   // no instrument
        a.onEvent(new Topic<>("quotes", Quote.class),
                  new Quote("CL", 1_200L, "feed", "USD", new BigDecimal("60"),
                            new BigDecimal("62"), null, null, null));

        assertThat(a.markRejectedCount()).isOne();
        assertThat(a.markAcceptedCount()).isZero();
        assertThat(a.states).isEmpty();
    }

    @Test
    void aSupersededQuoteIsCountedAndRepublishesNothing() {
        StateCapturing a = new StateCapturing(new PositionManager());
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("quotes", Quote.class),
                  new Quote("CL", 2_000L, "feed", "USD", new BigDecimal("60"),
                            new BigDecimal("62"), null, null, null));
        a.states.clear();

        a.onEvent(new Topic<>("quotes", Quote.class),
                  new Quote("CL", 1_000L, "feed", "USD", new BigDecimal("10"),
                            new BigDecimal("12"), null, null, null));

        assertThat(a.markSupersededCount()).isOne();
        assertThat(a.states).as("nothing revalued, so nothing announced").isEmpty();
    }

    @Test
    void aBookingAlsoProducesAStatePoint() {
        // A booking publishes its state point straight away, whether or not anything has valued
        // it yet: what is booked is required, what is valued is nullable behind valuationStatus.
        StateCapturing a = new StateCapturing(new PositionManager());
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));

        assertThat(a.states).hasSize(1);
        assertThat(a.states.get(0).positionPoint()).isEqualTo("ID_TRD");
        assertThat(a.states.get(0).valuationStatus())
                .as("booked before any quote arrived")
                .isEqualTo("NO_QUOTE");
        assertThat(a.states.get(0).unrealizedPnl()).isNull();
    }

    @Test
    void eachDeferredAnnouncementReportsThePositionAsItWasWhenApplied() {
        // Measured before the fix: two held purchases of 10 and 7, released together, both read
        // the final tracker and announced 17 and 17. An intermediate state cannot be
        // reconstructed from a later one, so each update carries the state it was applied against.
        Capturing a = new Capturing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("fills", Execution.class), fill("b1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("b2", "BUY", 7, "50"));
        assertThat(a.published).isEmpty();

        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());

        assertThat(a.published).extracting(PositionState::signedPosition)
                .as("10 then 17, not 17 twice")
                .containsExactly(10L, 17L);
        assertThat(a.manager().unannouncedUpdates()).isEmpty();
    }

    @Test
    void adoptedBookingsAlsoReportTheirOwnHistoricalPosition() {
        // The same defect on the adoption path: the manager books while handling the instrument,
        // and the actor adopts afterwards, so by then the tracker has moved on twice.
        PositionManager m = new PositionManager();
        Capturing a = new Capturing(m, POSITIONS);
        a.onEvent(new Topic<>("fills", Execution.class), fill("b1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("b2", "BUY", 7, "50"));

        m.accept(clInstrument());                 // straight to the manager: no publisher saw it
        assertThat(a.published).isEmpty();
        assertThat(m.unannouncedUpdates()).hasSize(2);

        assertThat(a.adoptRecoveredPublications()).isEqualTo(2);
        assertThat(a.published).extracting(PositionState::signedPosition).containsExactly(10L, 17L);
    }

    @Test
    void aDeferredAnnouncementReportsTheVwapAsItWasToo() {
        // Not only quantity: the captured snapshot carries the cost basis, so the VWAP reported is
        // the one that held at the time rather than the blended one that followed.
        Capturing a = new Capturing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("fills", Execution.class), fill("b1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("b2", "BUY", 10, "70"));
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());

        assertThat(a.published).extracting(PositionState::positionVwap)
                .as("50 when the first applied, 60 blended after the second")
                .containsExactly(new BigDecimal("50.000000000000"),
                                 new BigDecimal("60.000000000000"));
    }

    @Test
    void theImmediatePathReportsTenThenSeventeenAsWell() {
        // The same expectation as the deferred, adopted and restarted paths, asserted here so the
        // four are one contract rather than four accidents: whichever route an update reaches a
        // subscriber by, it reports the position the booking produced.
        Capturing a = new Capturing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("b1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("b2", "BUY", 7, "50"));

        assertThat(a.published).extracting(PositionState::signedPosition).containsExactly(10L, 17L);
    }

    @Test
    void republicationAfterFailureReportsTenThenSeventeenInOrder() {
        // Both publications fail, so both are retained, and the tracker has reached 17 by the time
        // either is retried. Retrying from the captured updates reports 10 then 17; retrying from
        // the manager's current state would report 17 twice, and in no guaranteed order.
        Failing a = new Failing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("b1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("b2", "BUY", 7, "50"));
        assertThat(a.unpublished()).hasSize(2);

        a.failing = false;
        assertThat(a.republishUnpublished()).isEqualTo(2);
        assertThat(a.delivered).extracting(PositionState::signedPosition).containsExactly(10L, 17L);
    }

    /** Captures published states, with no position topic so only states are observed. */
    private static final class StateCapturing extends PositionManagerActor {
        final List<PositionState> states = new ArrayList<>();

        StateCapturing(PositionManager m) {
            super("positions", m, new Topic<>("states", PositionState.class));
        }

        @Override protected void emitState(PositionState s) { states.add(s); }
    }

    @Test
    void twoStrategiesBookSeparatelyThroughOneActor() {
        Capturing a = readyActor();
        AccountingIdentity beta = new AccountingIdentity("beta", "book1", "CL");

        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-a", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), new Execution(
                beta.key(), 1_100L, "ev-b", "CL", "beta", "book1", "ibkr",
                "SELL", 4L, new BigDecimal("50"), "USD", "v-b",
                null, null, null, null, null, null, null, null, null));

        assertThat(a.manager().trackers()).hasSize(2);
        // Same instrument, two accounting identities: both carry instrumentId "CL" as a field,
        // and each is keyed on its own accountingKey, so on one topic they do not contend for the
        // same (topic, key) routing slot.
        assertThat(a.published).extracting(PositionState::instrumentId).containsExactly("CL", "CL");
        assertThat(a.published).extracting(PositionState::signedPosition).containsExactly(10L, -4L);
    }
}
