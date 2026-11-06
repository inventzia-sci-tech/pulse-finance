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
import java.util.Optional;

/**
 * Events that arrived, are real, and cannot be booked correctly yet.
 *
 * <p>The rule this exists to enforce: <b>an unresolvable event is held, never discarded and never
 * booked on a guess.</b> A fill whose instrument is unknown, a charge in an unexpected currency, a
 * void needing replay machinery that does not exist: each is ordinary operational reality rather
 * than a defect, and each is worse than useless if dropped, because the position silently stops
 * matching the broker.
 *
 * <h2>A view over the ledger, plus the incidents it cannot hold</h2>
 *
 * <p>Held-ness is not stored here. {@link EventLedger} is the one record of what happened to every
 * received event, so {@link #isHeld} and {@link #held} read from it: an event cannot be held here
 * and booked there, because there is only one there. What this class still owns is the incident
 * store, because an incident's event id is exactly what is in doubt and so cannot key it.
 *
 * <h2>Two kinds, and the separation is load-bearing</h2>
 *
 * <p>{@link Kind#BLOCKED} is an event that could not be booked <em>yet</em>. It is keyed by its own
 * event id, so a feed redelivering it does not pile up records, it is retryable, and a successful
 * booking releases it.
 *
 * <p>{@link Kind#INCIDENT} is an event that cannot be booked <em>at all</em> without a person: a
 * payload conflicting with one already seen under the same id, or an event with no usable identity.
 * Each occurrence gets its own generated receipt id, is never retried automatically, and is never
 * released by a booking.
 *
 * <p>They live in separate maps, which is deliberate rather than tidy. An earlier version stored a
 * conflict under {@code eventId + "#conflict"}, and both of that choice's failures were measured:
 * two different conflicting payloads for one id collapsed into a single record, losing one of the
 * two things needing reconciliation; and a legitimate event whose id happened to be
 * {@code "a#conflict"} booked successfully and, on release, deleted the conflict record belonging
 * to {@code "a"}. Any scheme that derives a receipt from an event id has some version of that
 * second bug. With two maps and generated receipts it cannot be expressed.
 *
 * <p><b>Held is not applied.</b> Receipt is tracked here, separately from the kernel's applied-id
 * set. A held event has consumed no event id, so when its blocker clears it applies normally, and
 * because the kernel never saw it, nothing in the accounting has to be undone.
 *
 * <p><b>Not durable, and that is a blocker rather than a rough edge.</b> The agreed design requires
 * receipt and release to be journalled, so a restart cannot lose held events or release one twice.
 * The journal does not exist, so entries live in memory and a restart loses them. Losing them loses
 * events that were real, were received, and were never booked, with nothing in the accounting
 * recording that they existed. What remains true is narrower: nothing already booked is corrupted,
 * since by definition nothing here was applied. Until the journal lands this is scaffolding
 * adequate for development and not for reliable live recovery (D4b).
 *
 * <p><b>Clockless, like the kernel.</b> An entry records the event's own time, not the moment it
 * was held: a dispatch timestamp belongs to whatever wraps the manager in an engine.
 *
 * <p>Not thread-safe: owned by one manager on one dispatch thread.
 */
public final class Quarantine {

    /** Why an entry is here, and therefore how it may leave. */
    public enum Kind {
        /** Not bookable yet. Retryable, and released by a successful booking. */
        BLOCKED,
        /** Not bookable without a person. Never retried automatically, never auto-released. */
        INCIDENT
    }

    /**
     * One held event, with enough context to triage it without the original feed.
     *
     * @param receiptId      this record's own identity, which is how it is stored. For a
     *                       {@code BLOCKED} entry it is the event id; for an {@code INCIDENT} it
     *                       is generated, because the event id is exactly what is in doubt
     * @param claimedEventId the event id the payload carried, which for an incident may be
     *                       blank, duplicated or otherwise unusable. Kept separate from the
     *                       receipt so a conflicting pair can both be retained while still
     *                       naming the business identity they contend over
     * @param typeId         the datum type, so a reader can tell a missing fill from a charge
     * @param sourceId       which source sent it: an external id means nothing without its scope
     * @param eventTime      the event's own business time. See the class note on clocks
     * @param reason         what blocks it, in terms someone can act on
     * @param payload        the event itself, so resolution needs nothing else
     */
    public record Entry(String receiptId, String claimedEventId, String typeId, String sourceId,
                        long eventTime, Kind kind, String reason, Datum payload) {
        public Entry {
            Objects.requireNonNull(receiptId, "receiptId");
            Objects.requireNonNull(typeId, "typeId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(payload, "payload");
            claimedEventId = claimedEventId == null ? "" : claimedEventId;
        }

        /** Kept for the tests and callers that predate receipt ids. */
        public String eventId() {
            return claimedEventId;
        }
    }

    private final EventLedger ledger;
    // Insertion-ordered so triage sees incidents in the order they were recorded.
    private final Map<String, Entry> incidents = new LinkedHashMap<>();
    private long incidentCounter;

    Quarantine(EventLedger ledger) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
    }

    private static Entry blockedEntryOf(EventLedger.Entry e) {
        return new Entry(e.eventId(), e.eventId(), e.typeId(), e.sourceId(), e.eventTime(),
                         Kind.BLOCKED, e.detail(), e.payload());
    }

    /**
     * Record an event that needs a person, under its own receipt id.
     *
     * <p>Always a new record: two conflicting payloads under one event id are two things to
     * reconcile, not one.
     *
     * @param claimedEventId the id the payload carried, which may be blank or already in use
     * @return the generated receipt id
     */
    public String recordIncident(String claimedEventId, String typeId, String sourceId,
                                 long eventTime, String reason, Datum payload) {
        String receiptId = "incident/" + (++incidentCounter);
        incidents.put(receiptId, new Entry(receiptId, claimedEventId, typeId, sourceId, eventTime,
                                           Kind.INCIDENT, reason, payload));
        return receiptId;
    }

    /**
     * Whether this event is currently held, read from the ledger.
     *
     * <p>Asks only about held events, because that is the question callers mean: can this event
     * still be booked later. An incident is not waiting on anything.
     */
    public boolean isHeld(String eventId) {
        return ledger.isHeld(eventId);
    }

    /** Whether any incident was recorded against this claimed event id. */
    public boolean hasIncidentFor(String claimedEventId) {
        Objects.requireNonNull(claimedEventId, "claimedEventId");
        return incidents.values().stream()
                .anyMatch(e -> e.claimedEventId().equals(claimedEventId));
    }

    /**
     * One record by its receipt id.
     *
     * <p>A held event's receipt is its event id, and the ledger is consulted for it; an incident's
     * is generated. Nothing can be both, because the two namespaces are different stores.
     */
    public Optional<Entry> byReceipt(String receiptId) {
        Objects.requireNonNull(receiptId, "receiptId");
        Entry incident = incidents.get(receiptId);
        if (incident != null) return Optional.of(incident);
        return ledger.entry(receiptId)
                .filter(e -> e.state() == EventState.HELD)
                .map(Quarantine::blockedEntryOf);
    }

    /** How many records are held, of both kinds. */
    public int size() {
        return ledger.countInState(EventState.HELD) + incidents.size();
    }

    /** Every record, held first then incidents, each in arrival order. A copy. */
    public List<Entry> entries() {
        List<Entry> all = new ArrayList<>(held());
        all.addAll(incidents.values());
        return all;
    }

    /** Only the entries a retry could clear. A copy, so a caller may retry while iterating. */
    public List<Entry> held() {
        List<Entry> out = new ArrayList<>();
        for (EventLedger.Entry e : ledger.inState(EventState.HELD)) {
            out.add(blockedEntryOf(e));
        }
        return out;
    }

    /** @deprecated use {@link #held()}; the name predates the ledger owning held-ness. */
    @Deprecated
    public List<Entry> blockedEntries() {
        return held();
    }

    /** Only the records needing a person. A copy. */
    public List<Entry> incidents() {
        return new ArrayList<>(incidents.values());
    }
}
