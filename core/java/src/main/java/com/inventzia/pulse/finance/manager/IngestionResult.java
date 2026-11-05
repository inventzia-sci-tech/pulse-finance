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

import java.util.Objects;

/**
 * What became of one event offered to a {@link PositionManager}.
 *
 * <p>Three outcomes, and the distinction between the last two is the one that matters
 * operationally: a duplicate is expected and harmless, while a quarantined event is work someone
 * has to do. Neither is a failure of the manager, which is why neither throws.
 *
 * @param kind   what happened
 * @param detail why, in terms a person triaging a quarantine can act on. Empty for an applied
 *               event, since there is nothing to explain
 */
public record IngestionResult(Kind kind, String detail) {

    public enum Kind {
        /** Booked into a tracker. The accounting moved. */
        APPLIED,
        /**
         * Already applied, recognised by its event id and ignored (D4a).
         *
         * <p>Reported rather than silently dropped so a caller can tell a redelivery from a new
         * event, which is the difference between a healthy feed and a double-counted one.
         */
        IGNORED_DUPLICATE,
        /**
         * Held, unbooked, because it cannot be applied correctly yet.
         *
         * <p>Never because the event is malformed in a way worth crashing over: external input is
         * not a defect, and the manager's contract is that a real event is never discarded for
         * being inconvenient. See {@link Quarantine}.
         */
        QUARANTINED
    }

    public IngestionResult {
        Objects.requireNonNull(kind, "kind");
        detail = detail == null ? "" : detail;
    }

    static IngestionResult applied() {
        return new IngestionResult(Kind.APPLIED, "");
    }

    static IngestionResult duplicate(String eventId) {
        return new IngestionResult(Kind.IGNORED_DUPLICATE, "event id already applied: " + eventId);
    }

    static IngestionResult quarantined(String reason) {
        return new IngestionResult(Kind.QUARANTINED, reason);
    }

    public boolean wasApplied() {
        return kind == Kind.APPLIED;
    }
}
