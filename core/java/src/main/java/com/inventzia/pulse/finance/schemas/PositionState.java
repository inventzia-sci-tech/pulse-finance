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
 * Source: schemas/position_state.yaml
 * Regenerate: python schemas/schemas-generators/generate_java.py
 */

package com.inventzia.pulse.finance.schemas;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.inventzia.pulse.data.datum.Datum;
import java.math.BigDecimal;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The full reported state of one position: what is booked, and what it is currently worth.
 * Ported from com.algotrading.cep.finance.data.position.PositionState, the original's 361-line snapshot of nine Money fields. The forks that shaped this are recorded in docs/spec-position-state.md; the resolutions are F1-view, F2-B, F3-drop, F4-nullable.
 * A PUBLISHED VIEW, NOT A RECOVERY RECORD (F1). The original conflated the two, which is why it lacked everything recovery actually needs: it carries no applied-event ids, no replay boundary and no reporting baseline, so restoring from one silently resets PnL and re-admits every applied fill. The recovery record is a file, not a datum (D4c), and PositionSnapshot is its accounting half. Treating a PositionState as a checkpoint would reintroduce exactly the defects D4 exists to prevent.
 * WHAT IS BOOKED IS REQUIRED; WHAT IS VALUED IS NOT. This is the division the type is built around. Cash, position, cost basis, realized PnL, fees and external cash flows are facts the kernel has committed, so they are always present. The mark and everything derived from it are nullable, because a position can legitimately have no valuation: a quote may never have arrived, or the instrument may have been delisted or moved out of the followed universe, which the old system handled with a second "blacklist" state file. A quote changes valuation, not booked cost.
 * UNAVAILABLE IS NOT ZERO. The legacy type could not express the difference, because Money had no absent state and the code used NaN as the sentinel, with commented-out NaN debugging left in the source. A nullable decimal says "unknown" without a magic value and without a floating-point type, and valuationStatus says why. A restored manager must not republish a last-known mark as a live one.
 * TWO FIELDS ARE CONVERSIONS RATHER THAN RENAMES, which an earlier draft of the spec got wrong. The legacy posVwap is a signed cost NOTIONAL, not a per-unit price: getUnitVwap() divides on read and the field accumulates additively. So it maps to signedNotional unchanged, and positionVwap is a derived per-unit price. Likewise the legacy cumulPnl is realized plus unrealized with fees NOT deducted, so it is gross; cumulativeNetPnl is new, and is the quantity D3's identity governs.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PositionState(
    @JsonProperty(value = "accountingKey", required = true) String accountingKey,
    @JsonProperty(value = "stateTime", required = true) long stateTime,
    @JsonProperty(value = "publicationTime", required = true) long publicationTime,
    @JsonProperty(value = "strategyId", required = true) String strategyId,
    @JsonProperty(value = "portfolioId", required = true) String portfolioId,
    @JsonProperty(value = "instrumentId", required = true) String instrumentId,
    @JsonProperty(value = "currency", required = true) String currency,
    @JsonProperty(value = "positionPoint", required = true) String positionPoint,
    @JsonProperty(value = "signedPosition", required = true) long signedPosition,
    @JsonProperty(value = "signedNotional", required = true) BigDecimal signedNotional,
    @JsonProperty(value = "positionVwap", required = true) BigDecimal positionVwap,
    @JsonProperty(value = "cash", required = true) BigDecimal cash,
    @JsonProperty(value = "cumulativeRealizedPnl", required = true) BigDecimal cumulativeRealizedPnl,
    @JsonProperty(value = "cumulativeFees", required = true) BigDecimal cumulativeFees,
    @JsonProperty(value = "cumulativeIncome", required = true) BigDecimal cumulativeIncome,
    @JsonProperty(value = "cumulativeWithholding", required = true) BigDecimal cumulativeWithholding,
    @JsonProperty(value = "cumulativeExternalCashFlow", required = true) BigDecimal cumulativeExternalCashFlow,
    @JsonProperty(value = "valuationStatus", required = true) String valuationStatus,
    @JsonProperty("markPrice") @Nullable BigDecimal markPrice,
    @JsonProperty("markTime") @Nullable Long markTime,
    @JsonProperty("bidPrice") @Nullable BigDecimal bidPrice,
    @JsonProperty("askPrice") @Nullable BigDecimal askPrice,
    @JsonProperty("unrealizedPnl") @Nullable BigDecimal unrealizedPnl,
    @JsonProperty("cumulativeGrossPnl") @Nullable BigDecimal cumulativeGrossPnl,
    @JsonProperty("cumulativeNetPnl") @Nullable BigDecimal cumulativeNetPnl
) implements Datum {

    public PositionState {
        accountingKey = Objects.requireNonNull(accountingKey, "accountingKey");
        strategyId = Objects.requireNonNull(strategyId, "strategyId");
        portfolioId = Objects.requireNonNull(portfolioId, "portfolioId");
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
        currency = Objects.requireNonNull(currency, "currency");
        positionPoint = Objects.requireNonNull(positionPoint, "positionPoint");
        signedNotional = Objects.requireNonNull(signedNotional, "signedNotional");
        positionVwap = Objects.requireNonNull(positionVwap, "positionVwap");
        cash = Objects.requireNonNull(cash, "cash");
        cumulativeRealizedPnl = Objects.requireNonNull(cumulativeRealizedPnl, "cumulativeRealizedPnl");
        cumulativeFees = Objects.requireNonNull(cumulativeFees, "cumulativeFees");
        cumulativeIncome = Objects.requireNonNull(cumulativeIncome, "cumulativeIncome");
        cumulativeWithholding = Objects.requireNonNull(cumulativeWithholding, "cumulativeWithholding");
        cumulativeExternalCashFlow = Objects.requireNonNull(cumulativeExternalCashFlow, "cumulativeExternalCashFlow");
        valuationStatus = Objects.requireNonNull(valuationStatus, "valuationStatus");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.PositionState";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "accountingKey";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "publicationTime";

    @Override public String getDatumKey()  { return accountingKey; }
    @Override public long   getDatumTime() { return publicationTime; }
}
