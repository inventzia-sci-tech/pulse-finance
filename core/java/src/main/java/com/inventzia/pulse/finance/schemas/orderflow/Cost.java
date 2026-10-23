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
 * Source: schemas/orderflow/cost.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas.orderflow;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.math.BigDecimal;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A charge against the account, arriving as its own event rather than on a fill.
 * WHY "Cost" AND NOT "FeeCharged". A commission is only the commonest charge. Exchange and clearing fees, regulatory levies, borrow and financing charges, custody and settlement costs are all the same shape: an amount in a currency, attributable to a position, that reduces cash without changing the position. A narrow name would have invited a near-identical datum per charge family, which is how the old code arrived at eleven overlapping message classes. The free-text explanation field says what a given charge actually is.
 * WHY A STANDALONE EVENT. A charge frequently arrives after the execution it belongs to, from a different message or a different source entirely, so it cannot always ride on Execution. D4a is what makes this safe: every mutating input carries a mandatory event id drawn from one shared applied-id set, so a replayed charge is deduplicated exactly as a replayed trade is. Before that, applyFee took no id at all and a replayed fee double-charged while the trade beside it deduplicated correctly, leaving the books internally consistent and simply wrong.
 * ROUTING IS BY DEFINITION, NOT BY READING THE TEXT. This datum maps to exactly one kernel entry point, PositionTracker.applyFeeInCurrency(amount, currency, eventId): it reduces cash and accumulates cumulativeFees, which is the fees term of the five-term reconciliation identity. That is the definition of Cost, not a property of a particular charge. The alternative entry points are not interchangeable with it (applyExternalCashFlow keeps an amount out of PnL entirely, and applyBasisAdjustment moves cost basis), and explanation is free text, which cannot be parsed to choose between them. So anything that is economically not a cost against PnL is a different event, not a Cost with an unusual explanation. If per-kind analytics are wanted later, a closed costType code can be added beside the free text and validated at application level, as positionPoint is; what must not happen is routing decided by prose.
 * WHAT THE KERNEL REFUSES TODAY, SO AN ADAPTER MUST NOT PRETEND OTHERWISE. applyFee validates with requirePositive, which rejects zero and negative. A rebate or refund is therefore representable here and NOT yet bookable, and must be surfaced for reconciliation until an explicit rebate policy exists. The same holds for a charge of exactly zero, which should not be produced at all: an unknown charge is absent, not zero. Note the kernel's two fee paths disagree about zero, since applyTrade's fee-bearing overload accepts it; reconciling them is an open decision recorded in the accounting spec rather than papered over here.
 * DOUBLE-CHARGING IS THE RISK THIS SCHEMA CANNOT CLOSE ALONE. Execution.commission may describe the same charge as a Cost that follows it. If both are treated as authoritative the charge is booked twice, and because each path is individually correct the reconciliation identity still holds, so nothing detects it. Each adapter must state which path owns the charge for its source, and whether a later Cost supplements or replaces an amount already carried on the fill.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Cost(
    @JsonProperty(value = "accountingKey", required = true) String accountingKey,
    @JsonProperty(value = "eventTime", required = true) long eventTime,
    @JsonProperty(value = "eventId", required = true) String eventId,
    @JsonProperty(value = "instrumentId", required = true) String instrumentId,
    @JsonProperty(value = "strategyId", required = true) String strategyId,
    @JsonProperty(value = "portfolioId", required = true) String portfolioId,
    @JsonProperty(value = "sourceId", required = true) String sourceId,
    @JsonProperty(value = "amount", required = true) BigDecimal amount,
    @JsonProperty(value = "currency", required = true) String currency,
    @JsonProperty(value = "explanation", required = true) String explanation,
    @JsonProperty("venueChargeId") @Nullable String venueChargeId,
    @JsonProperty("venueExecutionId") @Nullable String venueExecutionId,
    @JsonProperty("clientOrderId") @Nullable String clientOrderId
) implements Datum {

    public Cost {
        accountingKey = Objects.requireNonNull(accountingKey, "accountingKey");
        eventId = Objects.requireNonNull(eventId, "eventId");
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
        strategyId = Objects.requireNonNull(strategyId, "strategyId");
        portfolioId = Objects.requireNonNull(portfolioId, "portfolioId");
        sourceId = Objects.requireNonNull(sourceId, "sourceId");
        amount = Objects.requireNonNull(amount, "amount");
        currency = Objects.requireNonNull(currency, "currency");
        explanation = Objects.requireNonNull(explanation, "explanation");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.orderflow.Cost";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "accountingKey";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "eventTime";

    @Override public String getDatumKey()  { return accountingKey; }
    @Override public long   getDatumTime() { return eventTime; }
}
