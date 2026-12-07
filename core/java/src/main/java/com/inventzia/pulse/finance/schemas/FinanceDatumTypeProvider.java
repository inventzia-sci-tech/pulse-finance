/*
 * SPDX-License-Identifier: AGPL-3.0-or-later OR LicenseRef-Inventzia-Commercial
 * Copyright (c) 2013-2026 Magrino Bini, Paola Apruzzese, Inventzia Science and Technology Ltd.
 *
 * This file is part of pulse-data.
 *
 * pulse-data is dual-licensed:
 *   - Under the GNU Affero General Public License v3.0 or later (see LICENSE-AGPL-3.0).
 *   - Under a commercial license (see LICENSE-COMMERCIAL.txt).
 *     Contact operations@inventzia.com.
 *
 * THIS FILE IS GENERATED. DO NOT EDIT MANUALLY.
 * Source: all schemas under schemas_yaml/
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas;

import com.inventzia.pulse.data.datum.DatumTypeBinding;
import com.inventzia.pulse.data.datum.DatumTypeProvider;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.common.EventOutcome;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;
import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;
import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Datum types contributed by com.inventzia.pulse.finance (generated), discovered via the SPI.
 */
public final class FinanceDatumTypeProvider implements DatumTypeProvider {

    @Override public String providerId()     { return "com.inventzia.pulse.finance"; }
    @Override public int    spiVersion()      { return 1; }
    @Override public String packageVersion()  { return "0.1.0.dev0"; }

    @Override
    public Collection<DatumTypeBinding> bindings() {
        return List.of(
                new DatumTypeBinding(PositionState.TYPE_ID, PositionState.TYPE_VERSION, PositionState.class),
                new DatumTypeBinding(EventOutcome.TYPE_ID, EventOutcome.TYPE_VERSION, EventOutcome.class),
                new DatumTypeBinding(EventVoid.TYPE_ID, EventVoid.TYPE_VERSION, EventVoid.class),
                new DatumTypeBinding(Quote.TYPE_ID, Quote.TYPE_VERSION, Quote.class),
                new DatumTypeBinding(CorpAction.TYPE_ID, CorpAction.TYPE_VERSION, CorpAction.class),
                new DatumTypeBinding(Cost.TYPE_ID, Cost.TYPE_VERSION, Cost.class),
                new DatumTypeBinding(Execution.TYPE_ID, Execution.TYPE_VERSION, Execution.class),
                new DatumTypeBinding(BrokerMapping.TYPE_ID, BrokerMapping.TYPE_VERSION, BrokerMapping.class),
                new DatumTypeBinding(Instrument.TYPE_ID, Instrument.TYPE_VERSION, Instrument.class),
                new DatumTypeBinding(InstrumentIdentifier.TYPE_ID, InstrumentIdentifier.TYPE_VERSION, InstrumentIdentifier.class),
                new DatumTypeBinding(TradingRestriction.TYPE_ID, TradingRestriction.TYPE_VERSION, TradingRestriction.class),
                new DatumTypeBinding(Universe.TYPE_ID, Universe.TYPE_VERSION, Universe.class),
                new DatumTypeBinding(UniverseMember.TYPE_ID, UniverseMember.TYPE_VERSION, UniverseMember.class)
        );
    }

    @Override
    public Optional<String> manifest() {
        return Optional.of("pdm1|com.inventzia.pulse.finance|com.inventzia.pulse.finance.schemas.PositionState:1:694a831bda5dfe6fe1fe332b52981ce2364e941fd9626f7788ae889496438ea5;com.inventzia.pulse.finance.schemas.common.EventOutcome:1:a679335d633ffb1e6aff3caecc746daa18b909124f58bf188227e3b87ef5bb64;com.inventzia.pulse.finance.schemas.common.EventVoid:1:6a968ec8e8b15a4402f4efc74277e60d3775f51e01d3d2981cee10226ce4b74e;com.inventzia.pulse.finance.schemas.marketdata.Quote:1:bba4917f2188bd3ea595ca2ebca5faf7c0ff704b6c0ccdc18418b6d282bd1810;com.inventzia.pulse.finance.schemas.orderflow.CorpAction:1:9461717394518b35356b02c114015d24a804ae7fe554a958c897017e75c83126;com.inventzia.pulse.finance.schemas.orderflow.Cost:1:fa9e11eb9530f25cc7625272d84507838f2832bccb4c6956de4269c9e2c1b55f;com.inventzia.pulse.finance.schemas.orderflow.Execution:1:03bde2494c10fc61d02675f81eccc17eae9cf6f5d671bb6f095b24cfbacc7af2;com.inventzia.pulse.finance.schemas.reference.BrokerMapping:1:e41457ef032b2fed9d7d1e55c72a41bbd9f8a03366df71f1634f8dc567d4f3f6;com.inventzia.pulse.finance.schemas.reference.Instrument:2:e0776dd2d04862a101c26023672d2a6364d682f0809fb32500db7490c5dac35a;com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier:1:c368be843d707baf23679a154b050d9f4bcbdf4066402d9297710a7b77649cc9;com.inventzia.pulse.finance.schemas.reference.TradingRestriction:1:0d861358c8f3e1cbd21a6a7a4660041d058de2b5b55093dd0e37b59e4f46b293;com.inventzia.pulse.finance.schemas.reference.Universe:1:38b6258a994b3842f1be7fef07ef85f5ed91a2c34ed37f37d640b7e62f352ac9;com.inventzia.pulse.finance.schemas.reference.UniverseMember:1:898a82b62087b4cb818f2f1d8f9c32e8ab8a7009f85f5fad50fadd4a23db2437");
    }
}
