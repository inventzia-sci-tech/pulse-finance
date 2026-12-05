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
package com.inventzia.pulse.finance.reference;

import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The current membership of each universe, assembled from {@link Universe} and
 * {@link UniverseMember} records as they are published: what a component that needs "the
 * instruments in SP500 now" holds.
 *
 * <p>A snapshot is assembled privately and replaces the universe's current set only once all
 * {@code memberCount} members have arrived, so a reader never sees a half-delivered set, and an
 * instrument absent from the new snapshot has left. A header must precede its members, which is the
 * order {@link UniverseCsv.Contents#publicationOrder} gives; a member with no announced snapshot, a
 * member beyond the count, and a snapshot older than the one in force are refused rather than
 * guessed at.
 */
public final class UniverseSets {

    private record Pending(Universe header, Set<String> members) {}

    private final Map<String, Pending> pending = new HashMap<>();
    private final Map<String, Universe> currentHeader = new HashMap<>();
    private final Map<String, Set<String>> current = new HashMap<>();

    /** A snapshot is announced; its members follow. */
    public void accept(Universe u) {
        Objects.requireNonNull(u, "universe");
        if (u.memberCount() <= 0) {
            throw new IllegalArgumentException("universe " + u.universeId() + " announces "
                                               + u.memberCount() + " members; a snapshot has at least one");
        }
        Universe inForce = currentHeader.get(u.universeId());
        if (inForce != null && u.asOfTime() <= inForce.asOfTime()) {
            throw new IllegalArgumentException("universe " + u.universeId() + " snapshot at "
                    + u.asOfTime() + " is not newer than the one in force at " + inForce.asOfTime());
        }
        Pending open = pending.get(u.universeId());
        if (open != null) {
            throw new IllegalStateException("universe " + u.universeId() + " snapshot at "
                    + open.header().asOfTime() + " is still incomplete (" + open.members().size() + " of "
                    + open.header().memberCount() + " members) when the next is announced");
        }
        pending.put(u.universeId(), new Pending(u, new LinkedHashSet<>()));
    }

    /** One member of the snapshot being assembled; the last one puts the snapshot in force. */
    public void accept(UniverseMember m) {
        Objects.requireNonNull(m, "member");
        String expectedKey = UniverseCsv.memberKey(m.universeId(), m.instrumentId());
        if (!expectedKey.equals(m.memberKey())) {
            throw new IllegalArgumentException("memberKey '" + m.memberKey()
                                               + "' does not match its fields, which give '" + expectedKey + "'");
        }
        Pending open = pending.get(m.universeId());
        if (open == null || open.header().asOfTime() != m.asOfTime()) {
            throw new IllegalStateException("member " + m.memberKey() + " at " + m.asOfTime()
                                            + " belongs to no announced snapshot of " + m.universeId());
        }
        if (!open.members().add(m.instrumentId())) {
            throw new IllegalArgumentException("member " + m.memberKey() + " arrived twice");
        }
        if (open.members().size() == open.header().memberCount()) {
            pending.remove(m.universeId());
            currentHeader.put(m.universeId(), open.header());
            current.put(m.universeId(), Collections.unmodifiableSet(open.members()));
        }
    }

    /** The members of the snapshot in force, or empty if the universe has none yet. */
    public Set<String> members(String universeId) {
        return current.getOrDefault(universeId, Set.of());
    }

    /** Whether the instrument is in the universe's snapshot in force. */
    public boolean contains(String universeId, String instrumentId) {
        return members(universeId).contains(instrumentId);
    }

    /** The header of the snapshot in force. */
    public Optional<Universe> inForce(String universeId) {
        return Optional.ofNullable(currentHeader.get(universeId));
    }

    /** The universes an instrument is in now: the original's Index, Index_2, ... with no limit. */
    public Set<String> universesOf(String instrumentId) {
        Set<String> out = new TreeSet<>();
        current.forEach((u, members) -> { if (members.contains(instrumentId)) out.add(u); });
        return out;
    }

    /** The universes with a snapshot in force. */
    public Set<String> universes() {
        return new TreeSet<>(current.keySet());
    }
}
