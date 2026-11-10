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
package com.inventzia.pulse.finance.position;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The reconciliation identity, the adjustment term, and the runtime check (D3). */
class ReconciliationTest {

    private static final InstrumentSpec ACME = InstrumentSpec.cash("ACME", "USD");

    private static PositionTracker withPosition() {
        PositionTracker t = PositionTracker.startingFlat(ACME);
        t.applyTrade(Side.BUY, new BigDecimal("100"), new BigDecimal("50"), "ev1");
        return t;
    }

    @Test
    void theResidualIsMarkIndependent() {
        // What lets the runtime check run without a price. In
        //   netPnl(m) - [gross + (unrealized(m) - openingUnrealized) - fees - adjustment]
        // both netPnl and unrealized carry signedPosition * m * multiplier with opposite signs,
        // so m cancels. Pinned here because assertReconciled() relies on it.
        PositionTracker t = withPosition();
        t.applyFee(new BigDecimal("2.50"), "ev6");
        t.applyExternalCashFlow(new BigDecimal("1000"), "ev7");

        for (String mark : new String[]{"0", "50", "1234.5678", "-37.63"}) {
            assertThat(t.reconciliationDiscrepancy(new BigDecimal(mark)))
                    .as("residual at mark %s", mark)
                    .isEqualByComparingTo(BigDecimal.ZERO);
        }
    }

    @Test
    void aBasisTransferKeepsTheIdentityExact() {
        // The spin-off case: basis leaves with no cash, no trade and no fee. Unrealized rises by
        // the transferred amount, and the adjustment term is what stops that reading as profit.
        PositionTracker t = withPosition();
        BigDecimal before = t.unrealizedPnl(new BigDecimal("50"));
        BigDecimal netBefore = t.netPnl(new BigDecimal("50"));

        t.applyBasisAdjustment(new BigDecimal("1000"), "ev8");

        assertThat(t.signedNotional()).as("basis left the position")
                .isEqualByComparingTo(new BigDecimal("4000"));
        assertThat(t.cumulativeAdjustment()).isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(t.unrealizedPnl(new BigDecimal("50")))
                .as("unrealized rises by exactly the transfer")
                .isEqualByComparingTo(before.add(new BigDecimal("1000")));
        assertThat(t.netPnl(new BigDecimal("50")))
                .as("but nothing was earned, so net PnL does not move")
                .isEqualByComparingTo(netBefore);
        assertThat(t.reconciliationDiscrepancy(new BigDecimal("50")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void basisCanTransferIn() {
        PositionTracker t = withPosition();
        t.applyBasisAdjustment(new BigDecimal("-500"), "ev9");
        assertThat(t.signedNotional()).isEqualByComparingTo(new BigDecimal("5500"));
        assertThat(t.cumulativeAdjustment()).isEqualByComparingTo(new BigDecimal("-500"));
        assertThat(t.reconciliationDiscrepancy(new BigDecimal("50")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void theAdjustmentTermIsMonetaryNotRawNotional() {
        // The two differ by the contract multiplier, and the identity is monetary throughout. At
        // CL's 1000, removing 1 of notional raises unrealized PnL by 1000, so accumulating the raw
        // 1 leaves a residual of -999. Invisible at multiplier 1, wrong for every real contract.
        InstrumentSpec cl = InstrumentSpec.contract("CL", new BigDecimal("1000"), "USD");
        PositionTracker t = PositionTracker.startingFlat(cl);
        t.applyTrade(Side.BUY, new BigDecimal("10"), new BigDecimal("50"), "f1");

        assertThat(t.applyBasisAdjustment(BigDecimal.ONE, "spin-1")).isTrue();
        assertThat(t.signedNotional()).as("notional is unmultiplied")
                .isEqualByComparingTo(new BigDecimal("499"));
        assertThat(t.cumulativeAdjustment()).as("the adjustment term is monetary")
                .isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(t.reconciliationDiscrepancy(new BigDecimal("50")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aNonzeroAdjustmentOnAFlatPositionIsRefusedBeforeMutation() {
        // The one inadmissible state: unrealized PnL on no position. PositionSnapshot already
        // refuses it, so admitting it here produced a tracker that could not be checkpointed.
        PositionTracker t = PositionTracker.startingFlat(ACME);
        assertThatThrownBy(() -> t.applyBasisAdjustment(BigDecimal.ONE, "ev10"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("flat position");
        assertThat(t.signedNotional()).as("a refused transfer changes nothing")
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(t.cumulativeAdjustment()).isEqualByComparingTo(BigDecimal.ZERO);
        t.snapshot();                                  // must remain checkpointable
    }

    @Test
    void basisAndPositionNeedNotShareASign() {
        // A long acquired at a negative price holds a negative notional legitimately. The former
        // same-sign rule rejected even a zero-valued adjustment against such a position.
        PositionTracker t = PositionTracker.startingFlat(ACME);
        t.applyTrade(Side.BUY, new BigDecimal("10"), new BigDecimal("-5"), "neg-1");
        assertThat(t.signedNotional()).isEqualByComparingTo(new BigDecimal("-50"));

        assertThat(t.applyBasisAdjustment(BigDecimal.ZERO, "ev11")).isTrue();
        assertThat(t.applyBasisAdjustment(new BigDecimal("10"), "ev12")).isTrue();
        assertThat(t.signedNotional()).isEqualByComparingTo(new BigDecimal("-60"));
        assertThat(t.reconciliationDiscrepancy(new BigDecimal("-4")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void transferringMoreBasisThanIsHeldIsPermittedAndBalances() {
        // Now allowed: a negative remainder on a long is representable and the identity holds
        // through it. Whether an action should do so is a question about the data, not arithmetic.
        PositionTracker t = withPosition();            // long 100, notional 5000
        assertThat(t.applyBasisAdjustment(new BigDecimal("6000"), "ev13")).isTrue();
        assertThat(t.signedNotional()).isEqualByComparingTo(new BigDecimal("-1000"));
        assertThat(t.reconciliationDiscrepancy(new BigDecimal("50")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void restoringPreservesTheAdjustmentTerm() {
        // Without it a restored tracker would fail the identity by exactly the transferred amount,
        // which is the failure mode the term exists to prevent.
        PositionTracker original = withPosition();
        original.applyBasisAdjustment(new BigDecimal("1000"), "ev11");

        PositionTracker restored = PositionTracker.restore(original.snapshot());

        assertThat(restored.cumulativeAdjustment()).isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(restored.reconciliationDiscrepancy(new BigDecimal("50")))
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(restored.netPnl(new BigDecimal("50")))
                .isEqualByComparingTo(original.netPnl(new BigDecimal("50")));
    }

    @Test
    void aRatioSplitWouldNeedNoAdjustmentTerm() {
        // Recorded as arithmetic rather than as a claim: scaling the position by r while
        // preserving the notional and dividing the mark by r leaves unrealized and equity
        // unchanged, so splits balance on the original four terms. There is deliberately no
        // split input yet; this documents why one would not need the adjustment term.
        BigDecimal position = new BigDecimal("100");
        BigDecimal notional = new BigDecimal("5000");
        BigDecimal mark = new BigDecimal("60");
        BigDecimal r = new BigDecimal("2");

        BigDecimal unrealizedBefore = position.multiply(mark).subtract(notional);
        BigDecimal unrealizedAfter = position.multiply(r)
                .multiply(mark.divide(r, PositionTracker.CALCULATION_SCALE,
                        PositionTracker.CALCULATION_ROUNDING))
                .subtract(notional);

        assertThat(unrealizedAfter).isEqualByComparingTo(unrealizedBefore);
    }

    @Test
    void everyMutationLeavesTheBooksReconciled() {
        // The runtime check runs after each apply*, so reaching the end of this sequence without
        // an IllegalStateException is itself the assertion.
        PositionTracker t = PositionTracker.startingFlat(ACME);
        t.applyTrade(Side.BUY, new BigDecimal("100"), new BigDecimal("50"), "ev2");
        t.applyFee(new BigDecimal("2.50"), "USD");
        t.applyTrade(Side.SELL, new BigDecimal("30"), new BigDecimal("52"), "ev3");
        t.applyExternalCashFlow(new BigDecimal("-250"), "USD");
        t.applyBasisAdjustment(new BigDecimal("700"), "ev12");
        t.applyTrade(Side.SELL, new BigDecimal("150"), new BigDecimal("51"), "ev4");   // reversal
        t.applyTrade(Side.BUY, new BigDecimal("1"), new BigDecimal("100.50"), "ev5");  // recurring vwap

        assertThat(t.reconciliationDiscrepancy(new BigDecimal("49.5")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }
}
