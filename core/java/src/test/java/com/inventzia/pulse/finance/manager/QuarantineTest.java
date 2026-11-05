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
 * <p>These exist because a manager-level test could not see them. {@link PositionManagerTest}
 * checked that a redelivered blocked event does not appear twice by asserting the quarantine's
 * size, which a {@code put} satisfies just as well as a {@code putIfAbsent}: overwriting keeps the
 * count at one. The difference is whether {@link Quarantine#hold} reports the repeat and whether
 * the first entry survives, and neither is visible through the manager, which ignores the return
 * value. Tested here instead of weakening the contract to what the manager happens to use.
 */
class QuarantineTest {

    private static Execution anyFill(String eventId) {
        return new Execution(
                "alpha|book1|CL", 1_100L, eventId, "CL", "alpha", "book1", "ibkr",
                "BUY", 10L, new BigDecimal("50"), "USD", "v-1",
                null, null, null, null, null, null, null, null, null);
    }

    private static Quarantine.Entry entry(String eventId, String reason) {
        return new Quarantine.Entry(eventId, Execution.TYPE_ID, "ibkr", 1_100L, reason,
                                    anyFill(eventId));
    }

    @Test
    void holdingReportsWhetherTheEventWasTaken() {
        Quarantine q = new Quarantine();
        assertThat(q.hold(entry("ev-1", "instrument unknown"))).isTrue();
        assertThat(q.hold(entry("ev-1", "instrument unknown")))
                .as("a feed redelivering a blocked event is normal, and must be reported as a "
                    + "repeat rather than taken again")
                .isFalse();
        assertThat(q.size()).isOne();
    }

    @Test
    void theFirstReasonSurvivesARedelivery() {
        // Why putIfAbsent rather than put: the reason recorded first is the one that explains why
        // the event stopped, and a later redelivery must not quietly rewrite the triage trail.
        Quarantine q = new Quarantine();
        q.hold(entry("ev-1", "original reason"));
        q.hold(entry("ev-1", "a later, different reason"));

        assertThat(q.entries()).hasSize(1);
        assertThat(q.entries().get(0).reason()).isEqualTo("original reason");
    }

    @Test
    void releasingReturnsTheEntryAndRemovesIt() {
        Quarantine q = new Quarantine();
        q.hold(entry("ev-1", "blocked"));

        assertThat(q.release("ev-1")).isPresent();
        assertThat(q.isHeld("ev-1")).isFalse();
        assertThat(q.size()).isZero();
        assertThat(q.release("ev-1")).as("releasing twice is empty, not an error").isEmpty();
    }

    @Test
    void entriesArriveInArrivalOrderWhichIsReleaseOrder() {
        Quarantine q = new Quarantine();
        q.hold(entry("ev-1", "first"));
        q.hold(entry("ev-2", "second"));
        q.hold(entry("ev-3", "third"));

        assertThat(q.entries()).extracting(Quarantine.Entry::eventId)
                .containsExactly("ev-1", "ev-2", "ev-3");
    }

    @Test
    void theReturnedListIsACopy() {
        Quarantine q = new Quarantine();
        q.hold(entry("ev-1", "blocked"));
        q.entries().clear();
        assertThat(q.size()).as("a caller cannot empty the quarantine by clearing its view").isOne();
    }
}
