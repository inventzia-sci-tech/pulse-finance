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
# Source: schemas/reference/trading_restriction.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class TradingRestriction(BaseModel):
    """
    What may happen to a position in one instrument, per side: the restricted list, a halt, a no-new-shorts rule, or a strategy's decision to liquidate or stop trading a name. Ported from the original's TradeAbilityRestriction and the per-name state of TradeUniverse. The six booleans (longCanBuy, longCanSel, longMustSel, shrtCanBuy, shrtCanSel, shrtMustBuy) become one state per side of the position, so the contradictions the original detected only at runtime (isConsistent: must sell yet may buy) cannot be written down. TradeUniverse's flags fold in: tradeAllowed false is FROZEN on both sides, liquidate is CLOSE on both, canShort false is shortSide REDUCE_ONLY. Following a name is universe membership, not a restriction. SCOPE. ALL is the firm-wide list; a strategy id restricts only that strategy. A strategy is bound by both. Combining them keeps, per side, the tighter permission (OPEN, then REDUCE_ONLY, then FROZEN) and whether either requires closing: a halted name that is also being liquidated must be closed but may not be traded until the halt lifts, and neither fact is lost. Changes during the day, as the original's restforb topic did: a later record for the same scope and instrument replaces the earlier one, and OPEN on both sides lifts a restriction. No record means OPEN on both sides. Borrow availability is deferred to the order layer.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.reference.TradingRestriction"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "restriction_key"
    DATUM_TIME_FIELD: ClassVar[str] = "publication_time"

    restriction_key: str = Field(alias="restrictionKey")
    """The routing key: scope and instrumentId joined by "|", ALL|VOD or EGERIA|AAPL. Redundant with the fields below by construction and checked against them"""
    as_of_time: int = Field(alias="asOfTime")
    """When this restriction takes effect, in epoch milliseconds"""
    publication_time: int = Field(alias="publicationTime")
    """When this record was published, in epoch milliseconds: the routing time. A universe gateway publishes everything in force at the run's start dated to the run's start, and a change during the run at the moment it takes effect, so this is when a consumer learned of the record. asOfTime, which it may follow by months, is when the record last changed"""
    scope: str
    """ALL for the firm-wide list, or the strategyId it binds"""
    instrument_id: str = Field(alias="instrumentId")
    """The instrument restricted"""
    long_side: str = Field(alias="longSide")
    """What may happen to a long position. OPEN may increase or reduce it (the default); REDUCE_ONLY may reduce, never increase; FROZEN may do neither; CLOSE must reduce it to zero and may not increase it"""
    short_side: str = Field(alias="shortSide")
    """What may happen to a short position, with the same states. shortSide REDUCE_ONLY is the original's canShort false: no new or larger short, buying back allowed"""

    reason: Optional[str] = None
    """Why, for people: HTB, HALT, COMPLIANCE, LIQUIDATE. Never parsed"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.restriction_key

    @property
    def datum_time(self) -> int:
        return self.publication_time
