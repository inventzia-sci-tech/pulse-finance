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
 * Source: schemas/reference/broker_mapping.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.reference;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.time.LocalDate;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What one broker needs, beyond the instrument's own terms, to trade or quote it: the broker's symbol, where to route, which market data stream to request, and the broker's own cutoff dates.
 * Ported from the columns the original's universe files and IB adapter used: Symbol_Broker and Symbol_Exch chosen by BrokerUseSymbol, Exchange (SMART for stocks, the listing exchange for futures), WhatToShowInIBLive (TRADES or MIDPOINT), and the per-contract longFuturesCutOff and shortFuturesCutOff of the futures_ib_security_details table. The original folded the cutoffs into the expiry (the earliest of the three); here the exchange's lastTradeDate stays on the Instrument and the cutoffs are the broker's own facts, which a later component turns into CLOSE restrictions on those dates. The working tick size, a trading choice, belongs to strategy configuration.
 * TWO LEVELS. Broker data mostly belongs to a contract family: IB calls every CL month symbol CL on NYMEX with MIDPOINT data. A ROOT record says that once, for a rootSymbol; an INSTRUMENT record says what is particular to one instrument, a futures contract's cutoffs or a stock's symbol and routing. An instrument's mapping is its root's record overridden field by field by its own. An absent brokerSymbol means the broker uses ours: the rootSymbol for a derivative, the instrumentId otherwise, which is the original's BrokerUseSymbol true.
 * The broker's contract id is an identifier (InstrumentIdentifier, scheme IB_CONID), not a mapping: an adapter orders by it, and needs this record only to build a contract it has no id for yet, as the original's resolve_universe did.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BrokerMapping(
    @JsonProperty(value = "mappingKey", required = true) String mappingKey,
    @JsonProperty(value = "asOfTime", required = true) long asOfTime,
    @JsonProperty(value = "publicationTime", required = true) long publicationTime,
    @JsonProperty(value = "broker", required = true) String broker,
    @JsonProperty(value = "level", required = true) String level,
    @JsonProperty(value = "subject", required = true) String subject,
    @JsonProperty("brokerSymbol") @Nullable String brokerSymbol,
    @JsonProperty("routingExchange") @Nullable String routingExchange,
    @JsonProperty("marketDataType") @Nullable String marketDataType,
    @JsonProperty("tradingClass") @Nullable String tradingClass,
    @JsonProperty("longCutoffDate") @Nullable LocalDate longCutoffDate,
    @JsonProperty("shortCutoffDate") @Nullable LocalDate shortCutoffDate
) implements Datum {

    public BrokerMapping {
        mappingKey = Objects.requireNonNull(mappingKey, "mappingKey");
        broker = Objects.requireNonNull(broker, "broker");
        level = Objects.requireNonNull(level, "level");
        subject = Objects.requireNonNull(subject, "subject");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.reference.BrokerMapping";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "mappingKey";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "publicationTime";

    @Override public String getDatumKey()  { return mappingKey; }
    @Override public long   getDatumTime() { return publicationTime; }
}
