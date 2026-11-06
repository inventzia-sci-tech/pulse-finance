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

/**
 * The incident store, and the view it presents over held events.
 *
 * <p>Held-ness is not stored here any more: {@link EventLedger} owns it, and this class reads from
 * it, so an event cannot be held here and booked there. What remains its own is the incident
 * store, because an incident's event id is exactly what is in doubt and so cannot key it.
 *
 * <p>The separation is tested here because both failures it prevents were storage failures: two
 * conflicting payloads for one id collapsing into a single record, and a legitimate event whose id
 * matched a derived key deleting the conflict record belonging to another event.
 */
class QuarantineTest {

    private static Execution fill(String eventId, long qty) {
        return new Execution("alpha|book1|CL", 1_100L, eventId, "CL", "alpha", "book1", "ibkr",
                             "BUY", qty, new BigDecimal("50"), "USD", "v-1",
                             null, null, null, null, null, null, null, null, null);
    }

    /** The pair as the manager wires them: the quarantine views the ledger it is given. */
    private record Pair(EventLedger ledger, Quarantine quarantine) {
        static Pair create() {
            EventLedger l = new EventLedger();
            return new Pair(l, new Quarantine(l));
        }
        void hold(String id, String reason) {
            ledger.hold(id, Execution.TYPE_ID, "ibkr", 1_100L, reason, fill(id, 10));
        }
    }

    @Test
    void heldEventsAreReadFromTheLedger() {
        Pair p = Pair.create();
        p.hold("ev-1", "instrument unknown");

        assertThat(p.quarantine().isHeld("ev-1")).isTrue();
        assertThat(p.quarantine().held()).extracting(Quarantine.Entry::claimedEventId)
                .containsExactly("ev-1");
        assertThat(p.quarantine().held().get(0).reason()).isEqualTo("instrument unknown");
        assertThat(p.quarantine().size()).isOne();
    }

    @Test
    void aBookedEventIsNoLongerHeldWithoutTheQuarantineBeingTold() {
        // The consequence of the quarantine being a view: there is no second structure to keep in
        // step, so the inconsistency cannot arise.
        Pair p = Pair.create();
        p.hold("ev-1", "waiting");
        p.ledger().book("ev-1", Execution.TYPE_ID, "ibkr", 1_100L, fill("ev-1", 10));

        assertThat(p.quarantine().isHeld("ev-1")).isFalse();
        assertThat(p.quarantine().size()).isZero();
    }

    @Test
    void everyIncidentGetsItsOwnRecordEvenUnderOneEventId() {
        // Measured before the fix: both were stored under eventId + "#conflict", so only one
        // record survived and one of the two things needing reconciliation was lost.
        Pair p = Pair.create();
        String first = p.quarantine().recordIncident("a", Execution.TYPE_ID, "ibkr", 1L,
                                                     "conflict 1", fill("a", 11));
        String second = p.quarantine().recordIncident("a", Execution.TYPE_ID, "ibkr", 1L,
                                                      "conflict 2", fill("a", 12));

        assertThat(first).isNotEqualTo(second);
        assertThat(p.quarantine().incidents()).extracting(Quarantine.Entry::reason)
                .containsExactly("conflict 1", "conflict 2");
        assertThat(p.quarantine().incidents()).extracting(Quarantine.Entry::claimedEventId)
                .as("both still name the business identity they contend over")
                .containsExactly("a", "a");
    }

    @Test
    void anIncidentIsNotHeldAndCannotBeClearedByABooking() {
        // The second measured failure: a legitimate event whose id matched the derived conflict
        // key booked successfully and deleted the conflict record for another event.
        Pair p = Pair.create();
        p.quarantine().recordIncident("a", Execution.TYPE_ID, "ibkr", 1L, "conflict",
                                      fill("a", 11));

        assertThat(p.quarantine().isHeld("a")).as("an incident waits on nothing").isFalse();
        p.ledger().book("a", Execution.TYPE_ID, "ibkr", 1L, fill("a", 10));
        assertThat(p.quarantine().hasIncidentFor("a")).isTrue();
        assertThat(p.quarantine().size()).isOne();
    }

    @Test
    void anIncidentReceiptCannotCollideWithAnEventIdHoweverItIsNamed() {
        // The namespaces are different stores, so an event id imitating a receipt is harmless.
        Pair p = Pair.create();
        String receipt = p.quarantine().recordIncident("a", Execution.TYPE_ID, "ibkr", 1L,
                                                       "conflict", fill("a", 11));
        p.hold(receipt, "a held event whose id looks exactly like that receipt");

        assertThat(p.quarantine().size()).isEqualTo(2);
        p.ledger().book(receipt, Execution.TYPE_ID, "ibkr", 1L, fill(receipt, 1));
        assertThat(p.quarantine().byReceipt(receipt).orElseThrow().kind())
                .as("the incident is untouched")
                .isEqualTo(Quarantine.Kind.INCIDENT);
    }

    @Test
    void heldAndIncidentsAreBothVisibleTogether() {
        Pair p = Pair.create();
        p.hold("ev-1", "waiting");
        p.quarantine().recordIncident("ev-2", Execution.TYPE_ID, "ibkr", 1L, "conflict",
                                      fill("ev-2", 5));

        assertThat(p.quarantine().size()).isEqualTo(2);
        assertThat(p.quarantine().entries()).extracting(Quarantine.Entry::kind)
                .as("held first, then incidents")
                .containsExactly(Quarantine.Kind.BLOCKED, Quarantine.Kind.INCIDENT);
    }

    @Test
    void theReturnedListsAreCopies() {
        Pair p = Pair.create();
        p.hold("ev-1", "waiting");
        p.quarantine().recordIncident("ev-2", Execution.TYPE_ID, "ibkr", 1L, "c", fill("ev-2", 5));
        p.quarantine().entries().clear();
        p.quarantine().held().clear();
        p.quarantine().incidents().clear();
        assertThat(p.quarantine().size()).isEqualTo(2);
    }
}
