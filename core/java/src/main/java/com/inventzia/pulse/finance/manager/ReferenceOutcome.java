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

import java.util.List;
import java.util.Objects;

/**
 * What became of a published instrument description, including what it unblocked.
 *
 * <p>The released results are here because <b>the release must happen at the same point in the
 * sequence whether the events arrive live or are replayed</b>, and that forced it into the manager.
 * It used to live in the actor, which released on instrument arrival while a restore released only
 * after the whole journal had replayed. The measured consequence: a held buy, an instrument
 * arrival, a sell and another buy gave realised PnL of +50 live and -50 after restore, with
 * identical final quantities, because the sell met a position in one ordering and an empty tracker
 * in the other.
 *
 * <p>So the manager releases, and hands back what it released; whoever owns a topic publishes those.
 * The actor can no longer get this wrong by releasing at a different moment, because it no longer
 * decides the moment.
 *
 * @param effective whether this description became the one in force
 * @param released  the outcome of re-offering each event that was waiting on this instrument, in
 *                  the order they were held. Empty when nothing was waiting
 */
public record ReferenceOutcome(boolean effective, List<IngestionResult> released) {

    public ReferenceOutcome {
        released = released == null ? List.of() : List.copyOf(released);
    }

    static ReferenceOutcome of(boolean effective, List<IngestionResult> released) {
        return new ReferenceOutcome(effective, Objects.requireNonNullElse(released, List.of()));
    }

    /** How many waiting events this description let through. */
    public long appliedCount() {
        return released.stream().filter(IngestionResult::wasApplied).count();
    }
}
