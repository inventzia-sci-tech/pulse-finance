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
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Everything needed to restore a {@link PositionTracker} to an exact earlier state.
 *
 * <p>Persisted as a plain JSON **file**, one per manager, written temp-then-rename: not a datum and
 * not a SQL row (D4c). That matters here because the mapper that would persist a datum refuses
 * collections, which would have made {@link #appliedEventIds} unpersistable; a file stores it as an
 * array. The old system had the right store, a file, and the wrong record: no applied ids, no replay
 * boundary, and an in-place write that lost the state outright on a crash.
 *
 * <p>Distinct from "start a new reporting period from a known position", which needs far less and
 * means something different. Restoration must reproduce the tracker <em>including</em> its
 * cumulative totals, its reporting baseline and the execution ids it has already applied - a
 * restored tracker that has forgotten its applied ids will double-count the first replayed fill,
 * which is the failure D4 exists to prevent.
 *
 * @param cash                       cash balance
 * @param signedPosition             signed position, positive long / negative short
 * @param signedNotional             signed cost notional of the open position
 *                                   ({@code signedPosition * vwap}); carried rather than the
 *                                   per-unit VWAP so restoration cannot lose precision to a
 *                                   division that does not terminate
 * @param grossRealizedPnl           cumulative gross realized trading PnL
 * @param cumulativeFees             cumulative fees
 * @param cumulativeExternalCashFlow cumulative deposits less withdrawals
 * @param cumulativeAdjustment       cost basis moved out by corporate actions (D3). Carried
 *                                   because a restored tracker whose adjustment reset to zero
 *                                   would fail the identity by exactly that amount
 * @param openingEquity              the reporting baseline this tracker measures PnL against
 * @param openingUnrealizedPnl       unrealized PnL already present at that baseline, netted out of
 *                                   every PnL figure so a pre-existing mark-to-market gain is not
 *                                   reported as this period's profit
 * @param instrument                 the instrument's reference data in force (D1). Carried
 *                                   whole rather than as a bare multiplier so a restored
 *                                   tracker also recovers its currency and quantity scale
 * @param appliedEventIds        ids of every event already applied (trades, fees,
 *                                   cash flows and corporate actions share one set). Held as an unordered
 *                                   {@link Set}; use {@link #canonicalEventIds()} when
 *                                   serialising, because a checkpoint must be byte-stable and
 *                                   set iteration order is not.
 */
public record PositionSnapshot(BigDecimal cash,
                               BigDecimal signedPosition,
                               BigDecimal signedNotional,
                               BigDecimal grossRealizedPnl,
                               BigDecimal cumulativeFees,
                               BigDecimal cumulativeIncome,
                               BigDecimal cumulativeWithholding,
                               BigDecimal cumulativeExternalCashFlow,
                               BigDecimal cumulativeAdjustment,
                               BigDecimal openingEquity,
                               BigDecimal openingUnrealizedPnl,
                               InstrumentSpec instrument,
                               Set<String> appliedEventIds) {

    public PositionSnapshot {
        Objects.requireNonNull(cash, "cash");
        Objects.requireNonNull(signedPosition, "signedPosition");
        Objects.requireNonNull(signedNotional, "signedNotional");
        Objects.requireNonNull(grossRealizedPnl, "grossRealizedPnl");
        Objects.requireNonNull(cumulativeFees, "cumulativeFees");
        // The one leniency in this record, and it exists for exactly one reason: a checkpoint
        // written before the income and withholding terms existed has no field for them, and the
        // true value in that file is zero, because the terms it predates could not have been
        // non-zero. The kernel never produces null for either, so nothing else relies on this.
        cumulativeIncome = cumulativeIncome == null ? BigDecimal.ZERO : cumulativeIncome;
        cumulativeWithholding = cumulativeWithholding == null
                ? BigDecimal.ZERO : cumulativeWithholding;
        Objects.requireNonNull(cumulativeExternalCashFlow, "cumulativeExternalCashFlow");
        Objects.requireNonNull(cumulativeAdjustment, "cumulativeAdjustment");
        Objects.requireNonNull(openingEquity, "openingEquity");
        Objects.requireNonNull(openingUnrealizedPnl, "openingUnrealizedPnl");
        Objects.requireNonNull(instrument, "instrument");
        if (signedPosition.signum() == 0 && signedNotional.signum() != 0) {
            throw new IllegalArgumentException(
                    "a flat position cannot carry a cost notional: " + signedNotional);
        }
        // Defensive copy. Note that Set.copyOf gives NO ordering guarantee - an earlier version
        // wrapped a LinkedHashSet and claimed insertion order was preserved, which was simply
        // false: Set.copyOf discards it. Byte-stability for serialisation comes from
        // canonicalEventIds() instead, which imposes an order rather than hoping for one.
        appliedEventIds = Set.copyOf(
                Objects.requireNonNull(appliedEventIds, "appliedEventIds"));
    }

    /**
     * The applied event ids in a deterministic order, for serialising a checkpoint file.
     *
     * <p>Sorted rather than insertion-ordered on purpose: two trackers that applied the same ids in
     * a different order are the same accounting state, and their checkpoints should be identical
     * bytes. Insertion order would make them differ and defeat any checkpoint comparison.
     */
    public List<String> canonicalEventIds() {
        return List.copyOf(new TreeSet<>(appliedEventIds));
    }
}
