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
# Source: schemas/reference/broker_mapping.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from datetime import date
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class BrokerMapping(BaseModel):
    """
    What one broker needs, beyond the instrument's own terms, to trade or quote it: the broker's symbol, where to route, which market data stream to request, and the broker's own cutoff dates. Ported from the columns the original's universe files and IB adapter used: Symbol_Broker and Symbol_Exch chosen by BrokerUseSymbol, Exchange (SMART for stocks, the listing exchange for futures), WhatToShowInIBLive (TRADES or MIDPOINT), and the per-contract longFuturesCutOff and shortFuturesCutOff of the futures_ib_security_details table. The original folded the cutoffs into the expiry (the earliest of the three); here the exchange's lastTradeDate stays on the Instrument and the cutoffs are the broker's own facts, which a later component turns into CLOSE restrictions on those dates. The working tick size, a trading choice, belongs to strategy configuration. TWO LEVELS. Broker data mostly belongs to a contract family: IB calls every CL month symbol CL on NYMEX with MIDPOINT data. A ROOT record says that once, for a rootSymbol; an INSTRUMENT record says what is particular to one instrument, a futures contract's cutoffs or a stock's symbol and routing. An instrument's mapping is its root's record overridden field by field by its own. An absent brokerSymbol means the broker uses ours: the rootSymbol for a derivative, the instrumentId otherwise, which is the original's BrokerUseSymbol true. The broker's contract id is an identifier (InstrumentIdentifier, scheme IB_CONID), not a mapping: an adapter orders by it, and needs this record only to build a contract it has no id for yet, as the original's resolve_universe did.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.reference.BrokerMapping"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "mapping_key"
    DATUM_TIME_FIELD: ClassVar[str] = "publication_time"

    mapping_key: str = Field(alias="mappingKey")
    """The routing key: broker, level and subject joined by "|", IB|ROOT|CL or IB|INSTRUMENT|CL_202409. Redundant with the fields below by construction and checked against them"""
    as_of_time: int = Field(alias="asOfTime")
    """When this mapping takes effect, in epoch milliseconds"""
    publication_time: int = Field(alias="publicationTime")
    """When this record was published, in epoch milliseconds: the routing time. A universe gateway publishes everything in force at the run's start dated to the run's start, and a change during the run at the moment it takes effect, so this is when a consumer learned of the record. asOfTime, which it may follow by months, is when the record last changed"""
    broker: str
    """The broker: IB. Upper-case letters, digits and underscores, starting with a letter"""
    level: str
    """ROOT, when subject is a rootSymbol and the record applies to every instrument of that family, or INSTRUMENT, when subject is one instrumentId"""
    subject: str
    """The rootSymbol or the instrumentId, as level says"""

    broker_symbol: Optional[str] = Field(None, alias="brokerSymbol")
    """The broker's symbol, where it differs from ours. Absent means the broker uses ours"""
    routing_exchange: Optional[str] = Field(None, alias="routingExchange")
    """Where orders and data requests go at this broker: SMART, NYMEX, CFE, IDEALPRO. Not the listing exchange, which is Instrument.exchangeId"""
    market_data_type: Optional[str] = Field(None, alias="marketDataType")
    """Which market data stream to request: TRADES, MIDPOINT, BID_ASK at IB. An open code, since each broker names its own"""
    trading_class: Optional[str] = Field(None, alias="tradingClass")
    """The broker's trading class, where a symbol alone is ambiguous (IB options and some futures)"""
    long_cutoff_date: Optional[date] = Field(None, alias="longCutoffDate")
    """The last day this broker lets a long position be held, before the exchange's last trade date (physical delivery risk). INSTRUMENT level only"""
    short_cutoff_date: Optional[date] = Field(None, alias="shortCutoffDate")
    """The last day this broker lets a short position be held. INSTRUMENT level only"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.mapping_key

    @property
    def datum_time(self) -> int:
        return self.publication_time
