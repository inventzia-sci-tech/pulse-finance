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

import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The original's per-pseudonym bijective maps, rebuilt from {@link InstrumentIdentifier} records:
 * what an adapter holds to translate between an instrument and the name it goes by in one scheme.
 *
 * <ul>
 *   <li>{@link #valueOf}: instrument to name, for sending, the original's
 *       {@code getExternalPseudonymFromIdentifierPsudonymAndInternalId};</li>
 *   <li>{@link #instrumentOf}: name to instrument, for receiving, the original's
 *       {@code getInternalIdFromIdentifierPsudonymAndExternalPseudonym}.</li>
 * </ul>
 *
 * <p>Records are accepted in order; a later record for the same instrument and scheme replaces the
 * earlier value, as keyed routing would. A record whose value already names a different instrument
 * in the scheme is refused, so the map stays bijective whatever order records arrive in.
 */
public final class IdentifierMap {

    private final Map<String, Map<String, String>> valueByInstrument = new HashMap<>();
    private final Map<String, Map<String, String>> instrumentByValue = new HashMap<>();

    /** A map holding the given records, applied in order. */
    public static IdentifierMap of(Collection<InstrumentIdentifier> records) {
        IdentifierMap m = new IdentifierMap();
        records.forEach(m::accept);
        return m;
    }

    /** Apply one record, replacing this instrument's earlier value in the scheme. */
    public void accept(InstrumentIdentifier r) {
        Objects.requireNonNull(r, "identifier");
        List<String> v = IdentifierRules.violations(r);
        if (!v.isEmpty()) throw new IllegalArgumentException("identifier " + r.identifierKey()
                                                             + ": " + String.join("; ", v));
        Map<String, String> forward = valueByInstrument.computeIfAbsent(r.scheme(), s -> new HashMap<>());
        Map<String, String> back = instrumentByValue.computeIfAbsent(r.scheme(), s -> new HashMap<>());
        String owner = back.get(r.value());
        if (owner != null && !owner.equals(r.instrumentId())) {
            throw new IllegalArgumentException(r.scheme() + " '" + r.value() + "' already names "
                    + owner + ", so it cannot also name " + r.instrumentId());
        }
        String previous = forward.put(r.instrumentId(), r.value());
        if (previous != null) back.remove(previous);
        back.put(r.value(), r.instrumentId());
    }

    /** The instrument's name in the scheme, if it has one. */
    public Optional<String> valueOf(String scheme, String instrumentId) {
        return Optional.ofNullable(valueByInstrument.getOrDefault(scheme, Map.of()).get(instrumentId));
    }

    /** The instrument a name in the scheme refers to, if any. */
    public Optional<String> instrumentOf(String scheme, String value) {
        return Optional.ofNullable(instrumentByValue.getOrDefault(scheme, Map.of()).get(value));
    }

    /** The schemes any record has used. */
    public Set<String> schemes() {
        return new TreeSet<>(valueByInstrument.keySet());
    }

    /**
     * The instruments, of those given, with no name in the scheme: what an adapter checks at
     * startup, so a missing identifier stops the run before the first order rather than producing
     * a warning on it, as the original did.
     */
    public Set<String> missing(String scheme, Collection<String> instrumentIds) {
        Map<String, String> forward = valueByInstrument.getOrDefault(scheme, Map.of());
        Set<String> out = new TreeSet<>();
        for (String id : instrumentIds) if (!forward.containsKey(id)) out.add(id);
        return out;
    }

    /** Refuse unless every given instrument has a name in the scheme. */
    public void requireComplete(String scheme, Collection<String> instrumentIds) {
        Set<String> gap = missing(scheme, instrumentIds);
        if (!gap.isEmpty()) {
            throw new IllegalStateException(gap.size() + " instrument(s) have no " + scheme
                                            + " identifier: " + gap);
        }
    }
}
