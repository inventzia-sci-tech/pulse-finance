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
import com.inventzia.pulse.finance.reference.TestInstruments;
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
        return TestInstruments.of("ACME", 1_000L, "STK", "USD", BigDecimal.ONE, 0,
                              2, "NYSE", null, null, null, "Acme Corp");
    }

    private static Execution fill(String eventId, long qty, String price) {
        return new Execution(EQ.key(), 1_100L, eventId, "ACME", "alpha", "book1", "ibkr",
                             "BUY", qty, new BigDecimal(price), "USD", "v-" + eventId,
                             null, null, null, null, null, null, null, null, null);
    }

    private static CorpAction action(String eventId, long pre, long aft, long shareAddend,
                                     String cash, String supersedes, String explanation) {
        // A cash-only convenience: gross equals net, with nothing withheld.
        return distribution(eventId, pre, aft, shareAddend, cash, "0", cash, supersedes,
                            explanation);
    }

    /** Full control over the three amounts, including a deliberately inconsistent set. */
    private static CorpAction distribution(String eventId, long pre, long aft, long shareAddend,
                                           String gross, String withholding, String net,
                                           String supersedes, String explanation) {
        boolean cash = !net.equals("0") || !gross.equals("0") || !withholding.equals("0");
        String ccy = cash ? "USD" : null;
        return new CorpAction(EQ.key(), 1_200L, eventId, "CA-1", supersedes, "ACME",
                              "alpha", "book1", "ibkr", explanation,
                              pre, aft, shareAddend, new BigDecimal(net),
                              ccy, ccy, ccy,
                              new BigDecimal(gross), new BigDecimal(withholding));
    }

    /** A paid distribution with each of the three cash currencies stated independently. */
    private static CorpAction denominated(String grossCcy, String withholdingCcy, String netCcy) {
        return new CorpAction(EQ.key(), 1_200L, "ca-1", "CA-1", null, "ACME",
                              "alpha", "book1", "ibkr", "dividend",
                              1L, 1L, 0L, new BigDecimal("85"),
                              grossCcy, withholdingCcy, netCcy,
                              new BigDecimal("100"), new BigDecimal("15"));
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

        var before = m.positionStateFor(EQ, "ID_MARK", 1_150L, 1_150L).orElseThrow();
        assertThat(before.valuationStatus()).isEqualTo("AVAILABLE");
        assertThat(before.unrealizedPnl()).isEqualByComparingTo(BigDecimal.ZERO);

        assertThat(m.accept(split("ca-1", 1, 2)).wasApplied()).isTrue();

        var after = m.positionStateFor(EQ, "CACT", 1_200L, 1_200L).orElseThrow();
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
        var revalued = m.positionStateFor(EQ, "ID_MARK", 1_300L, 1_300L).orElseThrow();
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

    @Test
    void aForeignCurrencyDistributionIsHeldRatherThanConverted() {
        // Without a payment currency on the message this rule was unenforceable: the manager could
        // read the instrument's settlement currency and had nothing to compare it with.
        PositionManager m = managerWithPosition(100, "10");
        IngestionResult r = m.accept(denominated("EUR", "EUR", "EUR"));
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("paid in EUR").contains("settles in USD")
                .contains("ADR");
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeIncome())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void eachOfTheThreeCashCurrenciesIsRequiredByName() {
        // Named individually so the quarantine receipt says which field the adapter forgot,
        // rather than that something about the denomination was wrong.
        assertThat(managerWithPosition(100, "10").accept(denominated(null, "USD", "USD")).detail())
                .contains("no grossIncomeCurrency")
                .contains("assume a denomination the message never stated");
        assertThat(managerWithPosition(100, "10").accept(denominated("USD", null, "USD")).detail())
                .contains("no withholdingCurrency");
        assertThat(managerWithPosition(100, "10").accept(denominated("USD", "USD", null)).detail())
                .contains("no cashCurrency");
    }

    @Test
    void zeroWithholdingStillNeedsItsCurrency() {
        // Otherwise a forgotten field and a genuine absence of tax are the same message.
        PositionManager m = managerWithPosition(100, "10");
        CorpAction untaxed = new CorpAction(EQ.key(), 1_200L, "ca-1", "CA-1", null, "ACME",
                                            "alpha", "book1", "ibkr", "untaxed dividend",
                                            1L, 1L, 0L, new BigDecimal("100"),
                                            "USD", null, "USD",
                                            new BigDecimal("100"), BigDecimal.ZERO);
        assertThat(m.accept(untaxed).detail()).contains("no withholdingCurrency");
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeIncome())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void theMinorUnitConventionIsRefusedRatherThanEquatedWithItsMajorUnit() {
        // 100 GBP gross less 15 GBp withheld is not 85 of anything, and every comparison here is
        // case-insensitive, so GBp would have passed as GBP: a hundredfold error reading as a
        // match. Well-formedness is therefore checked before any comparison.
        PositionManager m = managerWithPosition(100, "10");
        IngestionResult r = m.accept(denominated("GBP", "GBp", "GBP"));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("withholdingCurrency 'GBp'")
                .contains("three letters, all of one case")
                .contains("hundredfold");
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeIncome())
                .as("quarantined before any mutation")
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void amountsDenominatedDifferentlyAreQuarantinedBeforeTheyAreCompared() {
        // The figures agree arithmetically and disagree in meaning, so the subtraction check
        // would have passed them. The currency disagreement is checked first.
        PositionManager m = managerWithPosition(100, "10");
        IngestionResult r = m.accept(denominated("USD", "EUR", "USD"));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("gross in USD").contains("withholding in EUR")
                .contains("one denomination");
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeIncome())
                .as("quarantined before any mutation")
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeWithholding())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aNetAmountDenominatedApartFromTheIncomeIsQuarantined() {
        PositionManager m = managerWithPosition(100, "10");
        assertThat(m.accept(denominated("USD", "USD", "EUR")).detail())
                .contains("net in EUR").contains("one denomination");
    }

    @Test
    void aSplitNeedsNoCashCurrencyBecauseItMovesNoMoney() {
        PositionManager m = managerWithPosition(100, "10");
        assertThat(m.accept(split("ca-1", 1, 2)).wasApplied())
                .as("forcing a currency onto a split would be inventing a fact")
                .isTrue();
    }

    @Test
    void anOldPayloadWithoutTheAmountFieldsIsTreatedAsZero() {
        // Both amount fields postdate the first version of this type, so a payload written before
        // them has neither, and zero is the true value there. That is what lets an old split
        // record replay rather than read as corruption.
        PositionManager m = managerWithPosition(100, "10");
        CorpAction oldFormat = new CorpAction(EQ.key(), 1_200L, "ca-1", "CA-1", null, "ACME",
                                              "alpha", "book1", "ibkr", "2-for-1 split",
                                              1L, 2L, 0L, BigDecimal.ZERO,
                                              null, null, null, null, null);

        assertThat(m.accept(oldFormat).wasApplied()).isTrue();
        assertThat(m.trackerFor(EQ).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("200"));
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeIncome())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aVersionOneCashPayloadIsRefusedAsADeclaredBreakNotAForgottenField() {
        // The receipt must not blame the publisher for fields that did not exist when the payload
        // was written, and must not imply a migration is coming: a net cannot be split into
        // income and tax without guessing, and the two are booked to different terms.
        PositionManager m = managerWithPosition(100, "10");
        CorpAction v1 = new CorpAction(EQ.key(), 1_200L, "ca-1", "CA-1", null, "ACME",
                                       "alpha", "book1", "ibkr", "dividend, old format",
                                       1L, 1L, 0L, new BigDecimal("85"),
                                       null, null, null, null, null);

        IngestionResult r = m.accept(v1);
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail())
                .contains("version-one corporate-action payload")
                .contains("declared compatibility break")
                .contains("Republish this action in the current format");
        assertThat(r.detail()).as("not the forgotten-field message")
                .doesNotContain("never stated");
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeIncome())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aCurrentMessageMissingOneCurrencyIsStillToldWhichFieldItForgot() {
        // The declared break must not swallow ordinary publisher errors: a message carrying the
        // amounts and two of three currencies is current, and gets the field-naming receipt.
        PositionManager m = managerWithPosition(100, "10");
        assertThat(m.accept(denominated("USD", "USD", null)).detail())
                .contains("no cashCurrency")
                .doesNotContain("version-one");
    }

    @Test
    void anOldPayloadStillCannotSmuggleAnUnexplainedNetAmount() {
        // Absence meaning zero must not become a hole: a non-zero net with absent gross and
        // withholding fails the equality check rather than booking cash from nowhere.
        PositionManager m = managerWithPosition(100, "10");
        CorpAction suspicious = new CorpAction(EQ.key(), 1_200L, "ca-1", "CA-1", null, "ACME",
                                               "alpha", "book1", "ibkr", "cash from nowhere",
                                               1L, 1L, 0L, new BigDecimal("500"),
                                               "USD", "USD", "USD", null, null);

        assertThat(m.accept(suspicious).kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeIncome())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aPreSplitQuoteCannotReinstateTheOldValuationAfterASplit() {
        // Withdrawing the mark took the markTime with it, and the staleness rule reads that, so
        // replaying the exact pre-split quote was accepted and reinstated the pre-split price.
        PositionManager m = managerWithPosition(100, "10");
        var preSplit = new com.inventzia.pulse.finance.schemas.marketdata.Quote(
                "ACME", 1_150L, "feed", "USD", new BigDecimal("10"), new BigDecimal("10"),
                null, null, null);
        m.accept(preSplit);
        m.accept(split("ca-1", 1, 2));
        assertThat(m.markFor("ACME")).isEmpty();

        MarkResult r = m.accept(preSplit);
        assertThat(r.kind()).isEqualTo(MarkResult.Kind.REJECTED);
        assertThat(r.detail()).contains("changed this instrument's units")
                .contains("proxy for post-split pricing");
        assertThat(m.markFor("ACME")).as("not reinstated").isEmpty();
        assertThat(m.valuationFloorFor("ACME")).contains(1_200L);
    }

    @Test
    void aPostSplitQuoteIsEligibleAgain() {
        PositionManager m = managerWithPosition(100, "10");
        m.accept(split("ca-1", 1, 2));

        var postSplit = new com.inventzia.pulse.finance.schemas.marketdata.Quote(
                "ACME", 1_300L, "feed", "USD", new BigDecimal("5"), new BigDecimal("5"),
                null, null, null);
        assertThat(m.accept(postSplit).wasAccepted()).isTrue();
        assertThat(m.markFor("ACME").orElseThrow().price()).isEqualByComparingTo(new BigDecimal("5"));
    }

    // ------------------------------------------------------------------
    // The boundary of what is implemented
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Paid cash distributions
    // ------------------------------------------------------------------

    @Test
    void aDividendBooksIncomeAndWithholdingAndNetCashTogether() {
        // 1000 gross, 150 withheld, 850 received. Cash moves by the net; income accrues gross;
        // withholding accrues separately so a reclaim can distinguish tax from commission.
        PositionManager m = managerWithPosition(100, "10");
        BigDecimal cashBefore = m.trackerFor(EQ).orElseThrow().cash();

        IngestionResult r = m.accept(distribution("ca-1", 1, 1, 0L, "1000", "150", "850",
                                                  null, "quarterly cash dividend"));
        assertThat(r.wasApplied()).isTrue();

        PositionTracker t = m.trackerFor(EQ).orElseThrow();
        assertThat(t.cash()).isEqualByComparingTo(cashBefore.add(new BigDecimal("850")));
        assertThat(t.cumulativeIncome()).isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(t.cumulativeWithholding()).isEqualByComparingTo(new BigDecimal("150"));
        assertThat(t.cumulativeFees()).as("tax is not a fee").isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(t.signedPosition()).as("a distribution moves no quantity")
                .isEqualByComparingTo(new BigDecimal("100"));
        assertThat(t.signedNotional()).as("and no cost basis")
                .isEqualByComparingTo(new BigDecimal("1000"));
    }

    @Test
    void theIdentityHoldsAcrossADistribution() {
        // The seven-term check, at several marks. Income adds and withholding subtracts, and cash
        // moved by the difference, so the residual is unmoved.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal("100"), new BigDecimal("10"), "ev-1");
        t.applyFee(new BigDecimal("7"), "fee-1");
        t.applyCashDistribution(new BigDecimal("1000"), new BigDecimal("150"), "ca-1");

        for (String mark : new String[]{"0", "10", "12.5", "-3"}) {
            assertThat(t.reconciliationDiscrepancy(new BigDecimal(mark)))
                    .as("residual at mark %s", mark)
                    .isEqualByComparingTo(BigDecimal.ZERO);
        }
    }

    @Test
    void aRefusedDistributionMovesNothingAtAll() {
        // Atomicity from the failure side: validation completes before anything is committed, so
        // a refusal leaves cash and both accumulators untouched and the event id unclaimed.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal("100"), new BigDecimal("10"), "ev-1");
        BigDecimal cashBefore = t.cash();

        assertThatThrownBy(() -> t.applyCashDistribution(
                new BigDecimal("1000"), new BigDecimal("-150"), "ca-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("withholding must not be negative")
                .hasMessageContaining("reclaim");

        assertThat(t.cash()).isEqualByComparingTo(cashBefore);
        assertThat(t.cumulativeIncome()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(t.cumulativeWithholding()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(t.hasApplied("ca-1")).as("so a corrected retry is not swallowed").isFalse();
    }

    @Test
    void oneEventIdBooksTheWholeDistributionExactlyOnce() {
        // Why this is one operation and not two. Income and withholding share one business event
        // id, so two calls would have the second suppressed by the shared applied-id set: the
        // gross booked and the tax silently dropped.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal("100"), new BigDecimal("10"), "ev-1");

        assertThat(t.applyCashDistribution(new BigDecimal("1000"), new BigDecimal("150"), "ca-1"))
                .isTrue();
        assertThat(t.applyCashDistribution(new BigDecimal("1000"), new BigDecimal("150"), "ca-1"))
                .as("reported, not applied again")
                .isFalse();

        assertThat(t.cumulativeIncome()).isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(t.cumulativeWithholding()).isEqualByComparingTo(new BigDecimal("150"));
        assertThat(t.cash()).isEqualByComparingTo(new BigDecimal("-150"));   // -1000 + 850
    }

    @Test
    void aShortPositionIsDebitedTheDistributionItOwes() {
        // Signed income, which is the departure from a fee: the sign carries the direction.
        PositionManager m = new PositionManager();
        m.accept(acme());
        m.accept(new Execution(EQ.key(), 1_100L, "ev-1", "ACME", "alpha", "book1", "ibkr",
                               "SELL", 100L, new BigDecimal("10"), "USD", "v-1",
                               null, null, null, null, null, null, null, null, null));
        BigDecimal cashBefore = m.trackerFor(EQ).orElseThrow().cash();

        IngestionResult r = m.accept(distribution("ca-1", 1, 1, 0L, "-1000", "0", "-1000",
                                                  null, "dividend owed on a short"));
        assertThat(r.wasApplied()).isTrue();

        PositionTracker t = m.trackerFor(EQ).orElseThrow();
        assertThat(t.cash()).as("debited").isEqualByComparingTo(cashBefore.subtract(new BigDecimal("1000")));
        assertThat(t.cumulativeIncome()).isEqualByComparingTo(new BigDecimal("-1000"));
        assertThat(t.reconciliationDiscrepancy(new BigDecimal("10")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void theThreeAmountsMustAgreeExactly() {
        // Three amounts that can disagree are three chances for the books to be wrong in a way
        // nothing detects afterwards.
        PositionManager m = managerWithPosition(100, "10");
        IngestionResult r = m.accept(distribution("ca-1", 1, 1, 0L, "1000", "150", "900",
                                                  null, "net does not match"));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("the amounts disagree").contains("850");
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeIncome())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aNegativeWithholdingIsHeldBecauseAReclaimIsNotDefined() {
        PositionManager m = managerWithPosition(100, "10");
        IngestionResult r = m.accept(distribution("ca-1", 1, 1, 0L, "1000", "-150", "1150",
                                                  null, "tax reclaim"));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("negative").contains("undefined in v1");
    }

    @Test
    void aCombinedCashAndShareActionIsHeldAsUnsupported() {
        // Booking it would have to be one indivisible operation over both, and the kernel has one
        // for each separately: splitting it could leave the books half-posted.
        PositionManager m = managerWithPosition(100, "10");
        IngestionResult r = m.accept(distribution("ca-1", 1, 2, 0L, "1000", "0", "1000",
                                                  null, "split with a cash component"));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("both a cash and a share effect")
                .contains("half-posted");
        assertThat(m.trackerFor(EQ).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("100"));
        assertThat(m.trackerFor(EQ).orElseThrow().cumulativeIncome())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aDistributionOnAnUnheldPositionIsHeldNotIgnored() {
        PositionManager m = new PositionManager();
        m.accept(acme());
        IngestionResult r = m.accept(distribution("ca-1", 1, 1, 0L, "100", "0", "100",
                                                  null, "dividend"));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("nothing for this distribution to be paid on")
                .contains("record date");
    }

    @Test
    void thePublishedStateCarriesIncomeAndWithholdingAndNetsThemIntoPnl() {
        PositionManager m = managerWithPosition(100, "10");
        m.accept(distribution("ca-1", 1, 1, 0L, "1000", "150", "850", null, "dividend"));
        m.accept(new com.inventzia.pulse.finance.schemas.marketdata.Quote(
                "ACME", 1_300L, "feed", "USD", new BigDecimal("10"), new BigDecimal("10"),
                null, null, null));

        var state = m.positionStateFor(EQ, "CACT", 1_300L, 1_300L).orElseThrow();
        assertThat(state.cumulativeIncome()).isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(state.cumulativeWithholding()).isEqualByComparingTo(new BigDecimal("150"));
        assertThat(state.cumulativeGrossPnl())
                .as("gross excludes income, withholding and fees alike")
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(state.cumulativeNetPnl())
                .as("net is gross + income - withholding - fees: 0 + 1000 - 150 - 0")
                .isEqualByComparingTo(new BigDecimal("850"));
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
