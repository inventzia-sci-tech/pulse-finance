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
 * Source: schemas/common/event_outcome.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The position manager's own account of what it did with an event: held it, released it, refused it, or booked it and failed to tell anybody.
 * WHY THIS EXISTS. A recording holds what travelled the bus. Everything the manager declines to do travels nothing: a fill held because its instrument has not arrived publishes no position, a distribution quarantined for being in the wrong currency publishes no position, and a publication that throws never reaches the recorder by definition. Those were visible only in the run's console log, which is prose, is not ordered with the data, and cannot be filtered or followed. Yet they are exactly the facts a reader of the stream needs, because each one is the books knowing something a subscriber does not.
 * THE SAME MOVE pulse-beacon MADE FOR ITS OWN LIFECYCLE. Engine and gateway transitions arrive on the status topic as ordinary events, so they sort, filter and follow like the data around them and need no special handling anywhere downstream. This is that, for the layer above: the manager's lifecycle in the same stream as the bookings it explains.
 * NOT A SECOND SOURCE OF TRUTH. The ledger remains the record of what state an event is in, and the quarantine remains the durable store of what is held and why. This is a notification that one of those things happened, carrying enough to be read on its own without being the thing that anybody recovers from. A run that drops these events is less legible; it is not less correct.
 * WHAT IS DELIBERATELY NOT HERE. A benign duplicate: a redelivery that matches what was already booked means nothing moved, which is the deduplication working, and in a replay those are routine enough to drown the stream they are meant to clarify. A duplicate whose payload CONFLICTS with what was booked is a different matter and is quarantined, so it appears here as a quarantine like any other.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EventOutcome(
    @JsonProperty(value = "component", required = true) String component,
    @JsonProperty(value = "outcomeTime", required = true) long outcomeTime,
    @JsonProperty(value = "outcome", required = true) String outcome,
    @JsonProperty(value = "detail", required = true) String detail,
    @JsonProperty("eventId") @Nullable String eventId,
    @JsonProperty("eventTime") @Nullable Long eventTime,
    @JsonProperty("eventTypeId") @Nullable String eventTypeId,
    @JsonProperty("sourceId") @Nullable String sourceId,
    @JsonProperty("accountingKey") @Nullable String accountingKey,
    @JsonProperty("strategyId") @Nullable String strategyId,
    @JsonProperty("portfolioId") @Nullable String portfolioId,
    @JsonProperty("instrumentId") @Nullable String instrumentId
) implements Datum {

    public EventOutcome {
        component = Objects.requireNonNull(component, "component");
        outcome = Objects.requireNonNull(outcome, "outcome");
        detail = Objects.requireNonNull(detail, "detail");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.common.EventOutcome";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "component";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "outcomeTime";

    @Override public String getDatumKey()  { return component; }
    @Override public long   getDatumTime() { return outcomeTime; }
}
