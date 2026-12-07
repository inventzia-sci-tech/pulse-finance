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
from datetime import date
from decimal import Decimal
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class Instrument(BaseModel):
    """
    What one tradable instrument is: the reference data the accounting needs in order to interpret a fill, plus the classification the portfolio layer groups by. Ported from com.algotrading.cep.finance.data.instrument.Instrument (an A_Datum), whose field set this keeps, with the departures recorded on the fields themselves. REFERENCE DATA, NOT AN EVENT. This is the first schema in a different family from Execution, Cost and EventVoid, and it deliberately does NOT carry their common block. There is no accountingKey, no strategyId, no portfolioId and no eventId, because an instrument is not booked against a position and is not deduplicated by the kernel: it is looked up, not applied. Its routing key is the instrument itself and its time is an effective-from time. Giving it the trade-message block would have implied a position effect it does not have. VERSION 2 (2026-12-05), decided field by field with the original author after surveying every representation in the original stack (the Java Instrument, RoundLot, TradeUniverse, the Python FieldNames registry, the futures, equity, IB and QuantConnect universe files and the futures database tables). The original's single "multiplier" was really two columns, UnderlyingMultiplier and CurrencyMultiplier, combined only by convention: OJ is 15000 x 0.01. Version 2 keeps them apart (contractMultiplier, priceUnitFactor) and derives the point value. Futures, options, bonds, FX and crypto terms are added; each type's required fields are checked on load, and a field that does not apply to the type must be empty. One CSV column per field, named as the field, is how a universe file supplies instruments. TWO INSTRUMENT TYPES, ON PURPOSE. This datum is the distributed, rich description. InstrumentSpec in the position package is the kernel's record: exactly the four values the arithmetic needs (instrumentId, multiplier, currency, quantityScale), pure, with no dependency on pulse-data at all. Its multiplier is this datum's point value, contractMultiplier x priceUnitFactor. This datum PROJECTS ONTO that record, the same relationship PositionSnapshot has to PositionState, and the projection is where an InstrumentSpec comes from at runtime. The projection deliberately re-validates nothing. InstrumentSpec's own constructor requires a strictly positive multiplier, a three-letter ISO 4217 currency, and a quantity scale within WIRE_MAX_QUANTITY_SCALE, with the int64 publishing limit named as the reason. Duplicating those checks here would create a second set of rules to drift from the first, which is how the old codebase ended up enforcing one invariant in three places that disagreed. WHAT THE ORIGINAL LACKED. The old Instrument had no multiplier. That is consistent with what the old position code shows, which is that the contract multiplier was folded into price somewhere upstream, and it is the single most consequential gap in the original model: with the multiplier misapplied, a realized PnL of 60,000 on a CL trade computes as 1,558,500. It is required here, never optional. WHAT IS DELIBERATELY NOT HERE. No identifier map: the original's identifierTypeToIdentifier HashMap cannot be a field, since the generators have no nested objects and StorageMapping refuses collections. Every alternate identifier (exchange symbol, broker id, vendor symbol, ISIN) is a separate InstrumentIdentifier record per (instrumentId, scheme, value); version 1's single externalId moved there. No tradeability (follow, liquidate, can buy or sell, borrow), which changes intraday and is trading state, not a term of the instrument. No broker mapping (broker symbol, routing exchange such as SMART, broker cutoff dates), which differs per broker. No strategy parameters (position sizing, preferred contract, hedge factors, notional caps), which belong to the run configuration. No instrument-spec version: D1 decided against one, so a multiplier corrected after the fact silently re-prices history. asOfTime records when a description became effective, which is necessary but not sufficient.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.reference.Instrument"
    TYPE_VERSION: ClassVar[int] = 2
    DATUM_KEY_FIELD:  ClassVar[str] = "instrument_id"
    DATUM_TIME_FIELD: ClassVar[str] = "publication_time"

    instrument_id: str = Field(alias="instrumentId")
    """The instrument's own identifier, and the id that Execution, Cost and EventVoid already carry in their instrumentId field. Ports from the original's internalId, renamed because "internal" described where it came from rather than what it is, and because every other schema in this package calls the same thing instrumentId"""
    as_of_time: int = Field(alias="asOfTime")
    """When this description became effective, in epoch milliseconds: when the record last changed, which publicationTime may follow by months.
Reference data is versioned by time rather than replaced in place: a multiplier or a currency can be corrected, and a tracker restored from a checkpoint must be interpretable under the description that was in force when its trades were booked. This field is what makes that possible in principle. It is not sufficient on its own, since D1 decided against an instrument-spec version for v1, so a consumer cannot yet detect that it is applying a description newer than the one a historical figure was computed under"""
    publication_time: int = Field(alias="publicationTime")
    """When this record was published, in epoch milliseconds: the routing time. A universe gateway publishes everything in force at the run's start dated to the run's start, and a change during the run at the moment it takes effect, so this is when a consumer learned of the record. asOfTime, which it may follow by months, is when the record last changed"""
    instrument_type: str = Field(alias="instrumentType")
    """What kind of instrument this is: STK, ETF, FUT, OPT, IND, CASH (FX), BOND or CRYPTO.
The codes the original's universe files used (its InstrumentTypes enum had only FUT and EQTY, while the files said STK, ETF, IND and CASH), with OPT, BOND and CRYPTO added. A string code, validated on load, while the generators have no enum support. The type decides which of the fields below are required and which must be empty"""
    currency: str
    """The currency prices are expressed in, as a three-letter ISO 4217 code: for CASH and CRYPTO, the quote currency (USD in EURUSD). Always the major unit: a price quoted in cents or pence keeps USD or GBP here and says so in priceUnitFactor, so GBp is never a currency code.
A code rather than the original's java.util.Currency, which does not survive a cross-language wire format. InstrumentSpec uppercases it and refuses anything that is not three letters, and the kernel refuses a fill whose currency disagrees with it, so a mis-denominated trade is rejected rather than silently booked"""
    contract_multiplier: Decimal = Field(alias="contractMultiplier")
    """Units of the underlying one contract represents: 1 for a stock or a bond, 1000 for CL, 15000 for OJ, 100 for an equity option. The original's UnderlyingMultiplier.
The Java original had no multiplier at all, the most consequential of its gaps. Required, so that "missing means 1" is not a rule anyone has to remember. Strictly positive, exact decimal"""
    price_unit_factor: Decimal = Field(alias="priceUnitFactor")
    """Currency per quoted price unit: 1 normally, 0.01 for a price quoted in cents or pence (OJ in cents per pound, VOD in pence), 10 for a bond quoted in percent of a 1000 face. The original's CurrencyMultiplier.
The point value, what one unit of price is worth per contract, is contractMultiplier x priceUnitFactor: 150 USD for OJ. It is derived rather than stored, so it cannot disagree with its parts, and it is the multiplier the accounting kernel applies. Strictly positive"""
    quantity_scale: int = Field(alias="quantityScale")
    """How many decimal places a quantity of this instrument may carry: 0 for whole units, 8 for bitcoin.
New, with no counterpart in the original, which had no notion of fractional quantities at all. D1 capped it at InstrumentSpec.WIRE_MAX_QUANTITY_SCALE, currently 0, because PositionState.signedPosition is an int64 and a fractional position could not be published: the kernel would reach a state its own schema cannot express. Carried as data rather than assumed so that widening it later is a reference-data change plus a wire version bump, rather than a change to every schema that mentions a quantity"""

    tick_size: Optional[Decimal] = Field(None, alias="tickSize")
    """The official minimum price increment, exact: 0.01, 0.05 for OJ, 1/32 = 0.0078125 for a Treasury. The original's OfficialTickSize; its working TickSize was a trading choice, not a fact about the instrument"""
    price_scale: Optional[int] = Field(None, alias="priceScale")
    """How many decimal places a price of this instrument is quoted to.
Ports from the original's decimalScale (OfficialDecimalScale in the futures files), renamed because that name hid a distinction which now matters: it describes a PRICE, while quantityScale above describes a QUANTITY, and with quantities capped at whole units the two must not share a name.
Advisory. Nothing in the accounting rounds a price to it, since prices are exact decimals throughout and D2 keeps presentation rounding out of the kernel entirely. It is carried for display and for order placement, where a venue will reject an over-precise limit price"""
    round_lot: Optional[int] = Field(None, alias="roundLot")
    """The standard trading lot in quantity units: 100 for a Japanese equity, 1 for most others. From the original's RoundLot datum"""
    odd_lot_allowed: Optional[bool] = Field(None, alias="oddLotAllowed")
    """Whether a quantity that is not a multiple of roundLot may be traded. The original's canoddlot"""
    exchange_id: Optional[str] = Field(None, alias="exchangeId")
    """The LISTING exchange, in the original's codes (NYMEX, NYBOT, TSEJ, NASDAQ, CME). Never a routing destination such as SMART, which the original's equity files put here and which belongs to a broker mapping. An Execution carries its own venues, which may differ from this"""
    main_factor: Optional[str] = Field(None, alias="mainFactor")
    """The primary risk or hedge grouping this instrument belongs to.
Ports from the original, where it is the hedging dimension: PosPnLPortfolio takes it as its hedge factor, and Universe indexes instruments by it. Carried on the instrument because that is where the classification belongs rather than on each position, and because the planned portfolio layer aggregates and hedges along it"""
    sub_factor: Optional[str] = Field(None, alias="subFactor")
    """The finer grouping within mainFactor, as the original's Universe pairs them"""
    region: Optional[str] = None
    """Region code: US, JP, EU, GLOBAL. From the original's futures master table"""
    root_symbol: Optional[str] = Field(None, alias="rootSymbol")
    """The contract family: CL, OJ, NKD, LO, AAPL. Required for FUT and OPT, where instrumentId is built from it, and what a futures curve, a roll or an option chain groups by. Not an instrument: no instrument need be called CL"""
    underlying_id: Optional[str] = Field(None, alias="underlyingId")
    """The instrumentId of what this derivative is written on: AAPL for an equity option, CL_202409 for an option on a future, N225 for an index future. Always an instrument, and on load it must be one in the universe. Required for OPT, optional for FUT"""
    base_asset: Optional[str] = Field(None, alias="baseAsset")
    """The asset priced in currency: EUR in EURUSD, BTC in BTCUSD. Required for CASH and CRYPTO"""
    contract_month: Optional[int] = Field(None, alias="contractMonth")
    """The delivery month as YYYYMM: 202409. Required for FUT, and allowed for an option on a future. An integer rather than a date, so a spreadsheet cannot turn it into one"""
    last_trade_date: Optional[date] = Field(None, alias="lastTradeDate")
    """The EXCHANGE's last trading day. Required for FUT and OPT. Never overwritten with a broker's position cutoff, which the original did (the earliest of expiry and the long and short cutoffs), losing the exchange's date: cutoffs belong to a broker mapping"""
    first_notice_date: Optional[date] = Field(None, alias="firstNoticeDate")
    """For a physically settled future, the first day a holder can be given notice of delivery"""
    settlement_type: Optional[str] = Field(None, alias="settlementType")
    """CASH or PHYSICAL, for FUT and OPT"""
    strike: Optional[Decimal] = None
    """The option's strike price, in the instrument's price units. Required for OPT"""
    option_right: Optional[str] = Field(None, alias="optionRight")
    """C (call) or P (put). Required for OPT"""
    exercise_style: Optional[str] = Field(None, alias="exerciseStyle")
    """AMERICAN or EUROPEAN. Required for OPT"""
    maturity_date: Optional[date] = Field(None, alias="maturityDate")
    """The bond's maturity. Required for BOND"""
    coupon_rate: Optional[Decimal] = Field(None, alias="couponRate")
    """Annual coupon as a fraction: 0.04375 for 4.375%. Required for BOND"""
    coupon_frequency: Optional[int] = Field(None, alias="couponFrequency")
    """Coupon payments per year: 2 for a Treasury, 0 for a zero-coupon bond. Required for BOND"""
    face_value: Optional[Decimal] = Field(None, alias="faceValue")
    """Face value of one bond: 1000. Required for BOND. Quantities count bonds, so a price quoted in percent of par has priceUnitFactor = faceValue / 100. Accrued interest is not modelled yet, so a bond's PnL is on clean prices"""
    day_count_convention: Optional[str] = Field(None, alias="dayCountConvention")
    """ACT/ACT, ACT/360, 30/360 and so on, carried for the accrual that is deferred"""
    description: Optional[str] = None
    """Human-readable description. Ports from the original unchanged. Never parsed to make a booking decision"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.instrument_id

    @property
    def datum_time(self) -> int:
        return self.publication_time
