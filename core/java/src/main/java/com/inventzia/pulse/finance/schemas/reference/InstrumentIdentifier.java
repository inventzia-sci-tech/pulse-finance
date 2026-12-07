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
 * Source: schemas/reference/instrument_identifier.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.reference;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.util.Objects;

/**
 * One name an instrument goes by somewhere else: its value in one identifier scheme. CL_202409 is CLU4 at the exchange, a contract id at Interactive Brokers, CLU24 at Kibot and "CLU4 Comdty" at Bloomberg; each of those is one record.
 * The original's pseudonym map, flattened. The Java Instrument carried identifierTypeToIdentifier, a map from a free-text identifier type (a "pseudonym") to a value, and Universe built one bijective map per pseudonym so a component could translate in both directions: an inbound broker id to the instrument, and the instrument to the id an order is sent under (pseudonymToSendInstrumentId). A datum cannot hold a map, since the generators have no nested objects, so each entry is its own record and a consumer rebuilds the per-scheme map from them. The scheme is the pseudonym.
 * UNIQUE IN BOTH DIRECTIONS, as the original's maps were meant to be. Within a scheme an instrument has one value and a value names one instrument; the original checked the wrong map and let duplicates through. This is why a symbol shared by several contracts is not an identifier: Interactive Brokers' symbol CL names every CL month, and IB tells them apart by symbol, expiry and exchange together. Its contract id and local symbol (CLU4) are unique and belong here; the root mapping, our CL to the broker's CL, belongs to a broker mapping. A roll symbol such as Yahoo's CL=F names whichever month is front, which is a roll rule, not an instrument.
 * Supplied by a universe's identifiers.csv in wide form, one row per instrument and one column per scheme, which the loader turns into one record per non-empty cell. Which scheme an adapter sends or receives under is its own configuration, and it checks at startup that every instrument it will handle has a value. Retiring an identifier within a run is deferred: a later record replaces a value, it cannot remove one.
 * Reference data, like Instrument: no accounting block, no event id, looked up rather than booked.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record InstrumentIdentifier(
    @JsonProperty(value = "identifierKey", required = true) String identifierKey,
    @JsonProperty(value = "asOfTime", required = true) long asOfTime,
    @JsonProperty(value = "publicationTime", required = true) long publicationTime,
    @JsonProperty(value = "instrumentId", required = true) String instrumentId,
    @JsonProperty(value = "scheme", required = true) String scheme,
    @JsonProperty(value = "value", required = true) String value
) implements Datum {

    public InstrumentIdentifier {
        identifierKey = Objects.requireNonNull(identifierKey, "identifierKey");
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
        scheme = Objects.requireNonNull(scheme, "scheme");
        value = Objects.requireNonNull(value, "value");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "identifierKey";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "publicationTime";

    @Override public String getDatumKey()  { return identifierKey; }
    @Override public long   getDatumTime() { return publicationTime; }
}
