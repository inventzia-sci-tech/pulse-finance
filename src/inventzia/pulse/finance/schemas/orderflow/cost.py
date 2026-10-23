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
# Source: schemas/orderflow/cost.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from decimal import Decimal
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class Cost(BaseModel):
    """
    A charge against the account, arriving as its own event rather than on a fill. WHY "Cost" AND NOT "FeeCharged". A commission is only the commonest charge. Exchange and clearing fees, regulatory levies, borrow and financing charges, custody and settlement costs are all the same shape: an amount in a currency, attributable to a position, that reduces cash without changing the position. A narrow name would have invited a near-identical datum per charge family, which is how the old code arrived at eleven overlapping message classes. The free-text explanation field says what a given charge actually is. WHY A STANDALONE EVENT. A charge frequently arrives after the execution it belongs to, from a different message or a different source entirely, so it cannot always ride on Execution. D4a is what makes this safe: every mutating input carries a mandatory event id drawn from one shared applied-id set, so a replayed charge is deduplicated exactly as a replayed trade is. Before that, applyFee took no id at all and a replayed fee double-charged while the trade beside it deduplicated correctly, leaving the books internally consistent and simply wrong. ROUTING IS BY DEFINITION, NOT BY READING THE TEXT. This datum maps to exactly one kernel entry point, PositionTracker.applyFeeInCurrency(amount, currency, eventId): it reduces cash and accumulates cumulativeFees, which is the fees term of the five-term reconciliation identity. That is the definition of Cost, not a property of a particular charge. The alternative entry points are not interchangeable with it (applyExternalCashFlow keeps an amount out of PnL entirely, and applyBasisAdjustment moves cost basis), and explanation is free text, which cannot be parsed to choose between them. So anything that is economically not a cost against PnL is a different event, not a Cost with an unusual explanation. If per-kind analytics are wanted later, a closed costType code can be added beside the free text and validated at application level, as positionPoint is; what must not happen is routing decided by prose. WHAT THE KERNEL REFUSES TODAY, SO AN ADAPTER MUST NOT PRETEND OTHERWISE. applyFee validates with requirePositive, which rejects zero and negative. A rebate or refund is therefore representable here and NOT yet bookable, and must be surfaced for reconciliation until an explicit rebate policy exists. The same holds for a charge of exactly zero, which should not be produced at all: an unknown charge is absent, not zero. Note the kernel's two fee paths disagree about zero, since applyTrade's fee-bearing overload accepts it; reconciling them is an open decision recorded in the accounting spec rather than papered over here. DOUBLE-CHARGING IS THE RISK THIS SCHEMA CANNOT CLOSE ALONE. Execution.commission may describe the same charge as a Cost that follows it. If both are treated as authoritative the charge is booked twice, and because each path is individually correct the reconciliation identity still holds, so nothing detects it. Each adapter must state which path owns the charge for its source, and whether a later Cost supplements or replaces an amount already carried on the fill.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.orderflow.Cost"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "accounting_key"
    DATUM_TIME_FIELD: ClassVar[str] = "event_time"

    accounting_key: str = Field(alias="accountingKey")
    """The routing key: the canonical encoding of the accounting identity triple (strategyId, portfolioId, instrumentId), identical in form and meaning to Execution's. Composed by the adapter; see AccountingIdentity for the encoding and why it is collision-free"""
    event_time: int = Field(alias="eventTime")
    """The business time of the charge, in epoch milliseconds: when it was incurred, as the source reports it, not when the message arrived. A charge routinely arrives well after the activity that caused it, which is the ordinary case rather than the exception, and is another reason the replay boundary is a journal position rather than a timestamp"""
    event_id: str = Field(alias="eventId")
    """The identity the kernel deduplicates on, mandatory because every mutating input takes one (D4a). Adapter-composed and source-scoped exactly as Execution's is, and never a bare external id, since an external charge id is unique only within its issuing source and business day"""
    instrument_id: str = Field(alias="instrumentId")
    """The instrument this charge is attributable to. One component of the accounting identity"""
    strategy_id: str = Field(alias="strategyId")
    """The strategy whose position bears this charge. One component of the accounting identity (D4a). A charge whose attribution cannot be resolved is held in the durable quarantine and surfaced for reconciliation, never booked against a guessed attribution"""
    portfolio_id: str = Field(alias="portfolioId")
    """The portfolio whose position bears this charge. One component of the accounting identity (D4a)"""
    source_id: str = Field(alias="sourceId")
    """The source that produced this message: the broker, venue or adapter namespace that scopes every external identifier on it. Required for the same reason as on Execution: two sources may legitimately issue the same charge id, and nothing can separate them afterwards if the namespace was not recorded at ingestion"""
    amount: Decimal
    """The charge, in currency. Positive reduces cash, matching the kernel's applyFee, which subtracts from cash and adds to cumulativeFees.
Exact decimal, never a double. The old model's commission fields were doubles defaulting to Double.NaN, and the old Money type lost 2.88 on a single clone of 123456789.12.
Unconstrained in sign on the wire because rebates and refunds exist, but see the type description: the kernel refuses a non-positive fee today, so a non-positive amount here is representable and not yet bookable"""
    currency: str
    """The currency of amount, as a currency code. Checked against InstrumentSpec.currency by applyFeeInCurrency, which refuses a mismatch rather than booking a charge in the wrong currency. This is why the currency-checked entry point is the one named above: the bare applyFee would accept a mis-denominated charge silently"""
    explanation: str
    """What this charge is, in free text: "exchange clearing fee", "overnight borrow", "regulatory transaction fee", "custody".
Required, not optional. A charge whose nature is unrecorded cannot be reconciled against a broker statement afterwards, and a generic type without it would be strictly worse than the narrow per-charge datums it replaces. It is documentation for a human and for reconciliation; it is never parsed to make a booking decision, because routing is by definition (see the type description)"""

    venue_charge_id: Optional[str] = Field(None, alias="venueChargeId")
    """The source's own identity for this charge, where it provides one, scoped by sourceId.
Business identity, not the deduplication key, exactly as venueExecutionId is on Execution. This is what a reconciliation against a broker statement matches on. Optional because many sources bill in aggregate without a per-charge identifier"""
    venue_execution_id: Optional[str] = Field(None, alias="venueExecutionId")
    """The execution this charge relates to, where the source says so: the venue's ExecID for that fill.
Optional, and deliberately not a foreign key to be resolved before booking. A charge is attributable to the position by accountingKey alone, so it books whether or not the originating fill is identifiable. Carried because it is what lets a reconciliation line a charge up against its trade, and what would let a future policy decide that this charge supersedes an amount already carried in that Execution's commission"""
    client_order_id: Optional[str] = Field(None, alias="clientOrderId")
    """The order this charge relates to, where the source says so. Optional, for the same reason as venueExecutionId"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.accounting_key

    @property
    def datum_time(self) -> int:
        return self.event_time
