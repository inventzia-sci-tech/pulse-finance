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

/**
 * Every mutation carries a mandatory id and is deduplicated through one set (D4a).
 *
 * <p>The defect this closes: only a trade used to carry an id, so on replay a trade deduplicated
 * correctly while the fee beside it double-charged, and a replayed dividend or spin-off applied
 * twice. Double-applying a fee leaves the books internally consistent, so the runtime
 * reconciliation check cannot catch it; the numbers are simply wrong.
 */
class EventDeduplicationTest {

    private static final InstrumentSpec ACME = InstrumentSpec.cash("ACME", "USD");

    private static PositionTracker withPosition() {
        PositionTracker t = PositionTracker.startingFlat(ACME);
        t.applyTrade(Side.BUY, new BigDecimal("100"), new BigDecimal("50"), "fill-1");
        return t;
    }

    @Test
    void everyInputRefusesAMissingId() {
        PositionTracker t = withPosition();
        for (String blank : new String[]{null, "", "   "}) {
            assertThatThrownBy(() -> t.applyTrade(Side.BUY, BigDecimal.ONE, BigDecimal.ONE, blank))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("event id");
            assertThatThrownBy(() -> t.applyFee(BigDecimal.ONE, blank))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("event id");
            assertThatThrownBy(() -> t.applyExternalCashFlow(BigDecimal.ONE, blank))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("event id");
            assertThatThrownBy(() -> t.applyBasisAdjustment(BigDecimal.ONE, blank))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("event id");
        }
    }

    @Test
    void aReplayedFeeIsNotChargedTwice() {
        PositionTracker t = withPosition();
        assertThat(t.applyFee(new BigDecimal("2.50"), "fee-1")).isTrue();
        assertThat(t.applyFee(new BigDecimal("2.50"), "fee-1")).as("redelivered").isFalse();
        assertThat(t.cumulativeFees()).isEqualByComparingTo(new BigDecimal("2.50"));
    }

    @Test
    void aReplayedCashFlowIsNotAppliedTwice() {
        PositionTracker t = withPosition();
        assertThat(t.applyExternalCashFlow(new BigDecimal("1000"), "div-1")).isTrue();
        assertThat(t.applyExternalCashFlow(new BigDecimal("1000"), "div-1")).isFalse();
        assertThat(t.cumulativeExternalCashFlow()).isEqualByComparingTo(new BigDecimal("1000"));
    }

    @Test
    void aReplayedCorporateActionIsNotAppliedTwice() {
        PositionTracker t = withPosition();
        assertThat(t.applyBasisAdjustment(new BigDecimal("1000"), "spin-1")).isTrue();
        assertThat(t.applyBasisAdjustment(new BigDecimal("1000"), "spin-1")).isFalse();
        assertThat(t.cumulativeAdjustment()).isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(t.signedNotional()).isEqualByComparingTo(new BigDecimal("4000"));
    }

    @Test
    void theIdSetIsSharedAcrossKinds() {
        // One set, not one per kind, so an id reused for a different kind is still a duplicate.
        // That is why ids must be unique across kinds, and why the contract says so.
        PositionTracker t = withPosition();
        assertThat(t.applyFee(new BigDecimal("1"), "shared")).isTrue();
        assertThat(t.applyExternalCashFlow(new BigDecimal("5"), "shared"))
                .as("same id, different kind: still a duplicate").isFalse();
        assertThat(t.applyTrade(Side.BUY, BigDecimal.ONE, BigDecimal.ONE, "shared").kind())
                .isEqualTo(TradeOutcome.Kind.IGNORED_DUPLICATE);
    }

    @Test
    void aRefusedEventDoesNotClaimItsId() {
        // A rejected mutation must leave the id unused, or a corrected retry would be swallowed
        // as a duplicate. This is the same property the atomicity work established for trades.
        // The trigger is a nonzero adjustment on a flat tracker, the one state the arithmetic
        // cannot admit. Transferring more basis than is held is legal and so cannot serve here.
        PositionTracker flat = PositionTracker.startingFlat(ACME);
        assertThatThrownBy(() -> flat.applyBasisAdjustment(new BigDecimal("99999"), "spin-2"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(flat.hasApplied("spin-2")).isFalse();

        PositionTracker t = withPosition();
        assertThat(t.applyBasisAdjustment(new BigDecimal("1000"), "spin-2")).isTrue();
    }

    @Test
    void restoringPreservesIdsFromEveryKind() {
        PositionTracker original = withPosition();
        original.applyFee(new BigDecimal("2.50"), "fee-1");
        original.applyExternalCashFlow(new BigDecimal("1000"), "div-1");
        original.applyBasisAdjustment(new BigDecimal("500"), "spin-1");

        PositionTracker restored = PositionTracker.restore(original.snapshot());

        for (String id : new String[]{"fill-1", "fee-1", "div-1", "spin-1"}) {
            assertThat(restored.hasApplied(id)).as("id %s survived recovery", id).isTrue();
        }
        assertThat(restored.applyFee(new BigDecimal("2.50"), "fee-1"))
                .as("the first replayed fee after recovery must not charge").isFalse();
    }

    @Test
    void theCanonicalIdListIsOrderIndependent() {
        // Two trackers that applied the same ids in a different order are the same accounting
        // state, so their checkpoints must be identical bytes.
        PositionTracker a = PositionTracker.startingFlat(ACME);
        PositionTracker b = PositionTracker.startingFlat(ACME);
        a.applyExternalCashFlow(new BigDecimal("10"), "x");
        a.applyExternalCashFlow(new BigDecimal("20"), "y");
        b.applyExternalCashFlow(new BigDecimal("20"), "y");
        b.applyExternalCashFlow(new BigDecimal("10"), "x");

        assertThat(a.snapshot().canonicalEventIds()).isEqualTo(b.snapshot().canonicalEventIds());
    }
}
