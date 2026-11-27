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
import com.inventzia.pulse.finance.schemas.PositionState;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Projects a tracker and its mark onto the published {@link PositionState}.
 *
 * <p>A pure function, deliberately not a method on either side of it. The kernel must not learn
 * that datums exist, and the actor should hold no arithmetic; putting the projection here keeps
 * both true and lets the whole of it be tested without an engine.
 *
 * <p><b>The division this type is built around.</b> Booked facts are always present, because the
 * kernel has committed them. The mark and everything derived from it are absent unless there is a
 * mark, and {@code valuationStatus} says which. That is what makes "unavailable" distinguishable
 * from zero, which the legacy type could not do: {@code Money} had no absent state and the code
 * used {@code NaN}, leaving commented-out NaN debugging behind as evidence.
 */
public final class PositionStates {

    /** No quote has been observed for this instrument yet. */
    public static final String NO_QUOTE = "NO_QUOTE";

    /** Valued: the mark and its derived figures are present. */
    public static final String AVAILABLE = "AVAILABLE";

    /**
     * The instrument cannot be marked at all: delisted, or moved out of the followed universe.
     *
     * <p>Defined because the distinction matters and the old system had it, as a second
     * "blacklist" state file that a returning name was removed from. Not yet produced here: no
     * input declares an instrument untracked, so nothing can set it, and inventing a heuristic
     * (say, a stale-quote threshold) would conflate "we have not heard" with "there is nothing to
     * hear". It arrives with the corporate-action path, where a delisting is the event that causes
     * it.
     */
    public static final String UNMARKABLE = "UNMARKABLE";

    private PositionStates() {}

    /**
     * Build the published state.
     *
     * @param mark the mark in force, or {@code null} for an unvalued position
     */
    public static PositionState of(AccountingIdentity identity, PositionTracker tracker,
                                   Mark mark, String positionPoint, long stateTime,
                                   long publicationTime) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(tracker, "tracker");
        Objects.requireNonNull(positionPoint, "positionPoint");

        boolean valued = mark != null;
        // Booked facts: present always, because the kernel has committed them.
        BigDecimal realized = tracker.grossRealizedPnl();

        // Valuation: present only with a mark. unrealizedPnl is computed from the signed notional
        // rather than from the rounded VWAP, which is what keeps it exact.
        BigDecimal unrealized = valued ? tracker.unrealizedPnl(mark.price()) : null;
        BigDecimal gross = valued ? realized.add(unrealized) : null;
        // The figure the identity governs: gross plus income, less withholding and fees.
        BigDecimal net = valued
                ? gross.add(tracker.cumulativeIncome())
                       .subtract(tracker.cumulativeWithholding())
                       .subtract(tracker.cumulativeFees())
                : null;

        return new PositionState(
                identity.key(),
                stateTime,
                publicationTime,
                identity.strategyId(),
                identity.portfolioId(),
                identity.instrumentId(),
                tracker.instrument().currency(),
                positionPoint,
                tracker.signedPosition().longValueExact(),
                tracker.signedNotional(),
                // Flat publishes 0, as the original did: no average price exists, and a consumer
                // tells flat from acquired-at-zero by reading signedPosition.
                tracker.vwap().orElse(BigDecimal.ZERO),
                tracker.cash(),
                realized,
                tracker.cumulativeFees(),
                tracker.cumulativeIncome(),
                tracker.cumulativeWithholding(),
                tracker.cumulativeExternalCashFlow(),
                valued ? AVAILABLE : NO_QUOTE,
                valued ? mark.price() : null,
                valued ? mark.markTime() : null,
                valued ? mark.bidPrice() : null,
                valued ? mark.askPrice() : null,
                unrealized,
                gross,
                net);
    }
}
