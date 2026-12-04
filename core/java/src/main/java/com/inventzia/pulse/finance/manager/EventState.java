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

/**
 * What has become of one received event, as a state rather than as a counter.
 *
 * <p>Every event this manager accepts is in exactly one of these, and the progression is
 * monotonic: {@code HELD} may become {@code BOOKED}, and {@code BOOKED} may become
 * {@code PUBLISHED}. Nothing moves backwards, and {@link EventLedger} refuses a transition that
 * would.
 *
 * <p>These were previously three separate collections and one counter: a map of received payloads,
 * a set of applied ids, a quarantine, and a publish-failure tally in the actor. Four structures
 * meant four opportunities to disagree, and two of the review findings were exactly that: an event
 * both held and booked, and a booking whose publication was lost with nothing recording it. One
 * state per event, in one place, is what makes those contradictions unrepresentable rather than
 * merely tested for.
 *
 * <p>Note what is <em>not</em> a state here. An incident, a payload conflicting with one already
 * seen under the same id or an event with no usable id, is not a state of an event id at all: the
 * identity is precisely what is in doubt. Those are recorded separately, under their own receipts,
 * and an event id may legitimately be {@code BOOKED} while incidents contend over it.
 */
public enum EventState {

    /**
     * Received, not booked, and retryable: something it needs is missing but may arrive.
     *
     * <p>No event id has been consumed, so a later attempt applies normally.
     */
    HELD,

    /**
     * Applied to a tracker. The accounting has moved.
     *
     * <p>Distinct from {@link #PUBLISHED} because the two really can differ: a publication can
     * fail after a booking succeeds, and the whole point of separating them is that such an event
     * is then visibly booked-but-unannounced rather than silently complete.
     */
    BOOKED,

    /** Applied and announced to subscribers. */
    PUBLISHED,

    /**
     * Invalidated by an {@code EventVoid}: the books are as though it had never been applied (D7).
     *
     * <p>Terminal, and retained rather than removed: the original and its payload stay in the
     * ledger, journal and checkpoint, so the correction is auditable and a redelivery of the original
     * is recognised as a duplicate instead of being booked again. Reached from {@link #BOOKED} or
     * {@link #PUBLISHED} by replay with exclusion, or from {@link #HELD} or arrival when the void
     * came first, in which case the event was never booked at all.
     */
    VOIDED
}
