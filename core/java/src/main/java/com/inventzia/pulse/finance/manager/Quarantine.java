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
 * <h2>Two kinds, stored separately, and the separation is load-bearing</h2>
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

    // Insertion-ordered so triage sees events in arrival order, which is release order.
    private final Map<String, Entry> blocked = new LinkedHashMap<>();
    private final Map<String, Entry> incidents = new LinkedHashMap<>();
    private long incidentCounter;

    /**
     * Hold an event that is not bookable yet, unless it is already held.
     *
     * @return {@code true} if it was taken, {@code false} if this event id is already blocked.
     *         Reported rather than thrown: a feed redelivering a blocked event is normal, and
     *         holding it twice would make the quarantine's own count a lie
     */
    public boolean holdBlocked(String eventId, String typeId, String sourceId, long eventTime,
                               String reason, Datum payload) {
        Objects.requireNonNull(eventId, "eventId");
        Entry entry = new Entry(eventId, eventId, typeId, sourceId, eventTime, Kind.BLOCKED,
                                reason, payload);
        return blocked.putIfAbsent(eventId, entry) == null;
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
     * Whether this event id is currently blocked.
     *
     * <p>Asks only about {@code BLOCKED} entries, because that is the question callers mean: can
     * this event still be booked later. An incident is not waiting on anything.
     */
    public boolean isHeld(String eventId) {
        return blocked.containsKey(Objects.requireNonNull(eventId, "eventId"));
    }

    /** Whether any incident was recorded against this claimed event id. */
    public boolean hasIncidentFor(String claimedEventId) {
        Objects.requireNonNull(claimedEventId, "claimedEventId");
        return incidents.values().stream()
                .anyMatch(e -> e.claimedEventId().equals(claimedEventId));
    }

    /** One record by its receipt id, from either store. */
    public Optional<Entry> byReceipt(String receiptId) {
        Objects.requireNonNull(receiptId, "receiptId");
        Entry e = blocked.get(receiptId);
        return Optional.ofNullable(e != null ? e : incidents.get(receiptId));
    }

    /**
     * Stop blocking an event. Package-private: resolution is the manager's operation.
     *
     * <p>Deliberately not public, and deliberately unable to touch incidents. An earlier version
     * exposed a general {@code release}, which let a caller remove an entry and re-offer it, so a
     * failed retry silently lost the record of why it was blocked; and because conflicts were
     * stored under a derived event id, a successful booking could delete a conflict record it had
     * nothing to do with.
     */
    boolean releaseBlocked(String eventId) {
        return blocked.remove(Objects.requireNonNull(eventId, "eventId")) != null;
    }

    /** How many records are held, of both kinds. */
    public int size() {
        return blocked.size() + incidents.size();
    }

    /** Every record, blocked first then incidents, each in arrival order. A copy. */
    public List<Entry> entries() {
        List<Entry> all = new ArrayList<>(blocked.values());
        all.addAll(incidents.values());
        return all;
    }

    /** Only the entries a retry could clear. A copy, so a caller may retry while iterating. */
    public List<Entry> blockedEntries() {
        return new ArrayList<>(blocked.values());
    }

    /** Only the records needing a person. A copy. */
    public List<Entry> incidents() {
        return new ArrayList<>(incidents.values());
    }
}
