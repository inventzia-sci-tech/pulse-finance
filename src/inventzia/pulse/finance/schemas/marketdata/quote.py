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
# Source: schemas/marketdata/quote.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from decimal import Decimal
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class Quote(BaseModel):
    """
    A two-sided market observation for one instrument: the bid and ask as a source saw them. Flattened from com.algotrading.cep.finance.data.marketdata.quote.TwoSideQuoteDatum, which held two nested QuoteDatum objects. Nesting is not available here, since the generators emit flat records and StorageMapping refuses anything else, and flattening loses nothing that the position slice uses. NOT A TRADE MESSAGE, AND DELIBERATELY WITHOUT AN EVENT ID. A quote changes valuation, not booked cost. Nothing about it is applied to a tracker, so the kernel never deduplicates it and it needs none of the trade-message common block: no accountingKey, no strategyId, no portfolioId and no eventId. It belongs to the same family as Instrument, which is looked up rather than applied. The position manager's accept(Quote) touches no tracker at all, which is what makes "a quote cannot book anything" a property of the code rather than a convention. KEYED ON THE INSTRUMENT, NOT ON A POSITION. One mark serves every strategy and portfolio holding the instrument, so the routing key here is the instrument itself, unlike Position and PositionState which key on the accounting identity because two strategies hold separate positions in one instrument. THE MARK POLICY THIS FEEDS. The manager marks at the mid, (bid + ask) / 2, exactly. The division always terminates in decimal, since 2 divides 10, so it needs no rounding mode and introduces no precision loss into a figure the kernel then multiplies by position and multiplier. That is what satisfies D2's first standing rule, that any new division must be exact or cancel. A mid is also position-independent, so one instrument has one mark: marking a long at the bid and a short at the ask would be a liquidation convention and would give the same instrument two marks depending on who held it. Nothing is lost, because bid and ask travel onto PositionState, so a consumer wanting conservative or side-dependent marking computes it there. Deliberately not decided here: staleness. A freshness horizon needs a clock, and the manager is clockless by design, so a quote from an hour ago currently marks as readily as one from a second ago. quoteTime travels onto PositionState as markTime precisely so a consumer can judge that for itself.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.marketdata.Quote"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "instrument_id"
    DATUM_TIME_FIELD: ClassVar[str] = "quote_time"

    instrument_id: str = Field(alias="instrumentId")
    """The instrument quoted. The routing key: see the note above on why this keys on the instrument rather than on an accounting identity"""
    quote_time: int = Field(alias="quoteTime")
    """When the source observed this market, in epoch milliseconds. Becomes markTime on PositionState, where it is the only means a consumer has of judging whether a mark is fresh enough for its purpose.
MUST be the venue's observation time, not the time the adapter received, parsed or forwarded the message. Two rules depend on it and neither is recoverable from an arrival time: an older observation must not displace a newer mark, and a quote at or before a corporate action's valuation floor is refused as being priced in the instrument's old units.
That second rule is a proxy. A timestamp says when a market was seen, not which unit its price is in, so arriving after a split does not prove post-split pricing: a feed slow to adjust can publish a pre-split price stamped after the ex-date, and nothing here would tell the difference. The adapter therefore owes the guarantee that prices are expressed in the units in force at this instant, and a feed that restates history in new units must restamp it. Closing the gap properly needs the quote to carry its own pricing basis, which is a deliberate deferral"""
    source_id: str = Field(alias="sourceId")
    """The source that produced this observation, which scopes venue and any external identifier on it. Required for the same reason as on the trade messages: two sources may describe the same instrument differently, and nothing can separate them afterwards if the namespace was not recorded at ingestion"""
    currency: str
    """The currency the prices are quoted in, as a three-letter ISO 4217 code. Checked against the instrument's settlement currency, so a quote in the wrong denomination cannot silently become a mark"""

    bid_price: Optional[Decimal] = Field(None, alias="bidPrice")
    """The best bid, when there is one.
Nullable, because a one-sided market is ordinary rather than exceptional: an instrument can have an ask and no bid. The original used Double.NaN for this, and left commented-out NaN debugging behind as evidence of the trouble it caused. Absent means absent.
Exact decimal. Note that a negative quote is representable: the original had a static AcceptNegativeQuotes flag defaulting to false, and negative settlement prices are real"""
    ask_price: Optional[Decimal] = Field(None, alias="askPrice")
    """The best ask, when there is one. Nullable for the same reason as bidPrice"""
    bid_size: Optional[int] = Field(None, alias="bidSize")
    """Size available at the bid, when the source reports it. Nullable. The original defaulted an unknown size to 999999 behind a setSizesIfInvalid flag, which is a magic number standing in for absence; this says absent instead"""
    ask_size: Optional[int] = Field(None, alias="askSize")
    """Size available at the ask, when the source reports it. Nullable, as bidSize"""
    venue: Optional[str] = None
    """Where this market was observed, when the source says. Scoped by sourceId"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.instrument_id

    @property
    def datum_time(self) -> int:
        return self.quote_time
