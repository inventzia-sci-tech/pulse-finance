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

import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Booking real events into trackers, and what happens when an event cannot be booked.
 *
 * <p>The behaviour worth pinning is mostly about refusal. Everything here that goes wrong goes
 * wrong in a way that keeps the books internally consistent, so nothing downstream would notice:
 * a fill booked in the wrong currency, a fill credited to another strategy's tracker because its
 * routing key disagreed with its own fields, a redelivered fill counted twice. Each of those is a
 * test below, and each would be silent in production.
 */
class PositionManagerTest {

    private static final AccountingIdentity CL_ALPHA =
            new AccountingIdentity("alpha", "book1", "CL");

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

    private static PositionManager managerWithCl() {
        PositionManager m = new PositionManager();
        m.accept(clInstrument());
        return m;
    }

    // ------------------------------------------------------------------
    // Booking
    // ------------------------------------------------------------------

    @Test
    void aFillIsBookedIntoTheTrackerForItsIdentity() {
        PositionManager m = managerWithCl();

        assertThat(m.accept(fill("ev-1", "BUY", 10, "50")).wasApplied()).isTrue();

        PositionTracker t = m.trackerFor(CL_ALPHA).orElseThrow();
        assertThat(t.signedPosition()).isEqualByComparingTo(new BigDecimal("10"));
        // The multiplier came from the instrument description, which is the whole point of the
        // catalog: cash moves by quantity x price x 1000, not by quantity x price.
        assertThat(t.cash()).isEqualByComparingTo(new BigDecimal("-500000"));
        assertThat(m.quarantine().size()).isZero();
    }

    @Test
    void aCommissionOnTheFillIsBookedWithIt() {
        PositionManager m = managerWithCl();
        Execution withFee = new Execution(
                CL_ALPHA.key(), 1_100L, "ev-fee", "CL", "alpha", "book1", "ibkr",
                "BUY", 10L, new BigDecimal("50"), "USD", "v-1",
                null, null, null, null, new BigDecimal("12.50"), "TAKEN", null, null, null);

        assertThat(m.accept(withFee).wasApplied()).isTrue();
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().cumulativeFees())
                .isEqualByComparingTo(new BigDecimal("12.50"));
    }

    @Test
    void twoStrategiesOnOneInstrumentGetSeparateTrackers() {
        // Why the routing key is the identity triple rather than the instrument: Beacon routes
        // one-to-one per (topic, key), and the old system kept these apart only by encoding the
        // strategy in the topic name.
        PositionManager m = managerWithCl();
        AccountingIdentity beta = new AccountingIdentity("beta", "book1", "CL");

        m.accept(fill("ev-a", "BUY", 10, "50"));
        m.accept(new Execution(beta.key(), 1_100L, "ev-b", "CL", "beta", "book1", "ibkr",
                               "SELL", 4L, new BigDecimal("50"), "USD", "v-b",
                               null, null, null, null, null, null, null, null, null));

        assertThat(m.trackers()).hasSize(2);
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));
        assertThat(m.trackerFor(beta).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("-4"));
    }

    @Test
    void aRedeliveredFillIsCountedOnce() {
        PositionManager m = managerWithCl();
        assertThat(m.accept(fill("ev-1", "BUY", 10, "50")).kind())
                .isEqualTo(IngestionResult.Kind.APPLIED);
        assertThat(m.accept(fill("ev-1", "BUY", 10, "50")).kind())
                .as("reported, not silently dropped: a caller must be able to tell")
                .isEqualTo(IngestionResult.Kind.IGNORED_DUPLICATE);

        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));
    }

    // ------------------------------------------------------------------
    // Refusal
    // ------------------------------------------------------------------

    @Test
    void aFillForAnUnknownInstrumentIsHeldNotDropped() {
        PositionManager m = new PositionManager();          // no instrument published

        IngestionResult r = m.accept(fill("ev-1", "BUY", 10, "50"));
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("no description published").contains("CL");

        assertThat(m.trackers()).as("nothing was booked").isEmpty();
        assertThat(m.quarantine().size()).isOne();
        assertThat(m.quarantine().entries().get(0).payload()).isEqualTo(fill("ev-1", "BUY", 10, "50"));
    }

    @Test
    void aHeldFillBooksNormallyOnceItsInstrumentArrives() {
        // The lifecycle the quarantine exists for. Held is not applied, so no event id was
        // consumed and the fill needs no special handling when its blocker clears.
        PositionManager m = new PositionManager();
        Execution e = fill("ev-1", "BUY", 10, "50");
        m.accept(e);

        assertThat(m.quarantine().isHeld("ev-1")).isTrue();

        // The instrument arriving releases it, at that point in the sequence. Re-offering it
        // afterwards is simply a duplicate, which is the correct report.
        assertThat(m.accept(clInstrument()).appliedCount()).isOne();
        assertThat(m.accept(e).kind())
                .as("already applied when the instrument arrived")
                .isEqualTo(IngestionResult.Kind.IGNORED_DUPLICATE);
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));
    }

    @Test
    void aFillInTheWrongCurrencyIsHeld() {
        // The gap this class closes: applyTrade validates side, quantity, scale, price and event
        // id, and does not validate currency, so nothing below here would notice.
        PositionManager m = managerWithCl();
        Execution eur = new Execution(
                CL_ALPHA.key(), 1_100L, "ev-eur", "CL", "alpha", "book1", "ibkr",
                "BUY", 10L, new BigDecimal("50"), "EUR", "v-1",
                null, null, null, null, null, null, null, null, null);

        IngestionResult r = m.accept(eur);
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("EUR").contains("USD");
        assertThat(m.trackers()).isEmpty();
    }

    @Test
    void aFillQuotedInPenceIsHeldRatherThanReadAsPounds() {
        // The same trap the distribution currencies exposed, on the fill path: the comparison is
        // case-insensitive, so GBp would have matched a GBP instrument and the fill would have
        // been booked at a hundredth of its value. A mixed-case code matches nothing.
        PositionManager m = new PositionManager();
        m.accept(TestInstruments.of("VOD", 1_000L, "STK", "GBP", BigDecimal.ONE, 0,
                                2, "LSE", null, "Telecom", "Telecom", "Vodafone"));
        Execution pence = new Execution(
                new AccountingIdentity("alpha", "book1", "VOD").key(), 1_100L, "ev-gbx", "VOD",
                "alpha", "book1", "ibkr", "BUY", 10L, new BigDecimal("7500"), "GBp", "v-1",
                null, null, null, null, null, null, null, null, null);

        IngestionResult r = m.accept(pence);
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("GBp").contains("GBP");
        assertThat(m.trackers()).as("nothing booked at a hundredth of its value").isEmpty();
    }

    @Test
    void aFillInLowerCaseIsStillTheSameCurrency() {
        // Distinguished from the case above on purpose: lower case is a formatting slip with one
        // reading, and refusing it would quarantine good fills for nothing.
        PositionManager m = managerWithCl();
        Execution lower = new Execution(
                CL_ALPHA.key(), 1_100L, "ev-1", "CL", "alpha", "book1", "ibkr",
                "BUY", 10L, new BigDecimal("50"), "usd", "v-1",
                null, null, null, null, null, null, null, null, null);

        assertThat(m.accept(lower).wasApplied()).isTrue();
    }

    @Test
    void anUnknownSideCodeIsHeld() {
        PositionManager m = managerWithCl();
        Execution odd = fill("ev-1", "SELLSHORT", 10, "50");

        IngestionResult r = m.accept(odd);
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("SELLSHORT").contains("BUY");
        assertThat(m.trackers()).isEmpty();
    }

    @Test
    void sideCodeMatchingIsCaseAndSpaceTolerant() {
        // An adapter mapping a venue's lowercase or padded code should not fill the quarantine.
        PositionManager m = managerWithCl();
        assertThat(m.accept(fill("ev-1", " buy ", 10, "50")).wasApplied()).isTrue();
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));
    }

    @Test
    void aRoutingKeyDisagreeingWithItsOwnFieldsIsHeld() {
        // The redundancy is only worth carrying while it is checked. Booking this would credit
        // beta's tracker from alpha's fill, and both positions would then be wrong while each
        // stayed internally consistent.
        PositionManager m = managerWithCl();
        Execution mismatched = new Execution(
                "beta|book1|CL", 1_100L, "ev-1", "CL", "alpha", "book1", "ibkr",
                "BUY", 10L, new BigDecimal("50"), "USD", "v-1",
                null, null, null, null, null, null, null, null, null);

        IngestionResult r = m.accept(mismatched);
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("beta|book1|CL").contains("alpha|book1|CL");
        assertThat(m.trackers()).isEmpty();
    }

    @Test
    void aRebateCarriedOnAFillIsHeld() {
        PositionManager m = managerWithCl();
        Execution rebate = new Execution(
                CL_ALPHA.key(), 1_100L, "ev-1", "CL", "alpha", "book1", "ibkr",
                "BUY", 10L, new BigDecimal("50"), "USD", "v-1",
                null, null, null, null, new BigDecimal("-1.25"), "PROVIDED", null, null, null);

        IngestionResult r = m.accept(rebate);
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("rebate");
        assertThat(m.trackers()).as("the whole fill is held, not booked without its rebate").isEmpty();
    }

    @Test
    void aNonPositiveQuantityIsHeld() {
        PositionManager m = managerWithCl();
        assertThat(m.accept(fill("ev-1", "BUY", 0, "50")).kind())
                .isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(m.accept(fill("ev-2", "BUY", -5, "50")).detail())
                .contains("direction belongs in the side field");
    }

    @Test
    void aQuarantinedEventConsumesNoEventId() {
        // The property that makes the quarantine safe: held is not applied, so a corrected or
        // unblocked retry is not swallowed as a duplicate.
        PositionManager m = new PositionManager();
        m.accept(fill("ev-1", "BUY", 10, "50"));
        assertThat(m.quarantine().isHeld("ev-1")).isTrue();

        // Released when its instrument arrives, which is only possible because being held
        // consumed no event id.
        assertThat(m.accept(clInstrument()).appliedCount()).isOne();
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));
    }

    // ------------------------------------------------------------------
    // Costs
    // ------------------------------------------------------------------

    @Test
    void aChargeIsBookedAgainstTheSameTrackerAsTheFill() {
        PositionManager m = managerWithCl();
        m.accept(fill("ev-1", "BUY", 10, "50"));

        Cost c = new Cost(CL_ALPHA.key(), 1_200L, "fee-1", "CL", "alpha", "book1", "ibkr",
                          new BigDecimal("3.75"), "USD", "exchange clearing fee", null, null, null);
        assertThat(m.accept(c).wasApplied()).isTrue();

        PositionTracker t = m.trackerFor(CL_ALPHA).orElseThrow();
        assertThat(t.cumulativeFees()).isEqualByComparingTo(new BigDecimal("3.75"));
        assertThat(m.trackers()).as("one tracker, not one per event kind").hasSize(1);
    }

    @Test
    void aNonPositiveChargeIsHeldWithItsExplanationQuoted() {
        PositionManager m = managerWithCl();
        Cost rebate = new Cost(CL_ALPHA.key(), 1_200L, "fee-1", "CL", "alpha", "book1", "ibkr",
                               new BigDecimal("-2"), "USD", "maker rebate", null, null, null);

        IngestionResult r = m.accept(rebate);
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("maker rebate").contains("not yet bookable");
    }

    // ------------------------------------------------------------------
    // Voids
    // ------------------------------------------------------------------

    @Test
    void aVoidReplaysThePositionWithoutTheEventAndKeepsIt() {
        // D7. The fill is not reversed by an opposite trade: the position is rebuilt without it,
        // and the original stays in the ledger, voided, with its payload.
        PositionManager m = managerWithCl();
        m.accept(fill("ev-1", "BUY", 10, "50"));

        EventVoid v = new EventVoid(CL_ALPHA.key(), 1_300L, "void-1", "CL", "alpha", "book1",
                                    "ibkr", "ev-1", Execution.TYPE_ID, "venue-ev-1", null,
                                    "busted by exchange");
        IngestionResult r = m.accept(v);

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.APPLIED);
        assertThat(r.update().positionPoint()).isEqualTo("COR-TRD");
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition()).isZero();
        assertThat(m.stateOf("ev-1")).contains(EventState.VOIDED);
        assertThat(m.ledger().payloadOf("ev-1")).as("retained, not deleted").isPresent();
    }

    @Test
    void aVoidForAnEventNeverReceivedIsHeldAsAReconciliationItem() {
        PositionManager m = managerWithCl();
        EventVoid correction = new EventVoid(CL_ALPHA.key(), 1_300L, "void-2", "CL", "alpha",
                                             "book1", "ibkr", "ev-1", Execution.TYPE_ID, null,
                                             "ev-1-fixed", null);
        IngestionResult r = m.accept(correction);
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("never received").contains("reconciliation");
    }

    // ------------------------------------------------------------------
    // Reference data is held to a different standard
    // ------------------------------------------------------------------

    @Test
    void malformedReferenceDataThrowsRatherThanQuarantining() {
        // The deliberate asymmetry. A venue sending nonsense is operational reality; our own
        // reference data being wrong would make every position in that instrument wrong, so it
        // must not be absorbed quietly.
        PositionManager m = new PositionManager();
        Instrument bad = TestInstruments.of("CL", 1L, "FUT", "USD", BigDecimal.ZERO, 0,
                                        null, null, null, null, null, null);

        assertThatThrownBy(() -> m.accept(bad))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("multiplier must be strictly positive");
        assertThat(m.quarantine().size()).as("not quarantined: thrown").isZero();
    }

    // ------------------------------------------------------------------
    // Quarantine mechanics
    // ------------------------------------------------------------------

    @Test
    void aRedeliveredBlockedEventIsNotHeldTwice() {
        PositionManager m = new PositionManager();
        m.accept(fill("ev-1", "BUY", 10, "50"));
        m.accept(fill("ev-1", "BUY", 10, "50"));

        assertThat(m.quarantine().size())
                .as("holding it twice would make the quarantine's own count a lie")
                .isOne();
    }

    @Test
    void heldIsNotApplied() {
        PositionManager m = new PositionManager();
        m.accept(fill("ev-1", "BUY", 10, "50"));

        assertThat(m.quarantine().isHeld("ev-1")).isTrue();
        assertThat(m.trackerFor(CL_ALPHA)).as("no tracker was even created").isEmpty();
    }

    @Test
    void aHeldEntryCarriesEnoughToTriageItWithoutTheFeed() {
        PositionManager m = new PositionManager();
        m.accept(fill("ev-1", "BUY", 10, "50"));

        Quarantine.Entry held = m.quarantine().entries().get(0);
        assertThat(held.eventId()).isEqualTo("ev-1");
        assertThat(held.typeId()).isEqualTo(Execution.TYPE_ID);
        assertThat(held.sourceId()).as("an external id means nothing without its scope")
                .isEqualTo("ibkr");
        assertThat(held.eventTime()).isEqualTo(1_100L);
        assertThat(held.reason()).isNotBlank();
    }
}
