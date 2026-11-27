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
 * Source: schemas/reference/instrument.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.reference;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.math.BigDecimal;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What one tradable instrument is: the reference data the accounting needs in order to interpret a fill, plus the classification the portfolio layer groups by.
 * Ported from com.algotrading.cep.finance.data.instrument.Instrument (an A_Datum), whose field set this keeps, with the departures recorded on the fields themselves.
 * REFERENCE DATA, NOT AN EVENT. This is the first schema in a different family from Execution, Cost and EventVoid, and it deliberately does NOT carry their common block. There is no accountingKey, no strategyId, no portfolioId and no eventId, because an instrument is not booked against a position and is not deduplicated by the kernel: it is looked up, not applied. Its routing key is the instrument itself and its time is an effective-from time. Giving it the trade-message block would have implied a position effect it does not have.
 * TWO INSTRUMENT TYPES, ON PURPOSE. This datum is the distributed, rich description. InstrumentSpec in the position package is the kernel's record: exactly the four values the arithmetic needs (instrumentId, multiplier, currency, quantityScale), pure, with no dependency on pulse-data at all. This datum PROJECTS ONTO that record, the same relationship PositionSnapshot has to PositionState, and the projection is where an InstrumentSpec comes from at runtime.
 * The projection deliberately re-validates nothing. InstrumentSpec's own constructor requires a strictly positive multiplier, a three-letter ISO 4217 currency, and a quantity scale within WIRE_MAX_QUANTITY_SCALE, with the int64 publishing limit named as the reason. Duplicating those checks here would create a second set of rules to drift from the first, which is how the old codebase ended up enforcing one invariant in three places that disagreed.
 * WHAT THE ORIGINAL LACKED. The old Instrument had no multiplier. That is consistent with what the old position code shows, which is that the contract multiplier was folded into price somewhere upstream, and it is the single most consequential gap in the original model: with the multiplier misapplied, a realized PnL of 60,000 on a CL trade computes as 1,558,500. It is required here, never optional.
 * WHAT IS DELIBERATELY NOT HERE. No identifier map: the original's identifierTypeToIdentifier HashMap cannot be a field, since the generators have no nested objects and StorageMapping refuses collections, and a fixed set of ISIN/CUSIP/SEDOL/RIC columns would be a closed set that is wrong within a year. The right shape is a separate normalised InstrumentIdentifier record per (instrumentId, type, value); until it exists, externalId carries the single alternate identifier the original had, and an adapter needing venue-symbol mapping uses configuration. No round lot and no tradeability restriction: both were separate datums in the original and both are order-management concerns, lot sizing and what a position is permitted to do, which do not affect accounting. No instrument-spec version: D1 decided against one for v1, so a multiplier corrected after the fact silently re-prices history. asOfTime records when a description became effective, which is necessary but not sufficient, and the limitation is D4's open versioning item rather than something to quietly fix here.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Instrument(
    @JsonProperty(value = "instrumentId", required = true) String instrumentId,
    @JsonProperty(value = "asOfTime", required = true) long asOfTime,
    @JsonProperty(value = "instrumentType", required = true) String instrumentType,
    @JsonProperty(value = "currency", required = true) String currency,
    @JsonProperty(value = "multiplier", required = true) BigDecimal multiplier,
    @JsonProperty(value = "quantityScale", required = true) int quantityScale,
    @JsonProperty("priceScale") @Nullable Integer priceScale,
    @JsonProperty("exchangeId") @Nullable String exchangeId,
    @JsonProperty("externalId") @Nullable String externalId,
    @JsonProperty("mainFactor") @Nullable String mainFactor,
    @JsonProperty("subFactor") @Nullable String subFactor,
    @JsonProperty("description") @Nullable String description
) implements Datum {

    public Instrument {
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
        instrumentType = Objects.requireNonNull(instrumentType, "instrumentType");
        currency = Objects.requireNonNull(currency, "currency");
        multiplier = Objects.requireNonNull(multiplier, "multiplier");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.reference.Instrument";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "instrumentId";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "asOfTime";

    @Override public String getDatumKey()  { return instrumentId; }
    @Override public long   getDatumTime() { return asOfTime; }
}
