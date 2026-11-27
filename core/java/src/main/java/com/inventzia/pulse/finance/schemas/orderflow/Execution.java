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
 * Source: schemas/orderflow/execution.yaml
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
 * One individual fill: a quantity of an instrument traded at a price, at a point in time.
 * Ported from com.algotrading.cep.finance.data.marketdata.exchange.Fill (an A_TrdMsg). This is the authoritative accounting input for a trade. It is deliberately NOT the equivalent of a FIX ExecutionReport, which also carries order-state transitions that have no position effect; those become their own types in the order-lifecycle family.
 * WHAT THIS DATUM IS FOR. A position manager consumes it and calls PositionTracker.applyTrade(side, quantity, price, eventId), or the fee-bearing overload. Nothing else in the system may book a trade. In particular cumulativeQuantity below is order-state evidence and must never be booked as a trade, and a status report carrying a cumulative filled quantity is not permission to book that quantity again.
 * THREE IDENTITIES, DELIBERATELY SEPARATE. The old Fill carried both filExchId and executionId without distinguishing their jobs, and the position manager deduplicated on whichever was populated.
 * 
 *   eventId          - what the kernel deduplicates on. Adapter-composed and source-scoped; see
 *                      its own description. An id already applied is ignored, which is why a
 *                      revision or correction must arrive as a NEW event id rather than reusing one.
 *   venueExecutionId - the venue's own identity for this fill (FIX ExecID 17). Business identity:
 *                      what a reconciliation or a bust references, not what dedup keys on.
 *   accountingKey    - the routing key, a canonical encoding of the accounting identity triple.
 * 
 * ABSENCE IS ABSENCE. The old Fill defaulted filCommission and filSlippage to Double.NaN, and the old position code still carries commented-out NaN debugging as evidence of the trouble that caused. Optional fields here are simply absent when unknown, and an absent commission is not a commission of zero.
 * WHAT IS NOT HERE, DELIBERATELY. No instrument multiplier, currency scale or quantity scale: D1 put those on InstrumentSpec beside the events, and the adapter resolves the spec before booking. No signDigits, which was a float-precision artefact an exact decimal makes meaningless. No slippage, which is derived analytics rather than an accounting input. No isDummy, which was a simulation flag keyed off a magic order id; simulation belongs to the exchange simulator. No order type, which belongs on the order. No trader, firm or counterparty attribution: that is a regulatory axis distinct from accounting attribution, out of scope for v1 rather than forgotten. No publishedTime or receivedTime, matching the CdfBar precedent: publish and receive provenance belongs to the engine's run recording, not to every domain datum. (A published PositionState does carry publicationTime, but as its routing time, not as provenance.)
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Execution(
    @JsonProperty(value = "accountingKey", required = true) String accountingKey,
    @JsonProperty(value = "eventTime", required = true) long eventTime,
    @JsonProperty(value = "eventId", required = true) String eventId,
    @JsonProperty(value = "instrumentId", required = true) String instrumentId,
    @JsonProperty(value = "strategyId", required = true) String strategyId,
    @JsonProperty(value = "portfolioId", required = true) String portfolioId,
    @JsonProperty(value = "sourceId", required = true) String sourceId,
    @JsonProperty(value = "side", required = true) String side,
    @JsonProperty(value = "quantity", required = true) long quantity,
    @JsonProperty(value = "price", required = true) BigDecimal price,
    @JsonProperty(value = "currency", required = true) String currency,
    @JsonProperty(value = "venueExecutionId", required = true) String venueExecutionId,
    @JsonProperty("clientOrderId") @Nullable String clientOrderId,
    @JsonProperty("venueOrderId") @Nullable String venueOrderId,
    @JsonProperty("requestedVenue") @Nullable String requestedVenue,
    @JsonProperty("executionVenue") @Nullable String executionVenue,
    @JsonProperty("commission") @Nullable BigDecimal commission,
    @JsonProperty("liquidity") @Nullable String liquidity,
    @JsonProperty("comment") @Nullable String comment,
    @JsonProperty("cumulativeQuantity") @Nullable Long cumulativeQuantity,
    @JsonProperty("leavesQuantity") @Nullable Long leavesQuantity
) implements Datum {

    public Execution {
        accountingKey = Objects.requireNonNull(accountingKey, "accountingKey");
        eventId = Objects.requireNonNull(eventId, "eventId");
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
        strategyId = Objects.requireNonNull(strategyId, "strategyId");
        portfolioId = Objects.requireNonNull(portfolioId, "portfolioId");
        sourceId = Objects.requireNonNull(sourceId, "sourceId");
        side = Objects.requireNonNull(side, "side");
        price = Objects.requireNonNull(price, "price");
        currency = Objects.requireNonNull(currency, "currency");
        venueExecutionId = Objects.requireNonNull(venueExecutionId, "venueExecutionId");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.orderflow.Execution";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "accountingKey";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "eventTime";

    @Override public String getDatumKey()  { return accountingKey; }
    @Override public long   getDatumTime() { return eventTime; }
}
