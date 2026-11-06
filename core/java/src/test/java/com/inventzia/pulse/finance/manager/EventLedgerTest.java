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

import com.inventzia.pulse.finance.schemas.orderflow.Execution;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Received, held, booked and published as one state per event, with checked transitions.
 *
 * <p>This replaced three collections and a counter: a map of received payloads, a set of applied
 * ids, the quarantine's blocked store, and a publish-failure tally in the actor. Two of the review
 * findings were exactly the disagreements that arrangement allowed, an event both held and booked
 * and a booking whose publication was lost with nothing recording it. The point of the tests below
 * is that those are now refused rather than merely unlikely.
 */
class EventLedgerTest {

    private static Execution fill(String eventId, long qty) {
        return new Execution("alpha|book1|CL", 1_100L, eventId, "CL", "alpha", "book1", "ibkr",
                             "BUY", qty, new BigDecimal("50"), "USD", "v-1",
                             null, null, null, null, null, null, null, null, null);
    }

    private static boolean hold(EventLedger l, String id, String reason) {
        return l.hold(id, Execution.TYPE_ID, "ibkr", 1_100L, reason, fill(id, 10));
    }

    private static void book(EventLedger l, String id) {
        l.book(id, Execution.TYPE_ID, "ibkr", 1_100L, fill(id, 10));
    }

    @Test
    void anUnknownEventHasNoState() {
        assertThat(new EventLedger().stateOf("never-seen")).isEmpty();
        assertThat(new EventLedger().isHeld("never-seen")).isFalse();
        assertThat(new EventLedger().isBooked("never-seen")).isFalse();
    }

    @Test
    void theThreeStatesAreDistinguishable() {
        EventLedger l = new EventLedger();
        hold(l, "held", "waiting");
        book(l, "booked");
        book(l, "published");
        l.markPublished("published");

        assertThat(l.stateOf("held")).contains(EventState.HELD);
        assertThat(l.stateOf("booked")).contains(EventState.BOOKED);
        assertThat(l.stateOf("published")).contains(EventState.PUBLISHED);
        assertThat(l.size()).isEqualTo(3);
    }

    @Test
    void holdingTwiceKeepsTheFirstDiagnosis() {
        EventLedger l = new EventLedger();
        assertThat(hold(l, "ev-1", "original reason")).isTrue();
        assertThat(hold(l, "ev-1", "a later reason")).isFalse();
        assertThat(l.entry("ev-1").orElseThrow().detail()).isEqualTo("original reason");
        assertThat(l.size()).isOne();
    }

    @Test
    void aHeldEventMayBecomeBooked() {
        EventLedger l = new EventLedger();
        hold(l, "ev-1", "waiting");
        book(l, "ev-1");

        assertThat(l.stateOf("ev-1")).contains(EventState.BOOKED);
        assertThat(l.isHeld("ev-1")).as("held and booked cannot both be true").isFalse();
        assertThat(l.isBooked("ev-1")).isTrue();
        assertThat(l.size()).as("one event, not two records").isOne();
    }

    @Test
    void aBookedEventCannotBecomeHeld() {
        // The contradiction that the old split structures allowed. A defect in the manager rather
        // than anything a feed can cause, so it throws rather than being quarantined.
        EventLedger l = new EventLedger();
        book(l, "ev-1");

        assertThatThrownBy(() -> hold(l, "ev-1", "waiting"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot become HELD")
                .hasMessageContaining("applied and waiting");
    }

    @Test
    void aPublishedEventCannotBeBookedAgain() {
        EventLedger l = new EventLedger();
        book(l, "ev-1");
        l.markPublished("ev-1");

        assertThatThrownBy(() -> book(l, "ev-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already PUBLISHED");
    }

    @Test
    void publishingSomethingHeldIsRefused() {
        // It would announce a position point for an event that was never applied.
        EventLedger l = new EventLedger();
        hold(l, "ev-1", "waiting");

        assertThatThrownBy(() -> l.markPublished("ev-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nothing was booked");
    }

    @Test
    void publishingSomethingNeverReceivedIsRefused() {
        assertThatThrownBy(() -> new EventLedger().markPublished("ghost"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("never received");
    }

    @Test
    void markingPublishedTwiceIsReportedNotRefused() {
        // A republication of a retained update legitimately arrives at an already-published event.
        EventLedger l = new EventLedger();
        book(l, "ev-1");
        assertThat(l.markPublished("ev-1")).isTrue();
        assertThat(l.markPublished("ev-1")).isFalse();
        assertThat(l.stateOf("ev-1")).contains(EventState.PUBLISHED);
    }

    @Test
    void thePayloadIsRetainedForComparisonAndRetry() {
        // Conflict detection compares an arriving payload against the one already seen, so every
        // received payload must be kept, booked ones included.
        EventLedger l = new EventLedger();
        Execution original = fill("ev-1", 10);
        l.book("ev-1", Execution.TYPE_ID, "ibkr", 1_100L, original);

        assertThat(l.payloadOf("ev-1")).contains(original);
        assertThat(l.payloadOf("ev-1").orElseThrow()).isNotEqualTo(fill("ev-1", 11));
    }

    @Test
    void entriesInAStateComeBackInArrivalOrderAsACopy() {
        EventLedger l = new EventLedger();
        hold(l, "a", "waiting");
        book(l, "b");
        hold(l, "c", "waiting");

        assertThat(l.inState(EventState.HELD)).extracting(EventLedger.Entry::eventId)
                .containsExactly("a", "c");
        assertThat(l.countInState(EventState.HELD)).isEqualTo(2);
        assertThat(l.countInState(EventState.BOOKED)).isOne();

        l.inState(EventState.HELD).clear();
        assertThat(l.countInState(EventState.HELD))
                .as("a caller cannot empty the ledger by clearing a view").isEqualTo(2);
    }
}
