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

import com.inventzia.pulse.data.datum.Datum;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Events that arrived, are real, and cannot be booked correctly yet.
 *
 * <p>The rule this exists to enforce: <b>an unresolvable event is held, never discarded and never
 * booked on a guess.</b> A fill whose instrument is unknown, a charge in an unexpected currency, a
 * void that needs replay machinery that does not exist: each is ordinary operational reality
 * rather than a defect, and each is worse than useless if dropped, because the position silently
 * stops matching the broker.
 *
 * <p><b>Held is not applied.</b> Receipt is tracked here, separately from the kernel's applied-id
 * set, and the two must not be conflated. A held event has consumed no event id, so when its
 * blocker clears it can be applied normally; and because the kernel never saw it, nothing in the
 * accounting has to be undone. This separation is why {@link #hold} reports a repeat rather than
 * holding the same event twice.
 *
 * <p><b>Not durable, and that is a blocker rather than a rough edge.</b> The agreed design requires
 * receipt and release to be journalled, so a restart cannot lose held events or release one twice.
 * The journal does not exist, so entries live in memory and a restart loses them.
 *
 * <p>An earlier version of this note said the cost was bounded because "a held event is one the
 * feed can usually redeliver". That is not a durability guarantee, and it was too comfortable a
 * way to describe the gap. Redelivery depends on a venue's resend window, which the retention
 * discussion (D4d) already concluded we cannot assume anything about without a stated contract. So
 * the honest position is: losing the quarantine loses events that were real, were received, and
 * were never booked, and nothing in the accounting records that they existed. What remains true is
 * narrower, that nothing already booked is corrupted by the loss, since by definition nothing here
 * was applied. Until the journal lands, this class is scaffolding adequate for development and not
 * for reliable live recovery (D4b).
 *
 * <p><b>Clockless, like the kernel.</b> An entry records the event's own time, not the moment it
 * was held, because this class has no clock and should not acquire one: a dispatch timestamp
 * belongs to whatever wraps the manager in an engine.
 *
 * <p>Not thread-safe: owned by one manager on one dispatch thread.
 */
public final class Quarantine {

    /**
     * One held event, with enough context to triage it without the original feed.
     *
     * @param eventId   the event's own id, which is <em>not</em> applied
     * @param typeId    the datum type, so a reader can tell a missing fill from a missing charge
     * @param sourceId  which source sent it, since an external id means nothing without its scope
     * @param eventTime the event's own business time. See the class note on clocks
     * @param reason    what blocks it, in terms someone can act on
     * @param payload   the event itself, so resolution needs nothing else
     */
    public record Entry(String eventId, String typeId, String sourceId, long eventTime,
                        String reason, Datum payload) {
        public Entry {
            Objects.requireNonNull(eventId, "eventId");
            Objects.requireNonNull(typeId, "typeId");
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(payload, "payload");
        }
    }

    // Insertion-ordered so triage sees events in the order they arrived, which is the order they
    // would be released in.
    private final Map<String, Entry> byEventId = new LinkedHashMap<>();

    /**
     * Hold an event, unless it is already held.
     *
     * @return {@code true} if it was taken, {@code false} if this event id is already held.
     *         Reported rather than thrown: a feed redelivering a blocked event is normal, and
     *         holding it twice would make the quarantine's own count a lie
     */
    public boolean hold(Entry entry) {
        Objects.requireNonNull(entry, "entry");
        return byEventId.putIfAbsent(entry.eventId(), entry) == null;
    }

    /** Whether this event id is currently held. Distinct from the kernel's {@code hasApplied}. */
    public boolean isHeld(String eventId) {
        return byEventId.containsKey(Objects.requireNonNull(eventId, "eventId"));
    }

    /**
     * Stop holding an event. Package-private: resolution is the manager's operation.
     *
     * <p>Deliberately not public. An earlier version exposed this, which let a caller remove an
     * entry and then re-offer it, so a failed retry silently lost the record of why it was
     * blocked. Worse, nothing tied removal to a successful booking, so a redelivered event could
     * be applied while still showing as held. Both are the manager's job to keep consistent, via
     * {@code PositionManager.retry}, so the only way to empty an entry is through code that also
     * knows whether the booking succeeded.
     *
     * @return the entry, or empty if it was not held
     */
    java.util.Optional<Entry> release(String eventId) {
        return java.util.Optional.ofNullable(
                byEventId.remove(Objects.requireNonNull(eventId, "eventId")));
    }

    /** How many events are held. */
    public int size() {
        return byEventId.size();
    }

    /** The held events, in arrival order. A copy: the caller cannot mutate the quarantine. */
    public List<Entry> entries() {
        return new ArrayList<>(byEventId.values());
    }
}
