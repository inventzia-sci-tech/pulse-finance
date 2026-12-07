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
 * Source: schemas/reference/universe_member.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.reference;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.util.Objects;

/**
 * One instrument's membership of one universe snapshot: AAPL is in SP500 as of 2023-11-01. See Universe, which announces the snapshot and how many of these complete it.
 * The original's index constituent files had exactly this shape, one row per (index, instrument) for a dated file; this is that row with the date carried as asOfTime.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UniverseMember(
    @JsonProperty(value = "memberKey", required = true) String memberKey,
    @JsonProperty(value = "asOfTime", required = true) long asOfTime,
    @JsonProperty(value = "publicationTime", required = true) long publicationTime,
    @JsonProperty(value = "universeId", required = true) String universeId,
    @JsonProperty(value = "instrumentId", required = true) String instrumentId
) implements Datum {

    public UniverseMember {
        memberKey = Objects.requireNonNull(memberKey, "memberKey");
        universeId = Objects.requireNonNull(universeId, "universeId");
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.reference.UniverseMember";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "memberKey";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "publicationTime";

    @Override public String getDatumKey()  { return memberKey; }
    @Override public long   getDatumTime() { return publicationTime; }
}
