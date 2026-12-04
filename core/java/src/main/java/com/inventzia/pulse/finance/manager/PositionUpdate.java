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
import com.inventzia.pulse.finance.position.PositionSnapshot;

import java.util.Objects;

/**
 * What a successful booking obliges its caller to announce.
 *
 * <p>Carried on {@link IngestionResult} so that <b>every</b> path which books also yields the
 * update to publish, rather than only the one that happens to run inside an actor's
 * {@code onEvent}. Before this, {@code PositionManager.retry} booked directly and published
 * nothing, and because the booking had succeeded a later redelivery was correctly a duplicate and
 * republished nothing either: a quarantine release was permanently invisible to subscribers.
 *
 * <p><b>It carries the numbers, captured at its own application boundary.</b> It used to name only
 * the position and the occasion, leaving the figures to be read from the tracker at publication
 * time, and that is wrong whenever publication is deferred: two held purchases of 10 and 7
 * released together both read the final tracker and announced 17 and 17 instead of 10 and 17.
 * Adopting bookings that replay performed had the same defect. Intermediate states cannot be
 * reconstructed from a final one, so they are captured when they occur.
 *
 * <p>The capture is a {@link PositionSnapshot}, which already exists and is already immutable, plus
 * the {@link Mark} in force at that moment. Publication rebuilds a tracker from the snapshot and
 * projects from that, so the arithmetic stays the kernel's rather than being restated where it
 * could drift.
 *
 * @param eventId       the event that moved it. Carried so a release, which the manager applies
 *                      while handling an instrument rather than when the publisher offered it, can
 *                      still be announced and marked published by whoever owns the topic
 * @param identity      whose position moved
 * @param eventTime     the business time of the event that moved it, never a clock reading
 * @param positionPoint why this position point exists, in the original PositionPoint vocabulary
 * @param snapshot      the accounting state immediately after this event was applied
 * @param mark          the mark in force at that moment, or {@code null} when unvalued
 */
public record PositionUpdate(String eventId, AccountingIdentity identity, long eventTime,
                             String positionPoint, PositionSnapshot snapshot, Mark mark) {

    /** A fill moved the position. The original's code for a trade-driven point. */
    public static final String TRADE = "ID_TRD";

    /** A charge moved cash without moving the position. */
    public static final String CASH_FLOW = "CASHFLOW";

    /** A corporate action moved the position without any trade. The original's code for one. */
    public static final String CORPORATE_ACTION = "CACT";

    /**
     * The code a correction publishes: {@code COR-} and the corrected event's own point (D7), so a
     * corrected trade is {@code COR-TRD}, a corrected charge {@code COR-CASHFLOW}, a corrected
     * corporate action {@code COR-CACT}.
     */
    public static String correctionOf(String positionPoint) {
        Objects.requireNonNull(positionPoint, "positionPoint");
        return "COR-" + (TRADE.equals(positionPoint) ? "TRD" : positionPoint);
    }

    public PositionUpdate {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(positionPoint, "positionPoint");
        Objects.requireNonNull(snapshot, "snapshot");
    }
}
