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

import java.math.BigDecimal;
import java.util.Objects;

/**
 * What the accounting needs to know about one instrument. Reference data, not an event (D1).
 *
 * <p><b>Why not carried on each event.</b> A multiplier belongs to the contract, not to a fill.
 * On every event, two events can disagree about one instrument and there is no principled way to
 * resolve that at read time; it also repeats a value that changes roughly never.
 *
 * <p><b>Why not folded into the price</b>, which is what the old system appears to have done, since
 * nothing in the reviewed classes applies a multiplier at all: it destroys the ability to display a
 * real price and makes a position's mark incomparable with the market data it came from.
 *
 * <p><b>Single source for currency.</b> The legacy {@code PositionState} restated the currency on
 * every row. Here the spec owns it, so a published datum derives it rather than declaring it and
 * two sources cannot disagree. {@link PositionTracker} rejects a fee or cash flow in another
 * currency instead of silently adding unlike amounts.
 *
 * <p><b>No version field, by decision.</b> Reproducing a historical interpretation would need the
 * spec that was <em>in force</em>, because a multiplier corrected after the fact silently re-prices
 * the past. That is accepted as out of scope for the first release: a correction is not detectable
 * at recovery, and this must be revisited the first time a contract specification is corrected.
 * See {@code docs/spec-accounting-decisions.md}, D1 and D4.
 *
 * @param instrumentId  the instrument this describes; matches a datum's routing key
 * @param multiplier    contract size. 1 for cash equities, 1000 for CL. Strictly positive
 * @param currency      ISO 4217 alphabetic code, upper case
 * @param quantityScale decimal places permitted in a quantity. See {@link #WIRE_MAX_QUANTITY_SCALE}
 */
public record InstrumentSpec(String instrumentId,
                             BigDecimal multiplier,
                             String currency,
                             int quantityScale) {

    /**
     * The largest {@code quantityScale} the wire format can carry: <b>0</b>, whole units only.
     *
     * <p>{@code PositionState.signedPosition} is declared {@code int64}, so a fractional position cannot
     * be published. The kernel must not be able to reach a state its own wire format cannot
     * express, which is why a larger scale is refused here rather than accepted and discovered at
     * publication time.
     *
     * <p>Raising this is a coordinated change in one direction: widen the schema's
     * {@code signedPosition} to a decimal, regenerate, bump the wire version, then raise this
     * constant. Doing it in the other order produces a tracker whose state cannot be published.
     */
    public static final int WIRE_MAX_QUANTITY_SCALE = 0;

    /** A cash instrument: multiplier 1, whole units. */
    public static InstrumentSpec cash(String instrumentId, String currency) {
        return new InstrumentSpec(instrumentId, BigDecimal.ONE, currency, 0);
    }

    /** A futures-style contract with a size, in whole lots. */
    public static InstrumentSpec contract(String instrumentId, BigDecimal multiplier,
                                          String currency) {
        return new InstrumentSpec(instrumentId, multiplier, currency, 0);
    }

    public InstrumentSpec {
        instrumentId = requireText(instrumentId, "instrumentId");
        Objects.requireNonNull(multiplier, "multiplier");
        if (multiplier.signum() <= 0) {
            throw new IllegalArgumentException("multiplier must be strictly positive: " + multiplier);
        }
        currency = requireText(currency, "currency").toUpperCase(java.util.Locale.ROOT);
        if (!currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException(
                    "currency must be a 3-letter ISO 4217 code: " + currency);
        }
        if (quantityScale < 0) {
            throw new IllegalArgumentException("quantityScale must not be negative: " + quantityScale);
        }
        if (quantityScale > WIRE_MAX_QUANTITY_SCALE) {
            throw new IllegalArgumentException(
                    "quantityScale " + quantityScale + " exceeds what the wire format can carry ("
                    + WIRE_MAX_QUANTITY_SCALE + "). PositionState.signedPosition is int64, so a "
                    + "fractional position could not be published: the kernel would reach a state "
                    + "its own schema cannot express. Widen the schema and bump its version before "
                    + "raising InstrumentSpec.WIRE_MAX_QUANTITY_SCALE.");
        }
    }

    /** Whether this instrument permits fractional quantities at all. */
    public boolean allowsFractionalQuantity() {
        return quantityScale > 0;
    }

    private static String requireText(String value, String what) {
        Objects.requireNonNull(value, what);
        if (value.isBlank()) {
            throw new IllegalArgumentException(what + " must not be blank");
        }
        return value;
    }
}
