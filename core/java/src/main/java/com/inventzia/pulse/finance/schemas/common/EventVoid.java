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
 * Source: schemas/common/event_void.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * An earlier booked event is invalidated: it is to be treated as though it had never been applied.
 * ONE TYPE, BECAUSE THE OPERATION IS ONE OPERATION. A venue busting a trade, correcting a trade, and reversing a fee are the same act on three different events, and the mechanism that carries them out, replay with exclusion, works by event id regardless of what the event was. Separate ExecutionVoid, CostVoid and CorpActionVoid types would share every field and differ in none of the ones that matter, which is the duplication that left the old code with eleven message classes whose copy-pasted fields had silently drifted apart.
 * WHY THIS LIVES IN common/ AND NOT orderflow/. It serves fills, costs and corporate actions alike, so naming it for any one of those families would misdescribe it. The directory sets the generated package and therefore the TYPE_ID, so this is a wire-visible choice rather than filing.
 * A CORRECTION IS A VOID PLUS A REPLACEMENT. There is no separate correction type and no corrected values on this one. The corrected version arrives as an ordinary event of its own kind, with its own event id, and replacedByEventId names it. That falls out of D4a rather than being an extra rule: every message already needs a new immutable event id, so a corrected fill must be a new event in any case, since reusing the original's id would have it deduplicated and discarded. Carrying replacement values here instead would restate every field of Execution and make "optional" mean two different things at once, absent because unchanged or absent because this is an outright bust.
 * HOW IT IS APPLIED: REPLAY WITH EXCLUSION (D7), NEVER AN OPPOSITE TRADE. No composition of the kernel's entry points reverses a fill that later fills have built on: the allocation the voided fill performed against the exposure of the moment is not recoverable from the current state, and an opposite-side trade manufactures new realized PnL instead of unwinding an allocation. So the position is rebuilt: every event booked against it is re-applied in its original application order, without the voided one, and a replacement on the same position takes the voided event's place in that order. The voided event is retained as VOIDED, never deleted, and the corrected state is published as a COR- point (COR-TRD, COR-CASHFLOW, COR-CACT).
 * A VOID FOR AN EVENT WE NEVER BOOKED IS A RECONCILIATION ITEM, NOT AN ERROR. Nothing is excluded, so it is arithmetically harmless; but it is strong evidence that the original event was missed, which is more serious than the void itself, so it must be surfaced rather than quietly dropped. The same rule as a fill arriving for an order this process has no record of.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EventVoid(
    @JsonProperty(value = "accountingKey", required = true) String accountingKey,
    @JsonProperty(value = "eventTime", required = true) long eventTime,
    @JsonProperty(value = "eventId", required = true) String eventId,
    @JsonProperty(value = "instrumentId", required = true) String instrumentId,
    @JsonProperty(value = "strategyId", required = true) String strategyId,
    @JsonProperty(value = "portfolioId", required = true) String portfolioId,
    @JsonProperty(value = "sourceId", required = true) String sourceId,
    @JsonProperty(value = "voidedEventId", required = true) String voidedEventId,
    @JsonProperty(value = "voidedTypeId", required = true) String voidedTypeId,
    @JsonProperty("voidedSourceReference") @Nullable String voidedSourceReference,
    @JsonProperty("replacedByEventId") @Nullable String replacedByEventId,
    @JsonProperty("reason") @Nullable String reason
) implements Datum {

    public EventVoid {
        accountingKey = Objects.requireNonNull(accountingKey, "accountingKey");
        eventId = Objects.requireNonNull(eventId, "eventId");
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
        strategyId = Objects.requireNonNull(strategyId, "strategyId");
        portfolioId = Objects.requireNonNull(portfolioId, "portfolioId");
        sourceId = Objects.requireNonNull(sourceId, "sourceId");
        voidedEventId = Objects.requireNonNull(voidedEventId, "voidedEventId");
        voidedTypeId = Objects.requireNonNull(voidedTypeId, "voidedTypeId");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.common.EventVoid";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "accountingKey";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "eventTime";

    @Override public String getDatumKey()  { return accountingKey; }
    @Override public long   getDatumTime() { return eventTime; }
}
