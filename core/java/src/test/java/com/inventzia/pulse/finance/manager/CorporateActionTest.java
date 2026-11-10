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
import com.inventzia.pulse.finance.position.InstrumentSpec;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.position.Side;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A split scales the quantity and preserves the cost basis, and nothing else is implemented yet.
 *
 * <p>The arithmetic claim worth pinning is that a split needs no rounding anywhere. That is a
 * consequence of D2's decision to hold signed notional rather than a per-unit VWAP: with the
 * notional held, the reported VWAP changes by exactly the inverse ratio and no figure is rounded.
 * Had the price been stored, every split would have needed a rounding policy.
 *
 * <p>The other tests are about the boundary of what is implemented. Each refusal names what it
 * waits for, so the scope is legible from the quarantine rather than only from a document.
 */
class CorporateActionTest {

    private static final AccountingIdentity EQ =
            new AccountingIdentity("alpha", "book1", "ACME");

    private static Instrument acme() {
        return new Instrument("ACME", 1_000L, "EQTY", "USD", BigDecimal.ONE, 0,
                              2, "NYSE", null, null, null, "Acme Corp");
    }

    private static Execution fill(String eventId, long qty, String price) {
        return new Execution(EQ.key(), 1_100L, eventId, "ACME", "alpha", "book1", "ibkr",
                             "BUY", qty, new BigDecimal(price), "USD", "v-" + eventId,
                             null, null, null, null, null, null, null, null, null);
    }

    private static CorpAction action(String eventId, long pre, long aft, long shareAddend,
                                     String cash, String supersedes, String explanation) {
        return new CorpAction(EQ.key(), 1_200L, eventId, "CA-1", supersedes, "ACME",
                              "alpha", "book1", "ibkr", explanation,
                              pre, aft, shareAddend, new BigDecimal(cash));
    }

    private static CorpAction split(String eventId, long pre, long aft) {
        return action(eventId, pre, aft, 0L, "0", null, aft + "-for-" + pre + " split");
    }

    private static PositionManager managerWithPosition(long qty, String price) {
        PositionManager m = new PositionManager();
        m.accept(acme());
        m.accept(fill("ev-1", qty, price));
        return m;
    }

    // ------------------------------------------------------------------
    // The kernel's arithmetic
    // ------------------------------------------------------------------

    @Test
    void aSplitScalesQuantityAndPreservesCostBasisWithoutRounding() {
        // 100 at 12.34, two-for-one: 200 held, the notional unchanged at 1234, so the reported
        // VWAP is exactly 6.17. No figure is rounded anywhere, which is the point.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal("100"), new BigDecimal("12.34"), "ev-1");

        assertThat(t.applySplit(1, 2, "ca-1")).isTrue();

        assertThat(t.signedPosition()).isEqualByComparingTo(new BigDecimal("200"));
        assertThat(t.signedNotional()).as("cost basis preserved")
                .isEqualByComparingTo(new BigDecimal("1234"));
        assertThat(t.vwap().orElseThrow()).isEqualByComparingTo(new BigDecimal("6.17"));
        assertThat(t.cash()).isEqualByComparingTo(new BigDecimal("-1234"));
        assertThat(t.grossRealizedPnl()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aSplitLeavesTheReconciliationIdentityUntouched() {
        // Not because nothing is checked, but because nothing was earned or spent: the residual is
        // evaluated at a mark of zero, where position does not appear at all.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal("100"), new BigDecimal("12.34"), "ev-1");
        t.applyFee(new BigDecimal("3"), "fee-1");
        t.applySplit(1, 2, "ca-1");

        for (String mark : new String[]{"0", "6.17", "7", "-1"}) {
            assertThat(t.reconciliationDiscrepancy(new BigDecimal(mark)))
                    .as("residual at mark %s", mark)
                    .isEqualByComparingTo(BigDecimal.ZERO);
        }
    }

    @Test
    void aReverseSplitWorksTheSameWay() {
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal("300"), new BigDecimal("2"), "ev-1");

        assertThat(t.applySplit(3, 1, "ca-1")).isTrue();
        assertThat(t.signedPosition()).isEqualByComparingTo(new BigDecimal("100"));
        assertThat(t.signedNotional()).isEqualByComparingTo(new BigDecimal("600"));
        assertThat(t.vwap().orElseThrow()).isEqualByComparingTo(new BigDecimal("6"));
    }

    @Test
    void aSplitAppliesToAShortPositionToo() {
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.SELL, new BigDecimal("50"), new BigDecimal("10"), "ev-1");

        t.applySplit(1, 2, "ca-1");
        assertThat(t.signedPosition()).isEqualByComparingTo(new BigDecimal("-100"));
        assertThat(t.signedNotional()).isEqualByComparingTo(new BigDecimal("-500"));
    }

    @Test
    void aFractionalResultIsRefusedRatherThanTruncated() {
        // Three-for-two of five units is seven and a half. Real venues settle that in cash, which
        // this kernel has no input for. The legacy code truncated with a (long) cast, destroying
        // value silently.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal("5"), new BigDecimal("10"), "ev-1");

        assertThatThrownBy(() -> t.applySplit(2, 3, "ca-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fractional position")
                .hasMessageContaining("cash-in-lieu");

        assertThat(t.signedPosition()).as("nothing changed").isEqualByComparingTo(new BigDecimal("5"));
        assertThat(t.hasApplied("ca-1")).as("and the event id is unclaimed").isFalse();
    }

    @Test
    void aNonPositiveRatioIsRefused() {
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        assertThatThrownBy(() -> t.applySplit(0, 2, "ca-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("strictly positive");
        assertThatThrownBy(() -> t.applySplit(2, -1, "ca-2"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aReplayedSplitIsAppliedOnce() {
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal("100"), new BigDecimal("1"), "ev-1");

        assertThat(t.applySplit(1, 2, "ca-1")).isTrue();
        assertThat(t.applySplit(1, 2, "ca-1")).as("reported, not applied again").isFalse();
        assertThat(t.signedPosition()).isEqualByComparingTo(new BigDecimal("200"));
    }

    @Test
    void aSplitThatWouldOverflowInt64IsRefused() {
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal(Long.MAX_VALUE), BigDecimal.ONE, "ev-1");

        assertThatThrownBy(() -> t.applySplit(1, 2, "ca-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("int64");
    }

    // ------------------------------------------------------------------
    // Through the manager
    // ------------------------------------------------------------------

    @Test
    void aSplitBooksThroughTheManagerAndAnnouncesACorporateActionPoint() {
        PositionManager m = managerWithPosition(100, "12.34");
        IngestionResult r = m.accept(split("ca-1", 1, 2));

        assertThat(r.wasApplied()).isTrue();
        assertThat(r.update().positionPoint()).as("the original's code for a corporate action")
                .isEqualTo("CACT");
        assertThat(m.trackerFor(EQ).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("200"));
        assertThat(m.stateOf("ca-1")).contains(EventState.BOOKED);
    }

    @Test
    void aFractionalSplitIsHeldRatherThanThrownThroughTheManager() {
        // External input never throws, it quarantines: the kernel's refusal is translated.
        PositionManager m = managerWithPosition(5, "10");
        IngestionResult r = m.accept(split("ca-1", 2, 3));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("the kernel refused this event").contains("fractional");
        assertThat(m.quarantine().isHeld("ca-1")).isTrue();
        assertThat(m.trackerFor(EQ).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("5"));
    }

    @Test
    void aSplitWithdrawsTheValuationUntilAPostSplitQuoteArrives() {
        // Measured before the fix: 100 units bought at 10 and marked at 10, then a two-for-one,
        // left 200 units still marked at the pre-split 10 and announced 1,000 of unrealized
        // profit as AVAILABLE. The mark is a price per unit and the unit had just changed.
        PositionManager m = managerWithPosition(100, "10");
        m.accept(new com.inventzia.pulse.finance.schemas.marketdata.Quote(
                "ACME", 1_150L, "feed", "USD", new BigDecimal("10"), new BigDecimal("10"),
                null, null, null));

        var before = m.positionStateFor(EQ, "ID_MARK", 1_150L).orElseThrow();
        assertThat(before.valuationStatus()).isEqualTo("AVAILABLE");
        assertThat(before.unrealizedPnl()).isEqualByComparingTo(BigDecimal.ZERO);

        assertThat(m.accept(split("ca-1", 1, 2)).wasApplied()).isTrue();

        var after = m.positionStateFor(EQ, "CACT", 1_200L).orElseThrow();
        assertThat(after.signedPosition()).isEqualTo(200L);
        assertThat(after.valuationStatus())
                .as("withdrawn: there is no exact adjusted mark to compute, and the inverse of a "
                    + "3-for-1 does not terminate")
                .isEqualTo("NO_QUOTE");
        assertThat(after.markPrice()).isNull();
        assertThat(after.unrealizedPnl()).as("not 1,000 of invented profit").isNull();
        assertThat(m.markFor("ACME")).isEmpty();

        // A post-split quote restores valuation, at the new unit.
        m.accept(new com.inventzia.pulse.finance.schemas.marketdata.Quote(
                "ACME", 1_300L, "feed", "USD", new BigDecimal("5"), new BigDecimal("5"),
                null, null, null));
        var revalued = m.positionStateFor(EQ, "ID_MARK", 1_300L).orElseThrow();
        assertThat(revalued.valuationStatus()).isEqualTo("AVAILABLE");
        assertThat(revalued.markPrice()).isEqualByComparingTo(new BigDecimal("5"));
        assertThat(revalued.unrealizedPnl())
                .as("200 at a mark of 5 against a cost basis of 1000: flat, as it should be")
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aRefusedSplitLeavesTheValuationAlone() {
        // Only an applied split withdraws the mark: a fractional one changes nothing at all.
        PositionManager m = managerWithPosition(5, "10");
        m.accept(new com.inventzia.pulse.finance.schemas.marketdata.Quote(
                "ACME", 1_150L, "feed", "USD", new BigDecimal("10"), new BigDecimal("10"),
                null, null, null));

        assertThat(m.accept(split("ca-1", 2, 3)).kind())
                .isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(m.markFor("ACME")).as("untouched").isPresent();
    }

    // ------------------------------------------------------------------
    // The boundary of what is implemented
    // ------------------------------------------------------------------

    @Test
    void aCashEffectIsHeldBecauseTheBookingPolicyIsNotSettled() {
        // A cash dividend is income, and the five-term identity has no income term. Held rather
        // than guessed: external cash flow would exclude it from performance, realised PnL would
        // call it trading profit.
        PositionManager m = managerWithPosition(100, "10");
        IngestionResult r = m.accept(
                action("ca-1", 1, 1, 0L, "250", null, "quarterly cash dividend"));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("income").contains("none for income");
        assertThat(r.detail()).contains("quarterly cash dividend");
        assertThat(m.trackerFor(EQ).orElseThrow().cash())
                .as("nothing booked").isEqualByComparingTo(new BigDecimal("-1000"));
    }

    @Test
    void aShareAddendIsHeldBecauseItNeedsItsOwnEntryPoint() {
        PositionManager m = managerWithPosition(7, "10");
        IngestionResult r = m.accept(action("ca-1", 1, 1, 5L, "0", null, "share dividend"));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("not a whole-unit ratio of anything");
        assertThat(m.trackerFor(EQ).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("7"));
    }

    @Test
    void aRevisionIsHeldBehindTheRecoveryMachinery() {
        // Undoing an applied action needs replay with exclusion. Applying the revision without
        // excluding what it replaces would apply both.
        PositionManager m = managerWithPosition(100, "10");
        m.accept(split("ca-1", 1, 2));

        IngestionResult r = m.accept(
                action("ca-2", 1, 3, 0L, "0", "ca-1", "corrected to 3-for-1"));
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("replay with exclusion").contains("ca-1");
        assertThat(m.trackerFor(EQ).orElseThrow().signedPosition())
                .as("still the original split's result")
                .isEqualByComparingTo(new BigDecimal("200"));
    }

    @Test
    void anActionWithEveryFactorNeutralIsHeldRatherThanBookedAsANoOp() {
        PositionManager m = managerWithPosition(100, "10");
        IngestionResult r = m.accept(action("ca-1", 1, 1, 0L, "0", null, "nothing happens"));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("every corrective factor is neutral")
                .contains("mapping error");
    }

    @Test
    void anActionOnAnUnheldInstrumentIsHeldNotDiscarded() {
        // A fill executed before the ex-date can still arrive, and whether a late fill is quoted
        // in pre- or post-split terms is the open interpretation question.
        PositionManager m = new PositionManager();
        m.accept(acme());
        IngestionResult r = m.accept(split("ca-1", 1, 2));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("no position is held").contains("ex-date");
        assertThat(m.trackers()).isEmpty();
    }

    @Test
    void theTwoIdentitiesAreSeparate() {
        // A revision carries a new event id and the same corporateActionId. If one id served both,
        // the revision would be discarded as an already-applied duplicate.
        CorpAction original = split("ca-1", 1, 2);
        CorpAction revision = action("ca-2", 1, 3, 0L, "0", "ca-1", "corrected");

        assertThat(original.eventId()).isNotEqualTo(revision.eventId());
        assertThat(original.corporateActionId()).isEqualTo(revision.corporateActionId());
        assertThat(revision.supersedesEventId()).isEqualTo(original.eventId());
        assertThat(original.supersedesEventId()).as("an original supersedes nothing").isNull();
    }
}
