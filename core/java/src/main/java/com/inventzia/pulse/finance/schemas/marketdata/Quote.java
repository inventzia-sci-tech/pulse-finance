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
 * Source: schemas/marketdata/quote.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.marketdata;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.math.BigDecimal;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A two-sided market observation for one instrument: the bid and ask as a source saw them.
 * Flattened from com.algotrading.cep.finance.data.marketdata.quote.TwoSideQuoteDatum, which held two nested QuoteDatum objects. Nesting is not available here, since the generators emit flat records and StorageMapping refuses anything else, and flattening loses nothing that the position slice uses.
 * NOT A TRADE MESSAGE, AND DELIBERATELY WITHOUT AN EVENT ID. A quote changes valuation, not booked cost. Nothing about it is applied to a tracker, so the kernel never deduplicates it and it needs none of the trade-message common block: no accountingKey, no strategyId, no portfolioId and no eventId. It belongs to the same family as Instrument, which is looked up rather than applied. The position manager's accept(Quote) touches no tracker at all, which is what makes "a quote cannot book anything" a property of the code rather than a convention.
 * KEYED ON THE INSTRUMENT, NOT ON A POSITION. One mark serves every strategy and portfolio holding the instrument, so the routing key here is the instrument itself, unlike Position and PositionState which key on the accounting identity because two strategies hold separate positions in one instrument.
 * THE MARK POLICY THIS FEEDS. The manager marks at the mid, (bid + ask) / 2, exactly. The division always terminates in decimal, since 2 divides 10, so it needs no rounding mode and introduces no precision loss into a figure the kernel then multiplies by position and multiplier. That is what satisfies D2's first standing rule, that any new division must be exact or cancel. A mid is also position-independent, so one instrument has one mark: marking a long at the bid and a short at the ask would be a liquidation convention and would give the same instrument two marks depending on who held it. Nothing is lost, because bid and ask travel onto PositionState, so a consumer wanting conservative or side-dependent marking computes it there.
 * Deliberately not decided here: staleness. A freshness horizon needs a clock, and the manager is clockless by design, so a quote from an hour ago currently marks as readily as one from a second ago. quoteTime travels onto PositionState as markTime precisely so a consumer can judge that for itself.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Quote(
    @JsonProperty(value = "instrumentId", required = true) String instrumentId,
    @JsonProperty(value = "quoteTime", required = true) long quoteTime,
    @JsonProperty(value = "sourceId", required = true) String sourceId,
    @JsonProperty(value = "currency", required = true) String currency,
    @JsonProperty("bidPrice") @Nullable BigDecimal bidPrice,
    @JsonProperty("askPrice") @Nullable BigDecimal askPrice,
    @JsonProperty("bidSize") @Nullable Long bidSize,
    @JsonProperty("askSize") @Nullable Long askSize,
    @JsonProperty("venue") @Nullable String venue
) implements Datum {

    public Quote {
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
        sourceId = Objects.requireNonNull(sourceId, "sourceId");
        currency = Objects.requireNonNull(currency, "currency");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.marketdata.Quote";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "instrumentId";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "quoteTime";

    @Override public String getDatumKey()  { return instrumentId; }
    @Override public long   getDatumTime() { return quoteTime; }
}
