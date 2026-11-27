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

/** The instrument reference data, and the invariants it exists to hold (D1). */
class InstrumentSpecTest {

    @Test
    void aCashInstrumentIsMultiplierOneAndWholeUnits() {
        InstrumentSpec spec = InstrumentSpec.cash("ACME", "usd");
        assertThat(spec.multiplier()).isEqualByComparingTo(BigDecimal.ONE);
        assertThat(spec.quantityScale()).isZero();
        assertThat(spec.currency()).as("normalised to upper case").isEqualTo("USD");
        assertThat(spec.allowsFractionalQuantity()).isFalse();
    }

    @Test
    void aContractCarriesItsSize() {
        InstrumentSpec cl = InstrumentSpec.contract("CL", new BigDecimal("1000"), "USD");
        assertThat(cl.multiplier()).isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(cl.instrumentId()).isEqualTo("CL");
    }

    @Test
    void aQuantityScaleTheWireFormatCannotCarryIsRefused() {
        // The invariant: the kernel must not be able to reach a state its own schema cannot
        // express. PositionState.signedPosition is int64, so a fractional position is unpublishable.
        // Honouring quantityScale without this check would let a spec declare one anyway, and
        // the failure would surface at publication instead of at construction.
        assertThatThrownBy(() -> new InstrumentSpec("BTC", BigDecimal.ONE, "USD", 8))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds what the wire format can carry")
                .hasMessageContaining("int64");

        assertThat(InstrumentSpec.WIRE_MAX_QUANTITY_SCALE)
                .as("raising this requires widening the schema first")
                .isZero();
    }

    @Test
    void aNonPositiveMultiplierIsRefused() {
        for (String bad : new String[]{"0", "-1"}) {
            assertThatThrownBy(() -> InstrumentSpec.contract("X", new BigDecimal(bad), "USD"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("multiplier");
        }
    }

    @Test
    void aMalformedCurrencyIsRefused() {
        for (String bad : new String[]{"US", "USDD", "US1", ""}) {
            assertThatThrownBy(() -> InstrumentSpec.cash("X", bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void theTrackerRejectsAFeeOrCashFlowInAnotherCurrency() {
        // The spec is the single source for currency, so adding unlike amounts is refused rather
        // than performed silently. Converting is a deliberate cash-flow event.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("ACME", "USD"));

        t.applyFeeInCurrency(new BigDecimal("1.00"), "USD", "f1");
        t.applyExternalCashFlowInCurrency(new BigDecimal("100.00"), "usd", "c1");     // case-insensitive
        assertThat(t.cumulativeFees()).isEqualByComparingTo(new BigDecimal("1.00"));

        assertThatThrownBy(() -> t.applyFeeInCurrency(new BigDecimal("1.00"), "EUR", "f2"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("EUR")
                .hasMessageContaining("accounted in USD");
        assertThatThrownBy(() -> t.applyExternalCashFlowInCurrency(new BigDecimal("5"), "GBP", "c2"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deliberate cash-flow event");

        assertThat(t.cumulativeFees()).as("a rejected fee must not be charged")
                .isEqualByComparingTo(new BigDecimal("1.00"));
    }

    @Test
    void aRestoredTrackerRecoversItsInstrumentNotJustItsMultiplier() {
        InstrumentSpec cl = InstrumentSpec.contract("CL", new BigDecimal("1000"), "USD");
        PositionTracker original = PositionTracker.startingFlat(cl);
        original.applyTrade(Side.BUY, new BigDecimal("2"), new BigDecimal("68.47"), "ev1");

        PositionTracker restored = PositionTracker.restore(original.snapshot());
        assertThat(restored.instrument()).isEqualTo(cl);
        assertThat(restored.currency()).isEqualTo("USD");
        assertThat(restored.multiplier()).isEqualByComparingTo(new BigDecimal("1000"));
    }
}
