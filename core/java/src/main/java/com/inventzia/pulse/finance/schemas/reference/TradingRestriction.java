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
 * Source: schemas/reference/trading_restriction.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.reference;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What may happen to a position in one instrument, per side: the restricted list, a halt, a no-new-shorts rule, or a strategy's decision to liquidate or stop trading a name.
 * Ported from the original's TradeAbilityRestriction and the per-name state of TradeUniverse. The six booleans (longCanBuy, longCanSel, longMustSel, shrtCanBuy, shrtCanSel, shrtMustBuy) become one state per side of the position, so the contradictions the original detected only at runtime (isConsistent: must sell yet may buy) cannot be written down. TradeUniverse's flags fold in: tradeAllowed false is FROZEN on both sides, liquidate is CLOSE on both, canShort false is shortSide REDUCE_ONLY. Following a name is universe membership, not a restriction.
 * SCOPE. ALL is the firm-wide list; a strategy id restricts only that strategy. A strategy is bound by both. Combining them keeps, per side, the tighter permission (OPEN, then REDUCE_ONLY, then FROZEN) and whether either requires closing: a halted name that is also being liquidated must be closed but may not be traded until the halt lifts, and neither fact is lost.
 * Changes during the day, as the original's restforb topic did: a later record for the same scope and instrument replaces the earlier one, and OPEN on both sides lifts a restriction. No record means OPEN on both sides. Borrow availability is deferred to the order layer.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TradingRestriction(
    @JsonProperty(value = "restrictionKey", required = true) String restrictionKey,
    @JsonProperty(value = "asOfTime", required = true) long asOfTime,
    @JsonProperty(value = "publicationTime", required = true) long publicationTime,
    @JsonProperty(value = "scope", required = true) String scope,
    @JsonProperty(value = "instrumentId", required = true) String instrumentId,
    @JsonProperty(value = "longSide", required = true) String longSide,
    @JsonProperty(value = "shortSide", required = true) String shortSide,
    @JsonProperty("reason") @Nullable String reason
) implements Datum {

    public TradingRestriction {
        restrictionKey = Objects.requireNonNull(restrictionKey, "restrictionKey");
        scope = Objects.requireNonNull(scope, "scope");
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
        longSide = Objects.requireNonNull(longSide, "longSide");
        shortSide = Objects.requireNonNull(shortSide, "shortSide");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.reference.TradingRestriction";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "restrictionKey";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "publicationTime";

    @Override public String getDatumKey()  { return restrictionKey; }
    @Override public long   getDatumTime() { return publicationTime; }
}
