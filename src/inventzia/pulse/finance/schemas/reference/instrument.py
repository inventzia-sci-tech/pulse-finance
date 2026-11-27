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
# Source: schemas/reference/instrument.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from decimal import Decimal
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class Instrument(BaseModel):
    """
    What one tradable instrument is: the reference data the accounting needs in order to interpret a fill, plus the classification the portfolio layer groups by. Ported from com.algotrading.cep.finance.data.instrument.Instrument (an A_Datum), whose field set this keeps, with the departures recorded on the fields themselves. REFERENCE DATA, NOT AN EVENT. This is the first schema in a different family from Execution, Cost and EventVoid, and it deliberately does NOT carry their common block. There is no accountingKey, no strategyId, no portfolioId and no eventId, because an instrument is not booked against a position and is not deduplicated by the kernel: it is looked up, not applied. Its routing key is the instrument itself and its time is an effective-from time. Giving it the trade-message block would have implied a position effect it does not have. TWO INSTRUMENT TYPES, ON PURPOSE. This datum is the distributed, rich description. InstrumentSpec in the position package is the kernel's record: exactly the four values the arithmetic needs (instrumentId, multiplier, currency, quantityScale), pure, with no dependency on pulse-data at all. This datum PROJECTS ONTO that record, the same relationship PositionSnapshot has to PositionState, and the projection is where an InstrumentSpec comes from at runtime. The projection deliberately re-validates nothing. InstrumentSpec's own constructor requires a strictly positive multiplier, a three-letter ISO 4217 currency, and a quantity scale within WIRE_MAX_QUANTITY_SCALE, with the int64 publishing limit named as the reason. Duplicating those checks here would create a second set of rules to drift from the first, which is how the old codebase ended up enforcing one invariant in three places that disagreed. WHAT THE ORIGINAL LACKED. The old Instrument had no multiplier. That is consistent with what the old position code shows, which is that the contract multiplier was folded into price somewhere upstream, and it is the single most consequential gap in the original model: with the multiplier misapplied, a realized PnL of 60,000 on a CL trade computes as 1,558,500. It is required here, never optional. WHAT IS DELIBERATELY NOT HERE. No identifier map: the original's identifierTypeToIdentifier HashMap cannot be a field, since the generators have no nested objects and StorageMapping refuses collections, and a fixed set of ISIN/CUSIP/SEDOL/RIC columns would be a closed set that is wrong within a year. The right shape is a separate normalised InstrumentIdentifier record per (instrumentId, type, value); until it exists, externalId carries the single alternate identifier the original had, and an adapter needing venue-symbol mapping uses configuration. No round lot and no tradeability restriction: both were separate datums in the original and both are order-management concerns, lot sizing and what a position is permitted to do, which do not affect accounting. No instrument-spec version: D1 decided against one for v1, so a multiplier corrected after the fact silently re-prices history. asOfTime records when a description became effective, which is necessary but not sufficient, and the limitation is D4's open versioning item rather than something to quietly fix here.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.reference.Instrument"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "instrument_id"
    DATUM_TIME_FIELD: ClassVar[str] = "as_of_time"

    instrument_id: str = Field(alias="instrumentId")
    """The instrument's own identifier, and the id that Execution, Cost and EventVoid already carry in their instrumentId field. Ports from the original's internalId, renamed because "internal" described where it came from rather than what it is, and because every other schema in this package calls the same thing instrumentId"""
    as_of_time: int = Field(alias="asOfTime")
    """When this description became effective, in epoch milliseconds.
Reference data is versioned by time rather than replaced in place: a multiplier or a currency can be corrected, and a tracker restored from a checkpoint must be interpretable under the description that was in force when its trades were booked. This field is what makes that possible in principle. It is not sufficient on its own, since D1 decided against an instrument-spec version for v1, so a consumer cannot yet detect that it is applying a description newer than the one a historical figure was computed under"""
    instrument_type: str = Field(alias="instrumentType")
    """What kind of instrument this is: FUT, EQTY, and whatever else the universe comes to include.
An open code rather than the original's closed two-value enum (FUT, EQTY), because options, FX and swaps will arrive and a closed set would force a wire version bump to admit each one. Validated at application level, as positionPoint is, which is also the only option while the generators have no enum support"""
    currency: str
    """The currency this instrument trades and settles in, as a three-letter ISO 4217 code.
A code rather than the original's java.util.Currency, which does not survive a cross-language wire format. InstrumentSpec uppercases it and refuses anything that is not three letters, and the kernel refuses a fill whose currency disagrees with it, so a mis-denominated trade is rejected rather than silently booked"""
    multiplier: Decimal
    """Contract size: how many units of the underlying one contract represents. 1 for an equity, 1000 for CL.
Absent from the original, and the most consequential of its gaps. Required rather than optional precisely so that "missing means 1" is not a rule anyone has to remember: an equity's multiplier is explicitly 1.
Exact decimal, because it multiplies monetary quantities. InstrumentSpec requires it to be strictly positive"""
    quantity_scale: int = Field(alias="quantityScale")
    """How many decimal places a quantity of this instrument may carry. 0 in v1 for every instrument.
New, with no counterpart in the original, which had no notion of fractional quantities at all. D1 capped it at InstrumentSpec.WIRE_MAX_QUANTITY_SCALE, currently 0, because PositionState.signedPosition is an int64 and a fractional position could not be published: the kernel would reach a state its own schema cannot express. Carried as data rather than assumed so that widening it later is a reference-data change plus a wire version bump, rather than a change to every schema that mentions a quantity"""

    price_scale: Optional[int] = Field(None, alias="priceScale")
    """How many decimal places a price of this instrument is quoted to.
Ports from the original's decimalScale, renamed because that name hid a distinction which now matters: it describes a PRICE, while quantityScale above describes a QUANTITY, and with quantities capped at whole units the two must not share a name.
Advisory. Nothing in the accounting rounds a price to it, since prices are exact decimals throughout and D2 keeps presentation rounding out of the kernel entirely. It is carried for display and for order placement, where a venue will reject an over-precise limit price"""
    exchange_id: Optional[str] = Field(None, alias="exchangeId")
    """The primary exchange or venue for this instrument. Ports from the original unchanged. Note that an Execution carries its own requestedVenue and executionVenue, which may both differ from this: this is where the instrument primarily trades, not where any particular fill happened"""
    external_id: Optional[str] = Field(None, alias="externalId")
    """One alternate identifier, from the original. The single-value stand-in for the identifier map described above; what kind of identifier it is, is not expressed, which is exactly the limitation the normalised record would remove"""
    main_factor: Optional[str] = Field(None, alias="mainFactor")
    """The primary risk or hedge grouping this instrument belongs to.
Ports from the original, where it is the hedging dimension: PosPnLPortfolio takes it as its hedge factor, and Universe indexes instruments by it. Carried on the instrument because that is where the classification belongs rather than on each position, and because the planned portfolio layer aggregates and hedges along it"""
    sub_factor: Optional[str] = Field(None, alias="subFactor")
    """The finer grouping within mainFactor, as the original's Universe pairs them"""
    description: Optional[str] = None
    """Human-readable description. Ports from the original unchanged. Never parsed to make a booking decision"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.instrument_id

    @property
    def datum_time(self) -> int:
        return self.as_of_time
