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
 * Source: schemas/reference/universe.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.reference;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One dated snapshot of a named set of instruments: an index's constituents, a screen, or the list a strategy trades. Its members are UniverseMember records with the same universeId and asOfTime.
 * The original kept a universe as a dated file (universe_us_eqty_20231101.csv) and Universe.java carried the date as yyyymmddUniverseDate. Index membership was folded onto each instrument in four fixed slots (Index, Index_2, Index_3, Index_4) from one constituent file per index per date, and screens were extra columns (a compliance status). Here every one of those is the same thing, a named set as of a date, so there is no limit on how many sets an instrument belongs to and a screen needs no new field. The instrument master (Instrument records) stays separate: it holds everything anything refers to, including underlyings and hedges no universe trades.
 * EACH SNAPSHOT IS COMPLETE. A later snapshot of the same universe replaces the earlier one entirely, so an instrument absent from it has left, and removal needs no record of its own. memberCount says how many member records make the snapshot, so a consumer knows when it has the whole set rather than a prefix of it. Each snapshot is published at its own asOfTime, so in a backtest a universe changes on the dates it really changed: no look-ahead, no survivorship bias.
 * Hedge factors (the original's Factor_1 = SPY) are not membership: they belong to strategy configuration, as agreed for the universe layering.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Universe(
    @JsonProperty(value = "universeId", required = true) String universeId,
    @JsonProperty(value = "asOfTime", required = true) long asOfTime,
    @JsonProperty(value = "publicationTime", required = true) long publicationTime,
    @JsonProperty(value = "memberCount", required = true) int memberCount,
    @JsonProperty("description") @Nullable String description
) implements Datum {

    public Universe {
        universeId = Objects.requireNonNull(universeId, "universeId");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.reference.Universe";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "universeId";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "publicationTime";

    @Override public String getDatumKey()  { return universeId; }
    @Override public long   getDatumTime() { return publicationTime; }
}
