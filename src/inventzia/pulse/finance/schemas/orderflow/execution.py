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
# Source: schemas/orderflow/execution.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from decimal import Decimal
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class Execution(BaseModel):
    """
    One individual fill: a quantity of an instrument traded at a price, at a point in time. Ported from com.algotrading.cep.finance.data.marketdata.exchange.Fill (an A_TrdMsg). This is the authoritative accounting input for a trade. It is deliberately NOT the equivalent of a FIX ExecutionReport, which also carries order-state transitions that have no position effect; those become their own types in the order-lifecycle family. WHAT THIS DATUM IS FOR. A position manager consumes it and calls PositionTracker.applyTrade(side, quantity, price, eventId), or the fee-bearing overload. Nothing else in the system may book a trade. In particular cumulativeQuantity below is order-state evidence and must never be booked as a trade, and a status report carrying a cumulative filled quantity is not permission to book that quantity again. THREE IDENTITIES, DELIBERATELY SEPARATE. The old Fill carried both filExchId and executionId without distinguishing their jobs, and the position manager deduplicated on whichever was populated.    eventId          - what the kernel deduplicates on. Adapter-composed and source-scoped; see                      its own description. An id already applied is ignored, which is why a                      revision or correction must arrive as a NEW event id rather than reusing one.   venueExecutionId - the venue's own identity for this fill (FIX ExecID 17). Business identity:                      what a reconciliation or a bust references, not what dedup keys on.   accountingKey    - the routing key, a canonical encoding of the accounting identity triple.  ABSENCE IS ABSENCE. The old Fill defaulted filCommission and filSlippage to Double.NaN, and the old position code still carries commented-out NaN debugging as evidence of the trouble that caused. Optional fields here are simply absent when unknown, and an absent commission is not a commission of zero. WHAT IS NOT HERE, DELIBERATELY. No instrument multiplier, currency scale or quantity scale: D1 put those on InstrumentSpec beside the events, and the adapter resolves the spec before booking. No signDigits, which was a float-precision artefact an exact decimal makes meaningless. No slippage, which is derived analytics rather than an accounting input. No isDummy, which was a simulation flag keyed off a magic order id; simulation belongs to the exchange simulator. No order type, which belongs on the order. No trader, firm or counterparty attribution: that is a regulatory axis distinct from accounting attribution, out of scope for v1 rather than forgotten. No publishedTime or receivedTime, matching the CdfBar precedent: publish and receive provenance belongs to the engine's run recording, not to every domain datum. (A published PositionState does carry publicationTime, but as its routing time, not as provenance.)
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.orderflow.Execution"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "accounting_key"
    DATUM_TIME_FIELD: ClassVar[str] = "event_time"

    accounting_key: str = Field(alias="accountingKey")
    """The routing key: a canonical encoding of the accounting identity triple (strategyId, portfolioId, instrumentId), whose three components are also carried separately below.
Redundant by construction, and deliberately so. Beacon's subscriber routing is one-to-one per (topic, key) and refuses a conflicting registration, so keying on instrumentId alone would permit exactly one subscriber per instrument and two strategies trading the same instrument could not each receive their fills. The old system avoided that by encoding the strategy in the topic name (POS-STATE-PUB_<strategyId>), which is the implicit dependence on naming that D4a removed. Carrying the composite as a field makes routing agree with the accounting identity instead of with a topic's name, while the separate components stay readable and queryable.
The adapter composes it; a consistency test asserts it always equals the canonical encoding of this datum's own strategyId, portfolioId and instrumentId"""
    event_time: int = Field(alias="eventTime")
    """The business time of the execution, in epoch milliseconds: when the trade happened, as the source reports it. The old A_Datum called this datumTime.
This is the time that orders a replay, and it is not interchangeable with the moment the message reached the engine. A fill can arrive late, carrying an eventTime earlier than records already journalled, which is exactly why the replay boundary is a journal position rather than a timestamp (D4b). An adapter must not overwrite this with its own clock"""
    event_id: str = Field(alias="eventId")
    """The identity the accounting kernel deduplicates on, mandatory because every mutating input takes one (D4a).
NOT a bare venue execution id. A venue's ExecID is unique only within its issuing source and session or business day, so the adapter composes a source-scoped identity from a versioned tuple of source namespace, issuing scope, message kind and source event id, encoded collision-free into this string. The adapter's contract states which account, business-day or epoch fields its venue requires.
Retransmission of the same logical event must preserve this id: a fresh value per received copy would defeat deduplication entirely. Conversely, a changed payload under an already-seen id is a conflict to report, not an ordinary duplicate to discard"""
    instrument_id: str = Field(alias="instrumentId")
    """The instrument traded. One component of the accounting identity.
The old position manager keyed its trackers by the fill's datum key and fell back to the fill's instrument id when the key was not a known security for the strategy. Here the two are separate fields with separate jobs, so no fallback is needed"""
    strategy_id: str = Field(alias="strategyId")
    """The strategy whose position this execution belongs to. One component of the accounting identity (D4a).
New: the old Fill carried no strategy at all, and a MonoStrategyPositionManager could assume one strategy per manager with the topic name encoding which. TradeReportMessage carried a strategyId, but a report is not the event. Making it explicit here is what lets a manager attribute a fill without consulting a topic name.
An execution whose attribution cannot be resolved must be held in the durable quarantine and surfaced for reconciliation, never booked against a guessed or provisional attribution"""
    portfolio_id: str = Field(alias="portfolioId")
    """The portfolio whose position this execution belongs to. One component of the accounting identity (D4a). New for the same reason as strategyId"""
    source_id: str = Field(alias="sourceId")
    """The source that produced this message: the broker, venue or adapter namespace that scopes every external identifier on it, including venueExecutionId and venueOrderId.
Required rather than optional, because identity composition is meaningless without it: two brokers may legitimately issue the same ExecID, and nothing can tell them apart afterwards if the namespace was not recorded at ingestion. Ports from the old Fill's brokerId, whose default was the literal string 'none', so it could not distinguish an absent broker from an unrecorded one"""
    side: str
    """The direction of this fill: BUY or SELL.
Narrowed from the old seven-value encoding, which distinguished intent as well as direction: ORDERSIDE_SELLOPEN (sell short) from ORDERSIDE_SELLCLOSE (cover long), ORDERSIDE_BUYOPEN from ORDERSIDE_BUYCOVER, plus BUYUNKNOWN, SELLUNKNOWN and CHOICE. That intent is not an input here, because the kernel derives it: TradeOutcome.Kind reports OPEN, ADD, REDUCE, CLOSE or REVERSE from the signed position the trade actually met. A message asserting its own effect could contradict the position it was applied to, and then two sources of truth would disagree with no way to adjudicate. Direction is reported; effect is computed.
A string code rather than an enum because pulse-data's generators have no enum support yet; validated at application level until they do. This is a generator limitation, not a modelling choice"""
    quantity: int
    """The quantity filled by this execution alone, as a positive magnitude. Direction lives in side, matching the kernel's applyTrade, which requires a strictly positive quantity and takes the Side separately.
An int64 of whole units, which forecloses fractional quantities. D1 decided this for v1 and capped InstrumentSpec.quantityScale at WIRE_MAX_QUANTITY_SCALE = 0 to match, so an adapter receiving a fractional quantity must reject it rather than truncate it. Widening this is a wire version bump on both sides together"""
    price: Decimal
    """The price per unit at which this execution traded.
Exact decimal, not the original's double. The old Money type routed every read and clone through float, which lost 2.88 on a single clone of 123456789.12: the measured defect that makes the old monetary model unportable as-is.
May be zero or negative. The kernel's requireFinitePrice deliberately checks presence without checking positivity, because negative settlement prices are real"""
    currency: str
    """The currency of price and commission, as a currency code.
A code rather than the old java.util.Currency, which does not survive a cross-language wire format. The kernel checks it against InstrumentSpec.currency and refuses a mismatch, so a fill in the wrong currency is rejected rather than silently booked"""
    venue_execution_id: str = Field(alias="venueExecutionId")
    """The venue's own identity for this fill, FIX ExecID (17), scoped by sourceId.
Business identity, not the deduplication key: see eventId. This is what a bust or correction references (FIX ExecRefID 19) and what a reconciliation against a broker statement matches on. Ports from the old Fill's filExchId, whose own comment called it the execution id that the exchange gave to this fill"""

    client_order_id: Optional[str] = Field(None, alias="clientOrderId")
    """Our own identity for the order this fill belongs to, FIX ClOrdID (11).
Optional, deliberately. An unsolicited fill, or one for an order this process has no record of, must still be bookable: an unknown local order is not a reason to drop a real fill. The old code acknowledged the same case by falling back to the fill's instrument id when the order was unknown. Absence here routes the execution to reconciliation, not to the bin"""
    venue_order_id: Optional[str] = Field(None, alias="venueOrderId")
    """The venue's or broker's identity for the order, FIX OrderID (37), scoped by sourceId. Ports from the old Fill's oExchId"""
    requested_venue: Optional[str] = Field(None, alias="requestedVenue")
    """The venue the order was sent to. Ports from the old Fill's oExch"""
    execution_venue: Optional[str] = Field(None, alias="executionVenue")
    """The venue that actually executed the fill, which may differ from requestedVenue because of re-routing. Kept separate exactly as the old Fill kept it, whose own comment notes this "happens in US equities often". Collapsing the two would lose where a fill really happened"""
    commission: Optional[Decimal] = None
    """The commission charged on this execution, in currency, when the source reports it on the fill itself.
Absent when unknown, never NaN and never zero standing in for unknown. Whether this field is authoritative or merely an estimate is a per-adapter decision that must be stated, because a later standalone Cost event may describe the same charge: if both are treated as authoritative the charge is booked twice, and the books stay internally consistent while being wrong. The adapter contract says which path owns the charge for a given source.
Deliberately unconstrained in sign on the wire: a maker rebate is a negative commission, and liquidity PROVIDED is exactly when one occurs, so a non-negative bound here would make a real fill unrepresentable. (A bound would also be decorative: the generators ignore JSON Schema's minimum and maximum.)
But note what the kernel does today: applyTrade's fee-bearing overload refuses a negative fee outright, so a rebate carried here is representable and NOT yet bookable. Until the rebate policy exists it must be surfaced for reconciliation rather than booked, the same rule corrections follow. Zero is accepted by that overload, which is the ordinary no-fee case"""
    liquidity: Optional[str] = None
    """Whether this fill provided or took liquidity: PROVIDED, TAKEN or UNKNOWN, the constants of the old LiquidityProvision enum unchanged. A validated string code, as side is"""
    comment: Optional[str] = None
    """Free-text annotation from the source. Ports from the old Fill's filComment. Never parsed to make a booking decision"""
    cumulative_quantity: Optional[int] = Field(None, alias="cumulativeQuantity")
    """The order's total filled quantity as the source reports it, FIX CumQty (14).
Order-state evidence only. It must NEVER be booked as a trade: the position manager applies this execution's own quantity exactly once, and booking a cumulative figure would double-count every earlier fill on the order. Carried because it lets an order manager detect a gap or a missed fill, which is useful precisely because it is independent of the per-fill quantity"""
    leaves_quantity: Optional[int] = Field(None, alias="leavesQuantity")
    """The order's remaining open quantity as the source reports it, FIX LeavesQty (151).
The old system had no such field and computed it on the order (Order.java:385: abs(oSize) - abs(filledSz) - abs(cncledSz)), which a manager seeing a fill for an unknown order could not do. Order-state evidence only, like cumulativeQuantity"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.accounting_key

    @property
    def datum_time(self) -> int:
        return self.event_time
