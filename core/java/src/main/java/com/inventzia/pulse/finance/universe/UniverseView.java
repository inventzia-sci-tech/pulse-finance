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
package com.inventzia.pulse.finance.universe;

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.reference.BrokerMappings;
import com.inventzia.pulse.finance.reference.IdentifierMap;
import com.inventzia.pulse.finance.reference.TradingRestrictions;
import com.inventzia.pulse.finance.reference.UniverseSets;
import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;
import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;
import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Everything a client knows about the universe, kept current from the records a universe gateway
 * publishes: the one place to look up an instrument, what a broker or vendor calls it, which sets
 * it is in, and what may be traded.
 *
 * <ul>
 *   <li>{@link #instrument} and {@link #instruments}: the master, each with its asOfTime (when it
 *       last changed) and publicationTime (when this client learned of it);</li>
 *   <li>{@link #identifiers()}: names in other schemes, both ways (schema B);</li>
 *   <li>{@link #sets()}: universe membership as of now (schema C);</li>
 *   <li>{@link #restrictions()}: what may be traded (schema D);</li>
 *   <li>{@link #brokers()}: what a broker needs (schema E).</li>
 * </ul>
 *
 * <p>Applying a record follows each part's own rules, so a record the part refuses (a member with
 * no announced snapshot, a restriction older than the one in force) throws rather than being
 * absorbed. An instrument older than the one held is ignored, as the catalog ignores it.
 */
public final class UniverseView {

    private final Map<String, Instrument> instruments = new LinkedHashMap<>();
    private final IdentifierMap identifiers = new IdentifierMap();
    private final UniverseSets sets = new UniverseSets();
    private final TradingRestrictions restrictions = new TradingRestrictions();
    // Lenient: a client may subscribe to part of the universe, and then receives mappings for
    // instruments it never sees. The gateway has already checked the universe as a whole.
    private final BrokerMappings brokers = new BrokerMappings(List.of(), false);
    private long lastPublicationTime = Long.MIN_VALUE;

    /** Whether a record is one a universe gateway publishes. */
    public static boolean isUniverseRecord(Datum d) {
        return d instanceof Instrument || d instanceof InstrumentIdentifier || d instanceof Universe
               || d instanceof UniverseMember || d instanceof TradingRestriction
               || d instanceof BrokerMapping;
    }

    /** Apply a universe record. Returns false for anything else, which is left untouched. */
    public boolean apply(Datum d) {
        if (d instanceof Instrument i) {
            Instrument held = instruments.get(i.instrumentId());
            if (held == null || i.asOfTime() >= held.asOfTime()) {
                instruments.put(i.instrumentId(), i);
                brokers.addInstrument(i);
            }
        } else if (d instanceof InstrumentIdentifier r) {
            identifiers.accept(r);
        } else if (d instanceof Universe u) {
            sets.accept(u);
        } else if (d instanceof UniverseMember m) {
            sets.accept(m);
        } else if (d instanceof TradingRestriction r) {
            restrictions.accept(r);
        } else if (d instanceof BrokerMapping m) {
            brokers.accept(m);
        } else {
            return false;
        }
        lastPublicationTime = Math.max(lastPublicationTime, d.getDatumTime());
        return true;
    }

    /** An instrument by id. */
    public Optional<Instrument> instrument(String instrumentId) {
        return Optional.ofNullable(instruments.get(instrumentId));
    }

    /** Every instrument known, by id, in the order they arrived. */
    public Map<String, Instrument> instruments() {
        return Collections.unmodifiableMap(instruments);
    }

    /** Names in other schemes. */
    public IdentifierMap identifiers() {
        return identifiers;
    }

    /** Universe membership. */
    public UniverseSets sets() {
        return sets;
    }

    /** Trading restrictions. */
    public TradingRestrictions restrictions() {
        return restrictions;
    }

    /** Broker mappings. */
    public BrokerMappings brokers() {
        return brokers;
    }

    /** The instruments in a universe that this client knows: membership resolved to descriptions. */
    public List<Instrument> instrumentsIn(String universeId) {
        return sets.members(universeId).stream().map(instruments::get)
                   .filter(java.util.Objects::nonNull).toList();
    }

    /** The publication time of the latest record applied, or empty before the first. */
    public Optional<Long> lastPublicationTime() {
        return lastPublicationTime == Long.MIN_VALUE ? Optional.empty() : Optional.of(lastPublicationTime);
    }
}
