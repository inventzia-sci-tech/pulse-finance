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

import com.inventzia.pulse.finance.schemas.marketdata.Quote;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.Optional;

/**
 * The price an instrument is currently valued at, and the market it came from.
 *
 * <p><b>The mid, computed exactly.</b> {@code (bid + ask) / 2} needs no rounding mode, because 2
 * divides 10 and the division always terminates in decimal. That is what lets it satisfy D2's
 * first standing rule, that any new division must be exact or cancel, for a value the kernel then
 * multiplies by position and multiplier. A mid is also position-independent, so one instrument has
 * one mark: marking a long at the bid and a short at the ask is a liquidation convention, and
 * would give one instrument two marks depending on who held it. Both sides travel onto
 * {@code PositionState} anyway, so a consumer wanting that computes it there.
 *
 * <p><b>A one-sided market yields no mark.</b> Marking at whichever side happens to be present
 * would silently change policy with liquidity, which is worse than reporting no valuation: the
 * whole point of {@code valuationStatus} is that unavailable is distinguishable from a number.
 *
 * <p><b>No staleness.</b> Deliberately: a freshness horizon needs a clock, and this package is
 * clockless so that the arithmetic stays provable without one. {@link #markTime} travels onto the
 * published state as the only means a consumer has of judging freshness itself.
 */
public record Mark(BigDecimal price, long markTime, BigDecimal bidPrice, BigDecimal askPrice) {

    public Mark {
        Objects.requireNonNull(price, "price");
    }

    /**
     * The mark a quote implies, or empty if it implies none.
     *
     * <p>Empty for a one-sided or unquoted market. Note that a negative mid is permitted: negative
     * settlement prices are real, and the kernel's {@code requireFinitePrice} deliberately checks
     * presence without checking positivity.
     */
    public static Optional<Mark> from(Quote quote) {
        Objects.requireNonNull(quote, "quote");
        if (quote.bidPrice() == null || quote.askPrice() == null) {
            return Optional.empty();
        }
        // No scale and no rounding mode: an inexact result would throw rather than round, which is
        // the behaviour wanted. It cannot, since x/2 terminates in decimal.
        BigDecimal mid = quote.bidPrice().add(quote.askPrice()).divide(BigDecimal.valueOf(2));
        return Optional.of(new Mark(mid, quote.quoteTime(), quote.bidPrice(), quote.askPrice()));
    }
}
