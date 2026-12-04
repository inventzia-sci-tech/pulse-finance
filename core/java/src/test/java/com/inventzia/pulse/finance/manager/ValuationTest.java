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
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Quote-driven valuation: a mark changes what a position is worth, never what it cost.
 *
 * <p>The property under test throughout is the division the type is built around. Booked facts are
 * committed by the kernel and always present; the mark and everything derived from it are absent
 * unless there is a mark, with {@code valuationStatus} saying which. The legacy type could not
 * express that at all, since {@code Money} had no absent state and the code used {@code NaN}.
 */
class ValuationTest {

    private static final AccountingIdentity CL_ALPHA =
            new AccountingIdentity("alpha", "book1", "CL");

    private static Instrument cl() {
        return TestInstruments.of("CL", 1_000L, "FUT", "USD", new BigDecimal("1000"), 0,
                              2, "NYMEX", null, "Energy", "Crude", "WTI");
    }

    private static Execution fill(String eventId, long qty, String price) {
        return new Execution(CL_ALPHA.key(), 1_100L, eventId, "CL", "alpha", "book1", "ibkr",
                             "BUY", qty, new BigDecimal(price), "USD", "v-" + eventId,
                             null, null, null, null, null, null, null, null, null);
    }

    private static Quote quote(long time, String bid, String ask) {
        return new Quote("CL", time, "feed", "USD",
                         bid == null ? null : new BigDecimal(bid),
                         ask == null ? null : new BigDecimal(ask),
                         10L, 10L, "NYMEX");
    }

    private static PositionManager managerWithPosition() {
        PositionManager m = new PositionManager();
        m.accept(cl());
        m.accept(fill("ev-1", 10, "50"));
        return m;
    }

    // ------------------------------------------------------------------
    // The mark itself
    // ------------------------------------------------------------------

    @Test
    void theMarkIsTheMidAndIsExact() {
        assertThat(Mark.from(quote(1L, "68.47", "68.48")).orElseThrow().price())
                .as("no rounding mode is needed, because 2 divides 10")
                .isEqualByComparingTo(new BigDecimal("68.475"));
        assertThat(Mark.from(quote(1L, "123456789.12", "123456789.13")).orElseThrow().price())
                .isEqualByComparingTo(new BigDecimal("123456789.125"));
    }

    @Test
    void aNegativeMidIsPermitted() {
        // Negative settlement prices are real, and the kernel's requireFinitePrice deliberately
        // checks presence without checking positivity. The original had a static
        // AcceptNegativeQuotes flag defaulting to false.
        assertThat(Mark.from(quote(1L, "-5.0", "-4.99")).orElseThrow().price())
                .isEqualByComparingTo(new BigDecimal("-4.995"));
    }

    @Test
    void aOneSidedMarketYieldsNoMark() {
        // Marking at whichever side happens to be present would change policy with liquidity.
        assertThat(Mark.from(quote(1L, "68.47", null))).isEmpty();
        assertThat(Mark.from(quote(1L, null, "68.48"))).isEmpty();
        assertThat(Mark.from(quote(1L, null, null))).isEmpty();
    }

    // ------------------------------------------------------------------
    // Accepting a quote
    // ------------------------------------------------------------------

    @Test
    void aQuoteMarksTheInstrumentWithoutTouchingAnyTracker() {
        // "A quote changes valuation, not booked cost", as a measured property rather than a note.
        PositionManager m = managerWithPosition();
        var before = m.trackerFor(CL_ALPHA).orElseThrow().snapshot();

        assertThat(m.accept(quote(1_200L, "60", "62")).wasAccepted()).isTrue();

        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().snapshot())
                .as("every booked figure is untouched")
                .isEqualTo(before);
        assertThat(m.markFor("CL").orElseThrow().price()).isEqualByComparingTo(new BigDecimal("61"));
    }

    @Test
    void aQuoteCannotBeExpressedAsABooking() {
        // Structural, not conventional: an applied IngestionResult must carry a PositionUpdate, so
        // a quote path cannot even construct one, and nothing books except book().
        assertThatThrownBy(() -> new IngestionResult(IngestionResult.Kind.APPLIED, "", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must carry a position update");
    }

    @Test
    void aQuoteForAnUnknownInstrumentIsRejectedNotRetained() {
        // Unlike a fill: a quote has no event id and is superseded by the next one, so dropping a
        // malformed observation loses something that will be replaced in moments.
        PositionManager m = new PositionManager();
        MarkResult r = m.accept(quote(1L, "60", "62"));

        assertThat(r.kind()).isEqualTo(MarkResult.Kind.REJECTED);
        assertThat(r.detail()).contains("no description published");
        assertThat(m.quarantine().size()).as("not held").isZero();
        assertThat(m.markFor("CL")).isEmpty();
    }

    @Test
    void aQuoteInTheWrongCurrencyCannotBecomeAMark() {
        PositionManager m = managerWithPosition();
        Quote eur = new Quote("CL", 1_200L, "feed", "EUR", new BigDecimal("60"),
                              new BigDecimal("62"), null, null, null);

        assertThat(m.accept(eur).kind()).isEqualTo(MarkResult.Kind.REJECTED);
        assertThat(m.markFor("CL")).isEmpty();
    }

    @Test
    void aStaleQuoteCannotDisplaceANewerMark() {
        // The same rule as a stale instrument description: an older observation must not silently
        // revalue everything priced since.
        PositionManager m = managerWithPosition();
        m.accept(quote(2_000L, "60", "62"));

        assertThat(m.accept(quote(1_000L, "10", "12")).kind())
                .isEqualTo(MarkResult.Kind.SUPERSEDED);
        assertThat(m.markFor("CL").orElseThrow().price()).isEqualByComparingTo(new BigDecimal("61"));
        assertThat(m.markFor("CL").orElseThrow().markTime()).isEqualTo(2_000L);
    }

    // ------------------------------------------------------------------
    // The published state
    // ------------------------------------------------------------------

    @Test
    void anUnmarkedPositionReportsItsBookedFactsAndNoValuation() {
        PositionManager m = managerWithPosition();
        PositionState s = m.positionStateFor(CL_ALPHA, "ID_TRD", 1_100L, 1_100L).orElseThrow();

        // Booked: present.
        assertThat(s.accountingKey()).isEqualTo(CL_ALPHA.key());
        assertThat(s.strategyId()).isEqualTo("alpha");
        assertThat(s.currency()).isEqualTo("USD");
        assertThat(s.signedPosition()).isEqualTo(10L);
        assertThat(s.signedNotional()).isEqualByComparingTo(new BigDecimal("500"));
        assertThat(s.positionVwap()).isEqualByComparingTo(new BigDecimal("50"));
        assertThat(s.cash()).isEqualByComparingTo(new BigDecimal("-500000"));
        assertThat(s.cumulativeRealizedPnl()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(s.cumulativeFees()).isEqualByComparingTo(BigDecimal.ZERO);

        // Valuation: absent, and said so rather than reported as zero.
        assertThat(s.valuationStatus()).isEqualTo("NO_QUOTE");
        assertThat(s.markPrice()).isNull();
        assertThat(s.markTime()).isNull();
        assertThat(s.bidPrice()).isNull();
        assertThat(s.unrealizedPnl()).as("unavailable is not zero").isNull();
        assertThat(s.cumulativeGrossPnl()).isNull();
        assertThat(s.cumulativeNetPnl()).isNull();
    }

    @Test
    void aMarkedPositionReportsItsValuationExactly() {
        PositionManager m = managerWithPosition();
        m.accept(quote(1_200L, "60", "62"));
        PositionState s = m.positionStateFor(CL_ALPHA, "ID_MARK", 1_200L, 1_200L).orElseThrow();

        assertThat(s.valuationStatus()).isEqualTo("AVAILABLE");
        assertThat(s.markPrice()).isEqualByComparingTo(new BigDecimal("61"));
        assertThat(s.markTime()).isEqualTo(1_200L);
        assertThat(s.bidPrice()).isEqualByComparingTo(new BigDecimal("60"));
        assertThat(s.askPrice()).isEqualByComparingTo(new BigDecimal("62"));

        // 10 long at 50, marked at 61, multiplier 1000: (10*61 - 500) * 1000 = 110,000.
        assertThat(s.unrealizedPnl()).isEqualByComparingTo(new BigDecimal("110000"));
        assertThat(s.cumulativeGrossPnl()).isEqualByComparingTo(new BigDecimal("110000"));
        assertThat(s.cumulativeNetPnl()).isEqualByComparingTo(new BigDecimal("110000"));
    }

    @Test
    void feesSeparateGrossFromNet() {
        // The legacy cumulPnl never deducted fees, which is why gross keeps that name and net is
        // new. With a fee booked the two must differ by exactly it.
        PositionManager m = managerWithPosition();
        m.accept(new com.inventzia.pulse.finance.schemas.orderflow.Cost(
                CL_ALPHA.key(), 1_150L, "fee-1", "CL", "alpha", "book1", "ibkr",
                new BigDecimal("250"), "USD", "clearing", null, null, null));
        m.accept(quote(1_200L, "60", "62"));

        PositionState s = m.positionStateFor(CL_ALPHA, "ID_MARK", 1_200L, 1_200L).orElseThrow();
        assertThat(s.cumulativeFees()).isEqualByComparingTo(new BigDecimal("250"));
        assertThat(s.cumulativeGrossPnl()).isEqualByComparingTo(new BigDecimal("110000"));
        assertThat(s.cumulativeNetPnl()).isEqualByComparingTo(new BigDecimal("109750"));
        assertThat(s.cumulativeGrossPnl().subtract(s.cumulativeNetPnl()))
                .isEqualByComparingTo(s.cumulativeFees());
    }

    @Test
    void aFlatPositionPublishesZeroVwapAndStillValues() {
        PositionManager m = managerWithPosition();
        m.accept(new Execution(CL_ALPHA.key(), 1_300L, "ev-2", "CL", "alpha", "book1", "ibkr",
                               "SELL", 10L, new BigDecimal("55"), "USD", "v-2",
                               null, null, null, null, null, null, null, null, null));
        m.accept(quote(1_400L, "60", "62"));

        PositionState s = m.positionStateFor(CL_ALPHA, "ID_MARK", 1_400L, 1_400L).orElseThrow();
        assertThat(s.signedPosition()).isZero();
        assertThat(s.positionVwap()).as("no average price exists when flat").isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(s.unrealizedPnl()).as("flat, so the mark moves nothing")
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(s.cumulativeRealizedPnl()).isEqualByComparingTo(new BigDecimal("50000"));
    }

    @Test
    void oneMarkValuesEveryStrategyHoldingTheInstrument() {
        // Why Quote keys on the instrument while PositionState keys on the accounting identity.
        PositionManager m = managerWithPosition();
        AccountingIdentity beta = new AccountingIdentity("beta", "book1", "CL");
        m.accept(new Execution(beta.key(), 1_100L, "ev-b", "CL", "beta", "book1", "ibkr",
                               "SELL", 4L, new BigDecimal("50"), "USD", "v-b",
                               null, null, null, null, null, null, null, null, null));
        m.accept(quote(1_200L, "60", "62"));

        assertThat(m.identitiesHolding("CL")).containsExactly(CL_ALPHA, beta);
        assertThat(m.positionStateFor(CL_ALPHA, "ID_MARK", 1_200L, 1_200L).orElseThrow().unrealizedPnl())
                .isEqualByComparingTo(new BigDecimal("110000"));
        assertThat(m.positionStateFor(beta, "ID_MARK", 1_200L, 1_200L).orElseThrow().unrealizedPnl())
                .as("short 4 at 50 marked at 61: (-4*61 + 200) * 1000")
                .isEqualByComparingTo(new BigDecimal("-44000"));
    }

    @Test
    void anUnbookedIdentityHasNoState() {
        assertThat(new PositionManager()
                .positionStateFor(CL_ALPHA, "ID_TRD", 1L, 1L)).isEmpty();
    }
}
