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

import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;
import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;
import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;

import java.util.List;

/** The topics a universe is published on, one per record type. */
public record UniverseTopics(Topic<Instrument> instruments, Topic<InstrumentIdentifier> identifiers,
                             Topic<BrokerMapping> brokerMappings, Topic<Universe> universes,
                             Topic<UniverseMember> universeMembers,
                             Topic<TradingRestriction> restrictions) {

    /** The standard names, under {@code reference.}. */
    public static UniverseTopics defaults() {
        return new UniverseTopics(
                new Topic<>("reference.instruments", Instrument.class),
                new Topic<>("reference.identifiers", InstrumentIdentifier.class),
                new Topic<>("reference.brokerMappings", BrokerMapping.class),
                new Topic<>("reference.universes", Universe.class),
                new Topic<>("reference.universeMembers", UniverseMember.class),
                new Topic<>("reference.restrictions", TradingRestriction.class));
    }

    /** All six, in publication order. */
    public List<Topic<?>> all() {
        return List.of(instruments, identifiers, brokerMappings, universes, universeMembers, restrictions);
    }

    /** The topic a record goes out on. */
    @SuppressWarnings("unchecked")
    public <D extends Datum> Topic<D> topicFor(D record) {
        for (Topic<?> t : all()) {
            if (t.payloadType().isInstance(record)) return (Topic<D>) t;
        }
        throw new IllegalArgumentException("not a universe record: " + record.getClass().getName());
    }
}
