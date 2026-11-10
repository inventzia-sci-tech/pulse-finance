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
 * <p>It names the position and the occasion, not the numbers. The figures are read from the
 * tracker at publication time by whoever holds the topic, because the manager deliberately knows
 * nothing about {@code Position} or about buses.
 *
 * @param eventId       the event that moved it. Carried so a release, which the manager applies
 *                      while handling an instrument rather than when the publisher offered it, can
 *                      still be announced and marked published by whoever owns the topic
 * @param identity      whose position moved
 * @param eventTime     the business time of the event that moved it, never a clock reading
 * @param positionPoint why this position point exists, in the original PositionPoint vocabulary
 */
public record PositionUpdate(String eventId, AccountingIdentity identity, long eventTime,
                             String positionPoint) {

    /** A fill moved the position. The original's code for a trade-driven point. */
    public static final String TRADE = "ID_TRD";

    /** A charge moved cash without moving the position. */
    public static final String CASH_FLOW = "CASHFLOW";

    /** A corporate action moved the position without any trade. The original's code for one. */
    public static final String CORPORATE_ACTION = "CACT";

    public PositionUpdate {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(positionPoint, "positionPoint");
    }
}
