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
# Source: schemas/position_state.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from decimal import Decimal
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class PositionState(BaseModel):
    """
    The full reported state of one position: what is booked, and what it is currently worth. Ported from com.algotrading.cep.finance.data.position.PositionState, the original's 361-line snapshot of nine Money fields. The forks that shaped this are recorded in docs/spec-position-state.md; the resolutions are F1-view, F2-B, F3-drop, F4-nullable. A PUBLISHED VIEW, NOT A RECOVERY RECORD (F1). The original conflated the two, which is why it lacked everything recovery actually needs: it carries no applied-event ids, no replay boundary and no reporting baseline, so restoring from one silently resets PnL and re-admits every applied fill. The recovery record is a file, not a datum (D4c), and PositionSnapshot is its accounting half. Treating a PositionState as a checkpoint would reintroduce exactly the defects D4 exists to prevent. WHAT IS BOOKED IS REQUIRED; WHAT IS VALUED IS NOT. This is the division the type is built around. Cash, position, cost basis, realized PnL, fees and external cash flows are facts the kernel has committed, so they are always present. The mark and everything derived from it are nullable, because a position can legitimately have no valuation: a quote may never have arrived, or the instrument may have been delisted or moved out of the followed universe, which the old system handled with a second "blacklist" state file. A quote changes valuation, not booked cost. UNAVAILABLE IS NOT ZERO. The legacy type could not express the difference, because Money had no absent state and the code used NaN as the sentinel, with commented-out NaN debugging left in the source. A nullable decimal says "unknown" without a magic value and without a floating-point type, and valuationStatus says why. A restored manager must not republish a last-known mark as a live one. TWO FIELDS ARE CONVERSIONS RATHER THAN RENAMES, which an earlier draft of the spec got wrong. The legacy posVwap is a signed cost NOTIONAL, not a per-unit price: getUnitVwap() divides on read and the field accumulates additively. So it maps to signedNotional unchanged, and positionVwap is a derived per-unit price. Likewise the legacy cumulPnl is realized plus unrealized with fees NOT deducted, so it is gross; cumulativeNetPnl is new, and is the quantity D3's identity governs.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.PositionState"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "accounting_key"
    DATUM_TIME_FIELD: ClassVar[str] = "publication_time"

    accounting_key: str = Field(alias="accountingKey")
    """The routing key: the canonical encoding of the accounting identity triple (strategyId, portfolioId, instrumentId), identical in form to the key Execution, Cost, EventVoid and CorpAction carry. See AccountingIdentity.
Beacon routes one-to-one per (topic, key), so keying on the instrument alone would allow a single publisher per instrument and two strategies holding CL would contend for one slot with indistinguishable payloads. The original kept them apart by encoding the strategy in the topic name (POS-STATE-PUB_<strategyId>), which is the implicit dependence on naming that D4a removed"""
    state_time: int = Field(alias="stateTime")
    """The accounting time: when this state held, in epoch milliseconds. For a point driven by a booking it is the event's business time; for one driven by a new mark it is the quote's observation time, which is the moment the valuation became true.
WHY THERE ARE TWO TIMES ON THIS MESSAGE. stateTime is when the position held; the publication time is when this message was put on the bus. They are the same for a point published as it is booked, and they differ exactly when something was delayed: an event held waiting for its instrument description is booked when the description arrives, and a point retained through a failed publication reaches the bus later still. The old A_Datum distinguished datumTime from publish and receive time for the same reason, and collapsing them here cost more than the field saved.
One of the two has to be the routing time, and it has to be this one. The bus refuses an event stamped before the current simulation time, so a point published under the accounting time of a transition that happened earlier is not merely confusing, it cannot be published at all: a release across a tick boundary was booked, retained and permanently unsendable. Routing on the publication time makes it sendable; carrying the accounting time as an ordinary field means nothing is lost by doing so"""
    publication_time: int = Field(alias="publicationTime")
    """The routing time: when this message was published, in epoch milliseconds. At or after stateTime, never before. See stateTime for why the two are separate"""
    strategy_id: str = Field(alias="strategyId")
    """The strategy whose position this is. One component of the accounting identity (D4a), carried as its own field so a consumer can filter and group without parsing the key"""
    portfolio_id: str = Field(alias="portfolioId")
    """The portfolio whose position this is. One component of the accounting identity (D4a)"""
    instrument_id: str = Field(alias="instrumentId")
    """The instrument. One component of the accounting identity, and no longer the routing key"""
    currency: str
    """The currency every monetary field here is denominated in, as a three-letter ISO 4217 code. From the original's java.util.Currency, which does not survive a cross-language wire format. It is the instrument's settlement currency, which the kernel enforces on every input"""
    position_point: str = Field(alias="positionPoint")
    """Why this state point exists, as a string code: ID_TRD for a fill, CASHFLOW for a charge, ID_MARK for a new mark, and the rest of the original PositionPoint vocabulary.
From the original's posStatePoint. A string code rather than an enum because pulse-data's generators have no enum support yet; validated at application level until they do"""
    signed_position: int = Field(alias="signedPosition")
    """Signed position size: positive long, negative short, zero flat. From the original's sgndPos.
An int64, which forecloses fractional quantities. D1 decided this for v1 and the kernel refuses any trade that would overflow it before committing, so this field cannot be reached in a state it could not express"""
    signed_notional: Decimal = Field(alias="signedNotional")
    """The signed cost basis: quantity x price accumulated, carrying no contract multiplier.
The legacy posVwap UNCHANGED IN VALUE, under an honest name. It is the accounting source of truth, and it is carried alongside the divided positionVwap so a consumer needing exact accounting has it without re-multiplying a rounded price"""
    position_vwap: Decimal = Field(alias="positionVwap")
    """The volume-weighted average price per unit at which the position was acquired, or 0 when flat.
DERIVED, not carried: signedNotional divided by signedPosition at scale 12, which is the only division the kernel performs for reporting and which no accounting figure is computed from. Zero when flat, because no average price exists; a consumer tells "flat" from "acquired at zero" by reading signedPosition, as the original did"""
    cash: Decimal
    """Cash held, from the original unchanged. A booked fact, so always present"""
    cumulative_realized_pnl: Decimal = Field(alias="cumulativeRealizedPnl")
    """Realized trading PnL, gross of fees, since the reporting baseline. The original's cumulRealzdPnl, renamed only"""
    cumulative_fees: Decimal = Field(alias="cumulativeFees")
    """Fees and charges accumulated, from the original's cumulFee. Renamed only. The fees term of D3's reconciliation identity"""
    cumulative_income: Decimal = Field(alias="cumulativeIncome")
    """Income earned on the holding since the reporting baseline, GROSS of withholding.
A term of the reconciliation identity in its own right (D3), because a distribution is neither trading profit nor an external contribution. Signed: a short position is debited the distribution it owes, so this can be negative.
A booked fact, so always present, and 0 when nothing has been distributed. Note the difference from a null valuation field: zero income is a fact, where a null mark is an absence"""
    cumulative_withholding: Decimal = Field(alias="cumulativeWithholding")
    """Tax withheld at source on that income since the reporting baseline, as a positive deduction.
Accumulated separately from cumulativeFees rather than folded into it: both subtract from net PnL, so folding would be arithmetically correct and would destroy what the distinction is for, which is that a reclaim needs tax distinguishable from commission"""
    cumulative_external_cash_flow: Decimal = Field(alias="cumulativeExternalCashFlow")
    """Cash paid in or taken out that is not trading profit, from the original's cumulCashPaidRcvd. Renamed to match D3's vocabulary"""
    valuation_status: str = Field(alias="valuationStatus")
    """Whether this position can currently be valued, and if not why: AVAILABLE, NO_QUOTE or UNMARKABLE.
AVAILABLE means markPrice and the figures derived from it are present. NO_QUOTE means no quote has been observed for the instrument yet. UNMARKABLE means the instrument cannot be marked at all, the delisted or renamed case the old system kept in a separate blacklist file; it is defined here but not yet produced, because no input declares an instrument untracked.
Required, and the reason the mark-dependent fields can be nullable without ambiguity: a consumer never has to guess whether a null means zero, missing data or an unmarkable instrument"""

    mark_price: Optional[Decimal] = Field(None, alias="markPrice")
    """The price the position is currently valued at: the mid, (bidPrice + askPrice) / 2, computed exactly.
Null unless valuationStatus is AVAILABLE. From the original's posStateMarkPrice, which was a Money and so could not be absent"""
    mark_time: Optional[int] = Field(None, alias="markTime")
    """When the market that produced markPrice was observed, from the quote's own quoteTime.
Null unless valuationStatus is AVAILABLE. Carried because there is deliberately no staleness policy yet: a freshness horizon needs a clock and the manager is clockless, so this is the only means a consumer has of judging whether a mark is fresh enough for its purpose"""
    bid_price: Optional[Decimal] = Field(None, alias="bidPrice")
    """The bid behind the mark, when there was one. Null when unquoted or one-sided.
These are the two Money fields the original carried WITHOUT its own (S) marker, the author's note that they are instantaneous observations rather than recoverable state (F4). Carried so a consumer wanting conservative or side-dependent marking can compute it without a second subscription"""
    ask_price: Optional[Decimal] = Field(None, alias="askPrice")
    """The ask behind the mark, when there was one. Null when unquoted or one-sided"""
    unrealized_pnl: Optional[Decimal] = Field(None, alias="unrealizedPnl")
    """Mark-to-market profit on the open position: (signedPosition x markPrice - signedNotional) x multiplier, computed exactly from the notional rather than from the rounded VWAP.
Null unless valuationStatus is AVAILABLE, because it is the figure the mark produces"""
    cumulative_gross_pnl: Optional[Decimal] = Field(None, alias="cumulativeGrossPnl")
    """Realized plus unrealized, with fees, withholding and income all excluded.
The legacy cumulPnl unchanged in value. Named Gross because that is what the legacy arithmetic computes: an earlier draft of the spec called it cumulativeNetPnl, which was wrong. Null unless valuationStatus is AVAILABLE, since unrealized is a term of it"""
    cumulative_net_pnl: Optional[Decimal] = Field(None, alias="cumulativeNetPnl")
    """The figure D3's reconciliation identity actually governs, and which the original never computed: cumulativeGrossPnl plus cumulativeIncome, minus cumulativeWithholding and cumulativeFees.
New. Null unless valuationStatus is AVAILABLE, for the same reason as gross"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.accounting_key

    @property
    def datum_time(self) -> int:
        return self.publication_time
