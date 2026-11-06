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
 * The quarantine's own contract, tested where it is observable.
 *
 * <p>Some of this cannot be reached through the manager, which is the point of testing it here. An
 * earlier manager-level test checked that a redelivered blocked event does not appear twice by
 * asserting the quarantine's size, which a {@code put} satisfies as well as a {@code putIfAbsent}:
 * overwriting keeps the count at one. The contract is really about what {@code holdBlocked}
 * returns and whether the first entry survives, and the manager ignores both.
 *
 * <p>The separation of blocked entries from incidents is tested here for the same reason: it is a
 * storage property, and the failures it prevents were both storage failures.
 */
class QuarantineTest {

    private static Execution fill(String eventId, long qty) {
        return new Execution(
                "alpha|book1|CL", 1_100L, eventId, "CL", "alpha", "book1", "ibkr",
                "BUY", qty, new BigDecimal("50"), "USD", "v-1",
                null, null, null, null, null, null, null, null, null);
    }

    private static boolean block(Quarantine q, String eventId, String reason) {
        return q.holdBlocked(eventId, Execution.TYPE_ID, "ibkr", 1_100L, reason, fill(eventId, 10));
    }

    // ------------------------------------------------------------------
    // Blocked entries
    // ------------------------------------------------------------------

    @Test
    void blockingReportsWhetherTheEventWasTaken() {
        Quarantine q = new Quarantine();
        assertThat(block(q, "ev-1", "instrument unknown")).isTrue();
        assertThat(block(q, "ev-1", "instrument unknown"))
                .as("a feed redelivering a blocked event is normal, and must be reported as a "
                    + "repeat rather than taken again")
                .isFalse();
        assertThat(q.size()).isOne();
    }

    @Test
    void theFirstReasonSurvivesARedelivery() {
        Quarantine q = new Quarantine();
        block(q, "ev-1", "original reason");
        block(q, "ev-1", "a later, different reason");

        assertThat(q.entries()).hasSize(1);
        assertThat(q.entries().get(0).reason()).isEqualTo("original reason");
    }

    @Test
    void aBlockedEntryIsStoredUnderItsOwnEventId() {
        // So that a successful booking can release it by event id, which is the only identity the
        // booking path has.
        Quarantine q = new Quarantine();
        block(q, "ev-1", "blocked");

        assertThat(q.isHeld("ev-1")).isTrue();
        assertThat(q.byReceipt("ev-1")).isPresent();
        assertThat(q.byReceipt("ev-1").orElseThrow().kind()).isEqualTo(Quarantine.Kind.BLOCKED);
    }

    @Test
    void releasingRemovesABlockedEntry() {
        Quarantine q = new Quarantine();
        block(q, "ev-1", "blocked");

        assertThat(q.releaseBlocked("ev-1")).isTrue();
        assertThat(q.isHeld("ev-1")).isFalse();
        assertThat(q.releaseBlocked("ev-1")).as("releasing twice is false, not an error").isFalse();
    }

    @Test
    void blockedEntriesArriveInArrivalOrderWhichIsReleaseOrder() {
        Quarantine q = new Quarantine();
        block(q, "ev-1", "first");
        block(q, "ev-2", "second");
        block(q, "ev-3", "third");

        assertThat(q.blockedEntries()).extracting(Quarantine.Entry::claimedEventId)
                .containsExactly("ev-1", "ev-2", "ev-3");
    }

    // ------------------------------------------------------------------
    // Incidents
    // ------------------------------------------------------------------

    @Test
    void everyIncidentGetsItsOwnRecordEvenUnderOneEventId() {
        // The measured failure this prevents: two conflicting payloads for one id collapsed into
        // a single record, so one of the two things needing reconciliation was simply lost.
        Quarantine q = new Quarantine();
        String first = q.recordIncident("a", Execution.TYPE_ID, "ibkr", 1L, "conflict 1",
                                        fill("a", 11));
        String second = q.recordIncident("a", Execution.TYPE_ID, "ibkr", 1L, "conflict 2",
                                         fill("a", 12));

        assertThat(first).isNotEqualTo(second);
        assertThat(q.size()).isEqualTo(2);
        assertThat(q.incidents()).extracting(Quarantine.Entry::reason)
                .containsExactly("conflict 1", "conflict 2");
        assertThat(q.incidents()).extracting(Quarantine.Entry::claimedEventId)
                .as("both still name the business identity they contend over")
                .containsExactly("a", "a");
    }

    @Test
    void anIncidentIsNotReleasableByEventId() {
        // The other measured failure: conflicts were stored under a key derived from the event id,
        // so a legitimate event whose id matched that derived form booked successfully and deleted
        // the conflict record on release. With separate stores it cannot be expressed.
        Quarantine q = new Quarantine();
        q.recordIncident("a", Execution.TYPE_ID, "ibkr", 1L, "conflict", fill("a", 11));

        assertThat(q.isHeld("a")).as("an incident is not blocked: nothing is waiting").isFalse();
        assertThat(q.releaseBlocked("a")).isFalse();
        assertThat(q.hasIncidentFor("a")).isTrue();
        assertThat(q.size()).isOne();
    }

    @Test
    void anIncidentReceiptCannotCollideWithAnEventIdHoweverItIsNamed()
    {
        // Including an event id that imitates a receipt. The two stores are separate, so the
        // receipt namespace and the event-id namespace cannot overlap at all.
        Quarantine q = new Quarantine();
        String receipt = q.recordIncident("a", Execution.TYPE_ID, "ibkr", 1L, "conflict",
                                          fill("a", 11));
        block(q, receipt, "a blocked event whose id looks exactly like that receipt");

        assertThat(q.size()).isEqualTo(2);
        assertThat(q.releaseBlocked(receipt)).isTrue();
        assertThat(q.byReceipt(receipt)).as("the incident is untouched").isPresent();
        assertThat(q.byReceipt(receipt).orElseThrow().kind())
                .isEqualTo(Quarantine.Kind.INCIDENT);
    }

    @Test
    void blockedAndIncidentsAreBothVisibleTogether() {
        Quarantine q = new Quarantine();
        block(q, "ev-1", "blocked");
        q.recordIncident("ev-2", Execution.TYPE_ID, "ibkr", 1L, "conflict", fill("ev-2", 5));

        assertThat(q.size()).isEqualTo(2);
        assertThat(q.entries()).extracting(Quarantine.Entry::kind)
                .as("blocked first, then incidents")
                .containsExactly(Quarantine.Kind.BLOCKED, Quarantine.Kind.INCIDENT);
        assertThat(q.blockedEntries()).hasSize(1);
        assertThat(q.incidents()).hasSize(1);
    }

    @Test
    void theReturnedListsAreCopies() {
        Quarantine q = new Quarantine();
        block(q, "ev-1", "blocked");
        q.recordIncident("ev-2", Execution.TYPE_ID, "ibkr", 1L, "conflict", fill("ev-2", 5));
        q.entries().clear();
        q.blockedEntries().clear();
        q.incidents().clear();
        assertThat(q.size()).as("a caller cannot empty the quarantine by clearing a view")
                .isEqualTo(2);
    }
}
