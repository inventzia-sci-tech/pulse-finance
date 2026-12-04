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
 * The single record of what happened to every event this manager received.
 *
 * <p>One entry per event id, carrying its {@link EventState}, the payload it arrived with, and for
 * a held event the reason it is waiting. It replaces four structures that each held part of the
 * answer: a map of received payloads for conflict detection, a set of applied ids, the quarantine's
 * blocked store, and a publish-failure counter in the actor. Those four could disagree, and twice
 * did.
 *
 * <h2>The payload is kept, and why</h2>
 *
 * <p>Conflict detection compares an arriving payload against the one already seen under that id,
 * so every received event's payload must be retained, booked ones included. That is also what lets
 * a held event be retried without the caller having to keep it. It grows with the event stream,
 * which is the memory cost of D4d's v1 decision to prune nothing; bounding it needs the source
 * sequence or redelivery contract that decision named.
 *
 * <h2>Transitions are checked, not assumed</h2>
 *
 * <p>{@code HELD -> BOOKED -> PUBLISHED}, forwards only. A transition that would move backwards, or
 * publish something never booked, throws: that is a defect in this package rather than anything a
 * feed can cause, and silently permitting it would recreate the inconsistencies this class exists
 * to prevent.
 *
 * <p><b>Not durable.</b> Like the quarantine it absorbs, this lives in memory and a restart loses
 * it. That matters more now, not less: it is the record of which bookings were announced, so after
 * a restart nothing knows which subscribers are behind. It belongs in the checkpoint alongside the
 * applied-event ids, which is why the agreed next step pairs the journal with the manager
 * checkpoint rather than doing either alone (D4b).
 *
 * <p>Not thread-safe: owned by one manager on one dispatch thread.
 */
public final class EventLedger {

    /**
     * What is known about one received event.
     *
     * @param eventId   its deduplication identity
     * @param typeId    the datum type, so a reader can tell a missing fill from a charge
     * @param sourceId  which source sent it: an external id means nothing without its scope
     * @param eventTime the event's own business time, never a clock reading
     * @param state     where it has got to
     * @param detail    why it is held, when it is; empty otherwise
     * @param payload   the event itself, so a retry or a comparison needs nothing else
     * @param bookedSeq the order it was applied in, across every position: the order a rebuild
     *                  replays (D7). Null if it was never booked, and for history recorded before
     *                  version-5 checkpoints, whose order is not known
     */
    public record Entry(String eventId, String typeId, String sourceId, long eventTime,
                        EventState state, String detail, Datum payload, Long bookedSeq) {
        public Entry {
            Objects.requireNonNull(eventId, "eventId");
            Objects.requireNonNull(typeId, "typeId");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(payload, "payload");
            detail = detail == null ? "" : detail;
        }
    }

    // Insertion-ordered, so a listing reads in arrival order, which is also retry order.
    private final Map<String, Entry> byEventId = new LinkedHashMap<>();

    /** The last booking sequence issued. Application order, which arrival order is not. */
    private long lastSeq;

    /**
     * Record an event as held, or update why an already-held one still is.
     *
     * @return {@code true} if this is the first time it has been held
     * @throws IllegalStateException if it has already been booked, which would mean the manager
     *         quarantined something it had applied
     */
    public boolean hold(String eventId, String typeId, String sourceId, long eventTime,
                        String reason, Datum payload) {
        Entry existing = byEventId.get(Objects.requireNonNull(eventId, "eventId"));
        if (existing != null && existing.state() != EventState.HELD) {
            throw new IllegalStateException(
                    "event '" + eventId + "' is " + existing.state() + " and cannot become HELD: "
                    + "an event that has been booked must not be quarantined, or it would be both "
                    + "applied and waiting. This is a defect in the manager, not bad input.");
        }
        if (existing != null) {
            return false;        // already held; the first reason is the original diagnosis
        }
        byEventId.put(eventId, new Entry(eventId, typeId, sourceId, eventTime, EventState.HELD,
                                         reason, payload, null));
        return true;
    }

    /**
     * Record an event as booked, whether or not it was held first.
     *
     * @throws IllegalStateException if it was already published, which would mean a second
     *         booking of an announced event
     */
    public void book(String eventId, String typeId, String sourceId, long eventTime,
                     Datum payload) {
        Entry existing = byEventId.get(Objects.requireNonNull(eventId, "eventId"));
        if (existing != null && existing.state() == EventState.PUBLISHED) {
            throw new IllegalStateException(
                    "event '" + eventId + "' is already PUBLISHED and cannot be booked again");
        }
        if (existing != null && existing.state() == EventState.VOIDED) {
            throw new IllegalStateException(
                    "event '" + eventId + "' is VOIDED and cannot be booked: a voided event stays "
                    + "excluded, and a redelivery of it is a duplicate");
        }
        Long seq = existing != null && existing.bookedSeq() != null ? existing.bookedSeq() : ++lastSeq;
        byEventId.put(eventId, new Entry(eventId, typeId, sourceId, eventTime, EventState.BOOKED,
                                         "", payload, seq));
    }

    /**
     * Record that an event is voided (D7), keeping it and its payload.
     *
     * <p>From {@code BOOKED} or {@code PUBLISHED}, once replay has excluded it; from {@code HELD},
     * when the event was never booked. An event never received is recorded voided on arrival with
     * {@link #voidOnArrival}.
     *
     * @return {@code false} if it was already voided
     */
    public boolean markVoided(String eventId) {
        Entry e = byEventId.get(Objects.requireNonNull(eventId, "eventId"));
        if (e == null) {
            throw new IllegalStateException("cannot void event '" + eventId + "': never received");
        }
        if (e.state() == EventState.VOIDED) {
            return false;
        }
        byEventId.put(eventId, new Entry(e.eventId(), e.typeId(), e.sourceId(), e.eventTime(),
                                         EventState.VOIDED, "", e.payload(), e.bookedSeq()));
        return true;
    }

    /** Record an event that arrives after the void cancelling it: voided, never booked. */
    public void voidOnArrival(String eventId, String typeId, String sourceId, long eventTime,
                              Datum payload) {
        byEventId.put(Objects.requireNonNull(eventId, "eventId"),
                      new Entry(eventId, typeId, sourceId, eventTime, EventState.VOIDED,
                                "voided before it arrived", payload, null));
    }

    /**
     * Move a booked event to another position in application order: a replacement taking the slot
     * of the event it corrects (D7).
     */
    public void reorder(String eventId, long seq) {
        Entry e = byEventId.get(Objects.requireNonNull(eventId, "eventId"));
        if (e == null || e.bookedSeq() == null) {
            throw new IllegalStateException("cannot reorder event '" + eventId + "': not booked");
        }
        byEventId.put(eventId, new Entry(e.eventId(), e.typeId(), e.sourceId(), e.eventTime(),
                                         e.state(), e.detail(), e.payload(), seq));
    }

    /** Restore an entry exactly as a checkpoint recorded it. */
    public void restore(Entry entry) {
        byEventId.put(entry.eventId(), entry);
        if (entry.bookedSeq() != null) {
            lastSeq = Math.max(lastSeq, entry.bookedSeq());
        }
    }

    /**
     * Record that a booked event has been announced.
     *
     * @return {@code true} if this moved it from {@code BOOKED}; {@code false} if it was already
     *         {@code PUBLISHED}, which a republication of a retained update legitimately is
     * @throws IllegalStateException if it is unknown or still held, since announcing a position
     *         point for something never applied would describe state that does not exist
     */
    public boolean markPublished(String eventId) {
        Entry existing = byEventId.get(Objects.requireNonNull(eventId, "eventId"));
        if (existing == null) {
            throw new IllegalStateException(
                    "cannot publish event '" + eventId + "': it was never received");
        }
        if (existing.state() == EventState.HELD) {
            throw new IllegalStateException(
                    "cannot publish event '" + eventId + "': it is HELD, so nothing was booked "
                    + "and there is no position point to announce");
        }
        if (existing.state() == EventState.PUBLISHED || existing.state() == EventState.VOIDED) {
            return false;        // a voided event's point is never announced
        }
        byEventId.put(eventId, new Entry(existing.eventId(), existing.typeId(),
                                         existing.sourceId(), existing.eventTime(),
                                         EventState.PUBLISHED, "", existing.payload(),
                                         existing.bookedSeq()));
        return true;
    }

    /** Where an event has got to, or empty if it was never received. */
    public Optional<EventState> stateOf(String eventId) {
        return entry(eventId).map(Entry::state);
    }

    /** The full record for an event, or empty if it was never received. */
    public Optional<Entry> entry(String eventId) {
        return Optional.ofNullable(byEventId.get(Objects.requireNonNull(eventId, "eventId")));
    }

    /** The payload an event arrived with, for comparing a redelivery against it. */
    public Optional<Datum> payloadOf(String eventId) {
        return entry(eventId).map(Entry::payload);
    }

    /**
     * Whether this event is settled: booked, announced, or voided. A redelivery of any of them is a
     * duplicate; only a held event can still be applied.
     */
    public boolean isBooked(String eventId) {
        return stateOf(eventId).filter(s -> s != EventState.HELD).isPresent();
    }

    /** Whether this event is currently applied to the books: booked or announced, not voided. */
    public boolean isInBooks(String eventId) {
        return stateOf(eventId)
                .filter(s -> s == EventState.BOOKED || s == EventState.PUBLISHED).isPresent();
    }

    /** Whether this event is waiting on something. */
    public boolean isHeld(String eventId) {
        return stateOf(eventId).filter(s -> s == EventState.HELD).isPresent();
    }

    /** Every entry in one state, in arrival order. A copy, so a caller may act while iterating. */
    public List<Entry> inState(EventState state) {
        Objects.requireNonNull(state, "state");
        List<Entry> found = new ArrayList<>();
        for (Entry e : byEventId.values()) {
            if (e.state() == state) found.add(e);
        }
        return found;
    }

    /** How many entries are in one state. */
    public int countInState(EventState state) {
        return inState(state).size();
    }

    /** Every entry, in arrival order. A copy. */
    public List<Entry> entries() {
        return new ArrayList<>(byEventId.values());
    }

    /** How many events have been received, in any state. */
    public int size() {
        return byEventId.size();
    }
}
