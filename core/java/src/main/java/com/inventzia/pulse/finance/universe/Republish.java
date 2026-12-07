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
import com.inventzia.pulse.finance.reference.InstrumentCatalog;
import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;
import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;
import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;

/**
 * The same reference record, published at another time: every field kept, {@code asOfTime}
 * included, so a consumer still knows when the record last changed.
 */
public final class Republish {

    private Republish() {
    }

    /** {@code record} with its publicationTime set to {@code at}. */
    @SuppressWarnings("unchecked")
    public static <D extends Datum> D at(D record, long at) {
        Datum out;
        if (record instanceof Instrument i) {
            out = InstrumentCatalog.withPublicationTime(i, at);
        } else if (record instanceof InstrumentIdentifier r) {
            out = new InstrumentIdentifier(r.identifierKey(), r.asOfTime(), at, r.instrumentId(),
                                           r.scheme(), r.value());
        } else if (record instanceof Universe u) {
            out = new Universe(u.universeId(), u.asOfTime(), at, u.memberCount(), u.description());
        } else if (record instanceof UniverseMember m) {
            out = new UniverseMember(m.memberKey(), m.asOfTime(), at, m.universeId(), m.instrumentId());
        } else if (record instanceof TradingRestriction r) {
            out = new TradingRestriction(r.restrictionKey(), r.asOfTime(), at, r.scope(),
                                         r.instrumentId(), r.longSide(), r.shortSide(), r.reason());
        } else if (record instanceof BrokerMapping m) {
            out = new BrokerMapping(m.mappingKey(), m.asOfTime(), at, m.broker(), m.level(),
                                    m.subject(), m.brokerSymbol(), m.routingExchange(),
                                    m.marketDataType(), m.tradingClass(), m.longCutoffDate(),
                                    m.shortCutoffDate());
        } else {
            throw new IllegalArgumentException("not a universe record: " + record.getClass().getName());
        }
        return (D) out;
    }

    /** The record's last-change time, whatever its type. */
    public static long asOfTime(Datum record) {
        if (record instanceof Instrument i) return i.asOfTime();
        if (record instanceof InstrumentIdentifier r) return r.asOfTime();
        if (record instanceof Universe u) return u.asOfTime();
        if (record instanceof UniverseMember m) return m.asOfTime();
        if (record instanceof TradingRestriction r) return r.asOfTime();
        if (record instanceof BrokerMapping m) return m.asOfTime();
        throw new IllegalArgumentException("not a universe record: " + record.getClass().getName());
    }
}
