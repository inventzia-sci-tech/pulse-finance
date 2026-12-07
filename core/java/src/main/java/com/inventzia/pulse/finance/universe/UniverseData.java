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

import com.inventzia.pulse.finance.reference.BrokerMappingCsv;
import com.inventzia.pulse.finance.reference.IdentifierCsv;
import com.inventzia.pulse.finance.reference.InstrumentCsv;
import com.inventzia.pulse.finance.reference.RestrictionCsv;
import com.inventzia.pulse.finance.reference.UniverseCsv;
import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;
import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;
import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A whole universe as loaded from its files, every file checked on its own by its loader. Whether
 * the records can be published in a sensible order depends on the run's start, so that check is
 * {@link UniverseTimeline}'s.
 */
public record UniverseData(List<Instrument> instruments, List<InstrumentIdentifier> identifiers,
                           List<Universe> universes, List<UniverseMember> members,
                           List<TradingRestriction> restrictions, List<BrokerMapping> brokerMappings) {

    public UniverseData {
        instruments = List.copyOf(instruments);
        identifiers = List.copyOf(identifiers);
        universes = List.copyOf(universes);
        members = List.copyOf(members);
        restrictions = List.copyOf(restrictions);
        brokerMappings = List.copyOf(brokerMappings);
    }

    /** Load the files a configuration names; {@code base} resolves a relative directory. */
    public static UniverseData load(UniverseGatewayConfig config, Path base) {
        Path master = config.file(config.instruments(), base).orElseThrow();
        List<Instrument> instruments = InstrumentCsv.read(master);
        Set<String> ids = instruments.stream().map(Instrument::instrumentId).collect(Collectors.toSet());

        List<InstrumentIdentifier> identifiers = config.file(config.identifiers(), base)
                .map(p -> IdentifierCsv.read(p, ids)).orElse(List.of());
        UniverseCsv.Contents sets = config.file(config.universes(), base)
                .map(p -> UniverseCsv.read(p, ids)).orElse(new UniverseCsv.Contents(List.of(), List.of()));
        List<TradingRestriction> restrictions = config.file(config.restrictions(), base)
                .map(p -> RestrictionCsv.read(p, ids)).orElse(List.of());
        List<BrokerMapping> mappings = config.file(config.brokerMappings(), base)
                .map(p -> BrokerMappingCsv.read(p, instruments)).orElse(List.of());
        return new UniverseData(instruments, identifiers, sets.universes(), sets.members(),
                                restrictions, mappings);
    }
}
