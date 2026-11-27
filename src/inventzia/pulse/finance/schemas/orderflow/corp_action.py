# SPDX-License-Identifier: AGPL-3.0-or-later OR LicenseRef-Inventzia-Commercial
# Copyright (c) 2013-2026 Magrino Bini, Paola Apruzzese, Inventzia Science and Technology Ltd.
#
# This file is part of pulse-data.
#
# pulse-data is dual-licensed:
#   - Under the GNU Affero General Public License v3.0 or later (see LICENSE-AGPL-3.0).
#   - Under a commercial license (see LICENSE-COMMERCIAL.txt).
#     Contact operations@inventzia.com.
#
# THIS FILE IS GENERATED. DO NOT EDIT MANUALLY.
# Source: schemas/orderflow/corp_action.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from decimal import Decimal
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class CorpAction(BaseModel):
    """
    A corporate action changing a position without any trade. One generic datum rather than a taxonomy. An earlier generation of the old code implemented these and its conclusion, as remembered by the author, was that whatever an action is called its effect on a position reduces to at most three corrective factors: a share ratio (splits), a share addend (share dividends, rights issues) and a cash addend (cash dividends). The intermediate generation on disk corroborates it: A_CorpAction declares neutralAddend = 0.0 and neutralMultiplier = 1.0, with a design note explaining that some actions are intrinsically additive and some multiplicative, and that converting between them requires assuming an anchor price, so each is expressed through its own natural adjustment and returns the neutral element for the other. THE RATIO IS TWO INTEGERS, NEVER A PRE-DIVIDED MULTIPLIER. A three-for-one split is exactly 3 as a quantity multiplier, but its price counterpart is one third and a reverse split takes the quantity to a third, neither of which terminates in decimal. Carried as preUnit and aftUnit and applied as a multiply followed by a divide, the division cancels, which is the kernel's first standing rule. The old Split class did keep the ratio as two numbers and divided only at use; the position code around it did not, building a BigDecimal from a double and truncating with a (long) cast under its own TODO. TWO IDENTITIES, BECAUSE ONE CANNOT DO BOTH JOBS. An action is announced, revised, and sometimes cancelled, so it must be recognisable across revisions; and every message must be deduplicable. A single id cannot serve both: the kernel ignores any id it has already applied, so a revision carrying the original's id would be silently discarded, which is the opposite of what a revision must do. So corporateActionId is stable across the action's whole life and groups an original with its revisions, while eventId is unique per message and is what the kernel deduplicates on. A revision is a new event that supersedes a named earlier one, and the superseded event stays in the journal because it is what the earlier state was computed from. THREE TIMES ARE IN PLAY, AND ONLY ONE ORDERS THE REPLAY. exDate and recordDate are data about the action; eventTime is when it reached the engine and is the only one that orders anything, for the same reason the replay boundary is a journal position rather than a timestamp. AN EFFECTED ACTION, NEVER A DECLARATION OR AN ENTITLEMENT. Every message of this type describes something that has happened: shares already split, cash already paid or debited. A declaration and a record-date entitlement are different facts with different consequences, and recognising entitlement would need a receivable, which is a balance-sheet item the accounting does not have: cash and the position are its only assets, so a receivable has to enter equity or net PnL is wrong between record date and payment. Payables on a short that owes but has not yet paid are the same missing item. Both are deferred beyond v1, and an adapter must not map a declaration to this type. COMBINED CASH AND SHARE EFFECTS ARE NOT SUPPORTED IN V1. An action that both scales the quantity and pays cash is held rather than booked, because applying it would have to be one indivisible operation over both and the kernel has one for each separately. Held rather than split into two bookings, which could leave the books half-posted. WHAT THIS CANNOT EXPRESS, DELIBERATELY. A spin-off moves cost basis to a DIFFERENT instrument without changing quantity or cash, which is what applyBasisAdjustment and the basis-adjustment term of the reconciliation identity exist for. None of the three factors describes it: each acts within one instrument, while a basis transfer names two and must balance across them. The initial scope is therefore narrowed to the three factors, and a basis transfer stays the separate input it is today. Carrying the transfer and the instruments it moves basis between is the better eventual shape and the larger job. Withholding tax IS in scope and is implemented: it has a term of its own in the reconciliation identity, kept separate from fees because a reclaim needs tax distinguishable from commission. What remains out of scope, named so each absence is a decision: voluntary actions and elections (the old A_CorpAction carried isVulontary), standalone tax refunds and reclaims, whose signed semantics are deliberately undefined in v1, and fractional-share remainders, which real venues settle in cash and which the kernel refuses rather than truncates.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.orderflow.CorpAction"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "accounting_key"
    DATUM_TIME_FIELD: ClassVar[str] = "event_time"

    accounting_key: str = Field(alias="accountingKey")
    """The routing key: the canonical encoding of the accounting identity triple (strategyId, portfolioId, instrumentId), identical in form to the key Execution, Cost and EventVoid carry. See AccountingIdentity"""
    event_time: int = Field(alias="eventTime")
    """When this message reached the engine, in epoch milliseconds. The only one of the three times here that orders anything: a replay applies events in journal order, and exDate is data about the action rather than a position in the stream"""
    event_id: str = Field(alias="eventId")
    """The identity the kernel deduplicates on, mandatory because every mutating input carries one (D4a). Unique and immutable per message, including per revision.
Distinct from corporateActionId below, and the distinction is load-bearing: the kernel ignores an id it has already applied, so a revision reusing the original's id would be discarded rather than applied"""
    corporate_action_id: str = Field(alias="corporateActionId")
    """The action's own identity, stable across its whole life: announcement, revisions, cancellation.
What groups a corrective message with what it corrects. Not used for deduplication, because it deliberately repeats"""
    instrument_id: str = Field(alias="instrumentId")
    """The instrument affected. One component of the accounting identity"""
    strategy_id: str = Field(alias="strategyId")
    """The strategy whose position is affected. One component of the accounting identity (D4a)"""
    portfolio_id: str = Field(alias="portfolioId")
    """The portfolio whose position is affected. One component of the accounting identity (D4a)"""
    source_id: str = Field(alias="sourceId")
    """The source that produced this message, scoping every external identifier on it"""
    explanation: str
    """What the action is, in free text: "2-for-1 split", "quarterly cash dividend", "rights issue".
Required, for the same reason as on Cost: an action whose nature is unrecorded cannot be reconciled against a custodian statement afterwards. It is documentation, never parsed to decide what to apply: the factors below decide that, so routing never depends on prose"""
    share_pre_unit: int = Field(alias="sharePreUnit")
    """The units held before, in the share ratio. 1 and sharePreUnit = 1 with aftUnit = 1 is the neutral ratio, meaning no quantity scaling.
Two integers rather than a decimal multiplier: see the note on the type. The old A_CorpAction's neutralMultiplier was 1.0 for the same purpose, expressed as a double"""
    share_aft_unit: int = Field(alias="shareAftUnit")
    """The units held after, in the share ratio. A two-for-one split is preUnit 1, aftUnit 2; a one-for-three reverse split is preUnit 3, aftUnit 1"""
    share_addend: int = Field(alias="shareAddend")
    """Shares added, positive or negative, at no cost: a share dividend or a rights issue. 0 is the neutral addend, matching the old A_CorpAction's neutralAddend.
Whole units, because PositionState.signedPosition is an int64 (D1)"""
    cash_addend: Decimal = Field(alias="cashAddend")
    """The NET cash this distribution moves: what actually arrives, or is debited. 0 is neutral.
Exactly grossIncomeAmount minus withholdingAmount, and the manager refuses the message if it is not: three amounts that can disagree are three chances for the books to be wrong in a way nothing detects, so the redundancy is checked rather than trusted.
Booked through the income and withholding terms of the reconciliation identity (D3). A distribution is neither trading profit nor an external contribution: booking it as an external cash flow would keep the identity whole while excluding it from performance, which understates total return on a dividend-paying holding, and booking it as realised PnL would include it while calling it trading profit"""

    supersedes_event_id: Optional[str] = Field(None, alias="supersedesEventId")
    """The event id this message replaces, when it is a revision or a cancellation.
Absent on an original announcement. A revision is a new event naming an earlier one rather than an edit to it, which is the same supersession rule EventVoid follows, and the superseded event stays in the journal because it is what the earlier state was computed from"""
    gross_income_currency: Optional[str] = Field(None, alias="grossIncomeCurrency")
    """The currency grossIncomeAmount is denominated in, as a three-letter ISO 4217 code.
Required whenever this action has a cash effect, and absent when it has none: a split moves no money, so it has no denomination, and forcing one would be inventing a fact.
Validated against the instrument's settlement currency, and against the other two cash currencies, before anything is booked. A distribution paid in another currency, which is ordinary for an ADR, needs an FX rate and a conversion policy that does not exist, so it is quarantined rather than converted at a guessed rate"""
    withholding_currency: Optional[str] = Field(None, alias="withholdingCurrency")
    """The currency withholdingAmount is denominated in, as a three-letter ISO 4217 code.
Stated separately from the income currency rather than assumed to match it, because the two genuinely come from different places: an adapter commonly reads the gross from one feed field and the tax from another, and those fields have been seen to differ in denomination and in scale, GBP against GBp being the classic. One shared currency field cannot express that disagreement, so it cannot detect it either; three fields that must agree can.
Required whenever this action has a cash effect, zero withholding included. A payment is one event in one denomination, so stating that no tax was withheld in USD asserts nothing the message does not already know, and leaving it blank would make the absence of tax indistinguishable from an adapter that forgot the field"""
    cash_currency: Optional[str] = Field(None, alias="cashCurrency")
    """The currency cashAddend, the net movement, is denominated in, as a three-letter ISO 4217 code.
Required whenever this action has a cash effect. Checked for equality with the other two and with the instrument's settlement currency: an arithmetic identity across amounts in different denominations is not an identity, so the subtraction check on the amounts is only meaningful once all three are known to share a currency"""
    gross_income_amount: Optional[Decimal] = Field(None, alias="grossIncomeAmount")
    """Income before tax, SIGNED. Positive when a holding is paid; negative when a short position is debited, since the holder of a short owes the distribution.
Signed deliberately, unlike a fee, which must be positive. The sign carries the direction, and conflating the two is what made a rebate unbookable through the fee path.
Never derived from the position held. Entitlement is fixed at the record date and the position now may differ from the position then, so computing a distribution from current holdings would be wrong exactly when it mattered. The source supplies it"""
    withholding_amount: Optional[Decimal] = Field(None, alias="withholdingAmount")
    """Tax withheld at source, as a POSITIVE deduction, or 0 when none was withheld.
Accumulated separately from fees rather than folded into them. Both subtract from net PnL, so folding would be arithmetically correct and would destroy the only thing the distinction is for: a reclaim needs tax distinguishable from commission.
Negative is refused. A refund or reclaim is a different event whose signed semantics are deliberately undefined in v1; the separate accumulator is what keeps one addable later without a further change to the identity.
Absent means zero, as does an absent grossIncomeAmount. Both fields postdate the first version of this type, so a payload written before them has neither, and zero is the true value in such a message: the terms it predates could not have been non-zero. That is the same argument the snapshot accumulators use, and it is what lets an old split record replay instead of reading as corruption. A new distribution that omits them is still caught, because the three amounts must agree and zero minus zero is not a non-zero net"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.accounting_key

    @property
    def datum_time(self) -> int:
        return self.event_time
