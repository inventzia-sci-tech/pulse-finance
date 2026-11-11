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
 * Source: schemas/orderflow/corp_action.yaml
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
 * A corporate action changing a position without any trade.
 * One generic datum rather than a taxonomy. An earlier generation of the old code implemented these and its conclusion, as remembered by the author, was that whatever an action is called its effect on a position reduces to at most three corrective factors: a share ratio (splits), a share addend (share dividends, rights issues) and a cash addend (cash dividends). The intermediate generation on disk corroborates it: A_CorpAction declares neutralAddend = 0.0 and neutralMultiplier = 1.0, with a design note explaining that some actions are intrinsically additive and some multiplicative, and that converting between them requires assuming an anchor price, so each is expressed through its own natural adjustment and returns the neutral element for the other.
 * THE RATIO IS TWO INTEGERS, NEVER A PRE-DIVIDED MULTIPLIER. A three-for-one split is exactly 3 as a quantity multiplier, but its price counterpart is one third and a reverse split takes the quantity to a third, neither of which terminates in decimal. Carried as preUnit and aftUnit and applied as a multiply followed by a divide, the division cancels, which is the kernel's first standing rule. The old Split class did keep the ratio as two numbers and divided only at use; the position code around it did not, building a BigDecimal from a double and truncating with a (long) cast under its own TODO.
 * TWO IDENTITIES, BECAUSE ONE CANNOT DO BOTH JOBS. An action is announced, revised, and sometimes cancelled, so it must be recognisable across revisions; and every message must be deduplicable. A single id cannot serve both: the kernel ignores any id it has already applied, so a revision carrying the original's id would be silently discarded, which is the opposite of what a revision must do. So corporateActionId is stable across the action's whole life and groups an original with its revisions, while eventId is unique per message and is what the kernel deduplicates on. A revision is a new event that supersedes a named earlier one, and the superseded event stays in the journal because it is what the earlier state was computed from.
 * THREE TIMES ARE IN PLAY, AND ONLY ONE ORDERS THE REPLAY. exDate and recordDate are data about the action; eventTime is when it reached the engine and is the only one that orders anything, for the same reason the replay boundary is a journal position rather than a timestamp.
 * AN EFFECTED ACTION, NEVER A DECLARATION OR AN ENTITLEMENT. Every message of this type describes something that has happened: shares already split, cash already paid or debited. A declaration and a record-date entitlement are different facts with different consequences, and recognising entitlement would need a receivable, which is a balance-sheet item the accounting does not have: cash and the position are its only assets, so a receivable has to enter equity or net PnL is wrong between record date and payment. Payables on a short that owes but has not yet paid are the same missing item. Both are deferred beyond v1, and an adapter must not map a declaration to this type.
 * COMBINED CASH AND SHARE EFFECTS ARE NOT SUPPORTED IN V1. An action that both scales the quantity and pays cash is held rather than booked, because applying it would have to be one indivisible operation over both and the kernel has one for each separately. Held rather than split into two bookings, which could leave the books half-posted.
 * WHAT THIS CANNOT EXPRESS, DELIBERATELY. A spin-off moves cost basis to a DIFFERENT instrument without changing quantity or cash, which is what applyBasisAdjustment and the basis-adjustment term of the reconciliation identity exist for. None of the three factors describes it: each acts within one instrument, while a basis transfer names two and must balance across them. The initial scope is therefore narrowed to the three factors, and a basis transfer stays the separate input it is today. Carrying the transfer and the instruments it moves basis between is the better eventual shape and the larger job.
 * Withholding tax IS in scope and is implemented: it has a term of its own in the reconciliation identity, kept separate from fees because a reclaim needs tax distinguishable from commission. What remains out of scope, named so each absence is a decision: voluntary actions and elections (the old A_CorpAction carried isVulontary), standalone tax refunds and reclaims, whose signed semantics are deliberately undefined in v1, and fractional-share remainders, which real venues settle in cash and which the kernel refuses rather than truncates.
 *
 * <p>Type ID: {@value #TYPE_ID}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CorpAction(
    @JsonProperty(value = "accountingKey", required = true) String accountingKey,
    @JsonProperty(value = "eventTime", required = true) long eventTime,
    @JsonProperty(value = "eventId", required = true) String eventId,
    @JsonProperty(value = "corporateActionId", required = true) String corporateActionId,
    @JsonProperty("supersedesEventId") @Nullable String supersedesEventId,
    @JsonProperty(value = "instrumentId", required = true) String instrumentId,
    @JsonProperty(value = "strategyId", required = true) String strategyId,
    @JsonProperty(value = "portfolioId", required = true) String portfolioId,
    @JsonProperty(value = "sourceId", required = true) String sourceId,
    @JsonProperty(value = "explanation", required = true) String explanation,
    @JsonProperty(value = "sharePreUnit", required = true) long sharePreUnit,
    @JsonProperty(value = "shareAftUnit", required = true) long shareAftUnit,
    @JsonProperty(value = "shareAddend", required = true) long shareAddend,
    @JsonProperty(value = "cashAddend", required = true) BigDecimal cashAddend,
    @JsonProperty("grossIncomeCurrency") @Nullable String grossIncomeCurrency,
    @JsonProperty("withholdingCurrency") @Nullable String withholdingCurrency,
    @JsonProperty("cashCurrency") @Nullable String cashCurrency,
    @JsonProperty("grossIncomeAmount") @Nullable BigDecimal grossIncomeAmount,
    @JsonProperty("withholdingAmount") @Nullable BigDecimal withholdingAmount
) implements Datum {

    public CorpAction {
        accountingKey = Objects.requireNonNull(accountingKey, "accountingKey");
        eventId = Objects.requireNonNull(eventId, "eventId");
        corporateActionId = Objects.requireNonNull(corporateActionId, "corporateActionId");
        instrumentId = Objects.requireNonNull(instrumentId, "instrumentId");
        strategyId = Objects.requireNonNull(strategyId, "strategyId");
        portfolioId = Objects.requireNonNull(portfolioId, "portfolioId");
        sourceId = Objects.requireNonNull(sourceId, "sourceId");
        explanation = Objects.requireNonNull(explanation, "explanation");
        cashAddend = Objects.requireNonNull(cashAddend, "cashAddend");
    }

    public static final String TYPE_ID      = "com.inventzia.pulse.finance.schemas.orderflow.CorpAction";
    public static final int    TYPE_VERSION = 1;

    /** Record component carrying the routing key ({@code x-datum-key}). */
    public static final String DATUM_KEY_FIELD  = "accountingKey";
    /** Record component carrying the routing time ({@code x-datum-time}). */
    public static final String DATUM_TIME_FIELD = "eventTime";

    @Override public String getDatumKey()  { return accountingKey; }
    @Override public long   getDatumTime() { return eventTime; }
}
