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
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.common.EventOutcome;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the manager did with events that produced no position, published as events of their own.
 *
 * <p>The gap these close: a recording holds what travelled the bus, and a held fill, a refused
 * distribution and a publication that threw all travel nothing. Each was visible only in the run's
 * console log, which is prose, is not ordered with the data, and cannot be filtered or followed.
 */
class EventOutcomeTest {

    private static final AccountingIdentity CL_ALPHA =
            new AccountingIdentity("alpha", "book1", "CL");
    private static final Topic<PositionState> POSITIONS = new Topic<>("positions", PositionState.class);
    private static final Topic<EventOutcome> OUTCOMES =
            new Topic<>("outcomes", EventOutcome.class);
    private static final Topic<Execution> FILLS = new Topic<>("fills", Execution.class);
    private static final Topic<Instrument> INSTRUMENTS =
            new Topic<>("instruments", Instrument.class);
    private static final Topic<CorpAction> ACTIONS = new Topic<>("actions", CorpAction.class);
    private static final Topic<Quote> QUOTES = new Topic<>("quotes", Quote.class);

    // ------------------------------------------------------------------
    // Quarantine and release
    // ------------------------------------------------------------------

    @Test
    void aQuarantinedFillIsReportedWithTheReasonAndItsIdentity() {
        Reporting a = new Reporting();
        a.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(a.outcomes).hasSize(1);
        EventOutcome o = a.outcomes.get(0);
        assertThat(o.outcome()).isEqualTo(PositionManagerActor.Outcomes.QUARANTINED);
        assertThat(o.detail()).contains("no description published for instrument 'CL'");
        assertThat(o.eventId()).isEqualTo("f1");
        assertThat(o.accountingKey()).isEqualTo(CL_ALPHA.key());
        assertThat(o.strategyId()).isEqualTo("alpha");
        assertThat(o.portfolioId()).isEqualTo("book1");
        assertThat(o.instrumentId()).isEqualTo("CL");
        assertThat(o.sourceId()).isEqualTo("ibkr");
        assertThat(o.eventTypeId()).isEqualTo(Execution.TYPE_ID);
        assertThat(o.component()).isEqualTo("manager");
    }

    @Test
    void theKeyIsTheComponentSoTwoManagersCanShareATopic() {
        // Beacon routes one-to-one per (topic, key) and refuses a conflicting registration, so a
        // constant key would not crowd two managers together, it would stop the second being
        // registered at all. The same lesson the published position learned when it keyed on instrumentId.
        Reporting one = new Reporting("alpha-manager");
        Reporting two = new Reporting("beta-manager");
        one.onEvent(FILLS, fill("f1", 10, 1_100L));
        two.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(one.outcomes.get(0).getDatumKey()).isEqualTo("alpha-manager");
        assertThat(two.outcomes.get(0).getDatumKey()).isEqualTo("beta-manager");
    }

    @Test
    void aReleaseIsReportedAtTheTimeItHappenedNotTheTimeOfTheHeldEvent() {
        // A fill held on Monday and released on Tuesday is released on Tuesday. Stamping the
        // report with the held event's time would place the fact before it became true -- and,
        // on a real bus, would be refused outright as an acausal publish.
        Reporting a = new Reporting();
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.outcomes.clear();

        a.onEvent(INSTRUMENTS, clInstrument(9_000L));

        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .containsExactly(PositionManagerActor.Outcomes.RELEASED);
        EventOutcome released = a.outcomes.get(0);
        assertThat(released.outcomeTime()).as("when the release happened").isEqualTo(9_000L);
        assertThat(released.eventTime()).as("when the fill happened").isEqualTo(1_100L);
        assertThat(released.eventId()).isEqualTo("f1");
    }

    @Test
    void aReleaseIsReportedBeforeThePositionItProduces() {
        // So the stream reads in the order the facts happened: this was being held, and here is
        // the point it produced.
        Reporting a = new Reporting();
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.order.clear();

        a.onEvent(INSTRUMENTS, clInstrument(9_000L));

        assertThat(a.order).containsExactly("outcome:RELEASED", "position:10");
    }

    // ------------------------------------------------------------------
    // Publication
    // ------------------------------------------------------------------

    @Test
    void aFailedPublicationIsReportedAndSoIsItsRepair() {
        Failing a = new Failing();
        a.onEvent(INSTRUMENTS, clInstrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .containsExactly(PositionManagerActor.Outcomes.PUBLICATION_FAILED);
        EventOutcome failed = a.outcomes.get(0);
        assertThat(failed.eventId()).isEqualTo("f1");
        assertThat(failed.accountingKey()).isEqualTo(CL_ALPHA.key());
        assertThat(failed.eventTypeId()).as("taken from the ledger, since the payload is gone")
                .isEqualTo(Execution.TYPE_ID);
        assertThat(failed.detail()).contains("The booking stands", "BOOKED");

        a.failing = false;
        a.outcomes.clear();
        assertThat(a.republishUnpublished()).isOne();

        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .containsExactly(PositionManagerActor.Outcomes.PUBLICATION_REPAIRED);
        assertThat(a.outcomes.get(0).eventId()).isEqualTo("f1");
    }

    @Test
    void aRepairIsNotReportedWhileItKeepsFailing() {
        Failing a = new Failing();
        a.onEvent(INSTRUMENTS, clInstrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.outcomes.clear();

        assertThat(a.republishUnpublished()).isZero();

        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .as("it failed again, so it is another failure and not a repair")
                .containsExactly(PositionManagerActor.Outcomes.PUBLICATION_FAILED);
    }

    @Test
    void aReleaseAcrossATickIsReportedEvenThoughItsPositionCannotBePublished() {
        // The open two-times defect, now visible in the stream rather than only in a counter: a
        // position point keeps the event time of the transition it describes, so a release on a
        // later tick is refused by the bus as acausal. The report is stamped with the release,
        // not with the held event, so it goes out -- and the pair of them says exactly what
        // happened: this was released, and nobody was told.
        Failing a = new Failing();
        a.failOnlyPositions = true;
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.outcomes.clear();

        a.onEvent(INSTRUMENTS, clInstrument(9_000L));

        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .containsExactly(PositionManagerActor.Outcomes.RELEASED,
                                 PositionManagerActor.Outcomes.PUBLICATION_FAILED);
        assertThat(a.manager().bookedButUnpublished()).isNotEmpty();
    }

    // ------------------------------------------------------------------
    // Quotes, and the things that are not reported
    // ------------------------------------------------------------------

    @Test
    void aRefusedQuoteIsReportedWithItsInstrumentAndNoAccountingIdentity() {
        // A quote is booked to nobody, so it has an instrument and no identity. A position
        // reporting no valuation with quotes plainly arriving is otherwise unexplainable.
        Reporting a = new Reporting();
        a.onEvent(INSTRUMENTS, clInstrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.onEvent(QUOTES, quote(1_200L, "60", "62"));
        a.onEvent(ACTIONS, split("ca-1", 1_300L));
        a.outcomes.clear();

        a.onEvent(QUOTES, quote(1_300L, "60", "62"));        // at the floor: pre-split units

        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .containsExactly(PositionManagerActor.Outcomes.QUOTE_REFUSED);
        EventOutcome o = a.outcomes.get(0);
        assertThat(o.instrumentId()).isEqualTo("CL");
        assertThat(o.accountingKey()).isNull();
        assertThat(o.eventId()).as("a quote carries no event id").isNull();
        assertThat(o.eventTypeId()).isEqualTo(Quote.TYPE_ID);
        assertThat(o.detail()).contains("changed this instrument's units");
    }

    @Test
    void anAcceptedQuoteIsNotReported() {
        Reporting a = new Reporting();
        a.onEvent(INSTRUMENTS, clInstrument(1_000L));
        a.outcomes.clear();

        a.onEvent(QUOTES, quote(1_200L, "60", "62"));

        assertThat(a.outcomes).as("the stream is for what produced no position, not for success")
                .isEmpty();
    }

    @Test
    void aBenignDuplicateIsNotReported() {
        // A redelivery matching what was booked means nothing moved, which is the deduplication
        // working; in a replay those are routine enough to drown the stream meant to clarify it.
        Reporting a = new Reporting();
        a.onEvent(INSTRUMENTS, clInstrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.outcomes.clear();

        a.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(a.duplicateCount()).isOne();
        assertThat(a.outcomes).isEmpty();
    }

    @Test
    void aConflictingDuplicateIsReportedBecauseItIsQuarantined() {
        Reporting a = new Reporting();
        a.onEvent(INSTRUMENTS, clInstrument(1_000L));
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.outcomes.clear();

        a.onEvent(FILLS, fill("f1", 99, 1_100L));            // same id, different quantity

        assertThat(a.outcomes).extracting(EventOutcome::outcome)
                .containsExactly(PositionManagerActor.Outcomes.QUARANTINED);
    }

    // ------------------------------------------------------------------
    // Opting out, and never disturbing the run
    // ------------------------------------------------------------------

    @Test
    void withNoOutcomeTopicNothingIsReportedAndNothingBreaks() {
        PositionManagerActor a = new PositionManagerActor("manager", new PositionManager());
        a.onEvent(FILLS, fill("f1", 10, 1_100L));

        assertThat(a.quarantinedCount()).as("the quarantine still happened").isOne();
        assertThat(a.outcomeFailureCount()).isZero();
    }

    @Test
    void aReportThatCannotBePublishedIsCountedAndTheBookingStands() {
        // The one publication failure that is swallowed rather than retained: a position point
        // that misses a subscriber is a gap in the books, while a report that misses one is a gap
        // in the commentary -- and retaining those would have a failing bus build an ever-growing
        // queue of reports about its own failure, each of which would fail.
        Reporting a = new Reporting() {
            @Override protected void emitOutcome(EventOutcome outcome) {
                throw new IllegalStateException("no subscriber");
            }
        };
        // Held first, then released, so two reports are attempted and both throw -- while the
        // booking they describe goes through.
        a.onEvent(FILLS, fill("f1", 10, 1_100L));
        a.onEvent(INSTRUMENTS, clInstrument(9_000L));

        assertThat(a.outcomeFailureCount()).as("QUARANTINED and RELEASED both failed to report")
                .isEqualTo(2);
        // The booking, asserted where it actually lives. Not appliedCount(): that counts events
        // applied on first offer, and this one was applied on release, which the counter does not
        // see. A separate question from this test, and left alone by it.
        assertThat(a.manager().trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("the booking is unaffected")
                .isEqualByComparingTo(new BigDecimal("10"));
        assertThat(a.manager().stateOf("f1")).contains(EventState.PUBLISHED);
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    /** Captures published outcomes and positions, and the order they went out in. */
    private static class Reporting extends PositionManagerActor {
        final List<EventOutcome> outcomes = new ArrayList<>();
        final List<String> order = new ArrayList<>();

        Reporting() { this("manager"); }

        Reporting(String name) {
            super(name, new PositionManager(), POSITIONS, OUTCOMES);
        }

        @Override protected void emitOutcome(EventOutcome outcome) {
            outcomes.add(outcome);
            order.add("outcome:" + outcome.outcome());
        }

        @Override protected void emitState(PositionState state) {
            order.add("position:" + state.signedPosition());
        }
    }

    /** Refuses positions, so the publication paths can be exercised. */
    private static final class Failing extends Reporting {
        boolean failing = true;
        boolean failOnlyPositions;

        @Override protected void emitState(PositionState state) {
            if (failing || failOnlyPositions) {
                throw new IllegalStateException("subscriber unavailable");
            }
            super.emitState(state);
        }
    }

    private static Instrument clInstrument(long at) {
        return TestInstruments.of("CL", at, "FUT", "USD", BigDecimal.ONE, 0,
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
