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
 * What became of a quote offered to a {@link PositionManager}.
 *
 * <p>Deliberately not an {@link IngestionResult}. That type's constructor requires an applied
 * result to carry a {@link PositionUpdate}, and a quote books nothing, so a quote cannot even be
 * expressed as an ingestion outcome. "A quote changes valuation, not booked cost" is therefore a
 * property of the types rather than a convention someone has to remember.
 *
 * <p><b>A rejected quote is not retained, and that asymmetry with a fill is deliberate.</b> The
 * quarantine is keyed by event id and a quote has none, because nothing deduplicates it. More to
 * the point, a quote is superseded by the next one: dropping a malformed quote loses an observation
 * that will be replaced within moments, where dropping a fill loses a unique fact that can never be
 * recovered. Reported, so a persistently rejected feed is visible.
 */
public record MarkResult(Kind kind, String detail) {

    public enum Kind {
        /** The instrument is now marked at this quote's mid. */
        ACCEPTED,
        /** Ignored: the held mark is at or after this quote's time, so nothing changed. */
        SUPERSEDED,
        /** Not usable as a mark: one-sided, unknown instrument, or the wrong currency. */
        REJECTED
    }

    public MarkResult {
        Objects.requireNonNull(kind, "kind");
        detail = detail == null ? "" : detail;
    }

    static MarkResult accepted() {
        return new MarkResult(Kind.ACCEPTED, "");
    }

    static MarkResult superseded(String detail) {
        return new MarkResult(Kind.SUPERSEDED, detail);
    }

    static MarkResult rejected(String detail) {
        return new MarkResult(Kind.REJECTED, detail);
    }

    public boolean wasAccepted() {
        return kind == Kind.ACCEPTED;
    }
}
