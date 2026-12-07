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
# Source: schemas/reference/instrument_identifier.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class InstrumentIdentifier(BaseModel):
    """
    One name an instrument goes by somewhere else: its value in one identifier scheme. CL_202409 is CLU4 at the exchange, a contract id at Interactive Brokers, CLU24 at Kibot and "CLU4 Comdty" at Bloomberg; each of those is one record. The original's pseudonym map, flattened. The Java Instrument carried identifierTypeToIdentifier, a map from a free-text identifier type (a "pseudonym") to a value, and Universe built one bijective map per pseudonym so a component could translate in both directions: an inbound broker id to the instrument, and the instrument to the id an order is sent under (pseudonymToSendInstrumentId). A datum cannot hold a map, since the generators have no nested objects, so each entry is its own record and a consumer rebuilds the per-scheme map from them. The scheme is the pseudonym. UNIQUE IN BOTH DIRECTIONS, as the original's maps were meant to be. Within a scheme an instrument has one value and a value names one instrument; the original checked the wrong map and let duplicates through. This is why a symbol shared by several contracts is not an identifier: Interactive Brokers' symbol CL names every CL month, and IB tells them apart by symbol, expiry and exchange together. Its contract id and local symbol (CLU4) are unique and belong here; the root mapping, our CL to the broker's CL, belongs to a broker mapping. A roll symbol such as Yahoo's CL=F names whichever month is front, which is a roll rule, not an instrument. Supplied by a universe's identifiers.csv in wide form, one row per instrument and one column per scheme, which the loader turns into one record per non-empty cell. Which scheme an adapter sends or receives under is its own configuration, and it checks at startup that every instrument it will handle has a value. Retiring an identifier within a run is deferred: a later record replaces a value, it cannot remove one. Reference data, like Instrument: no accounting block, no event id, looked up rather than booked.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "identifier_key"
    DATUM_TIME_FIELD: ClassVar[str] = "publication_time"

    identifier_key: str = Field(alias="identifierKey")
    """The routing key: instrumentId and scheme joined by "|", CL_202409|IB_CONID. Redundant with the two fields below by construction, as accountingKey is, so that a later record for the same instrument and scheme replaces the earlier one under keyed routing while the components stay readable. Checked against them on load"""
    as_of_time: int = Field(alias="asOfTime")
    """When this identifier became effective, in epoch milliseconds, as Instrument.asOfTime"""
    publication_time: int = Field(alias="publicationTime")
    """When this record was published, in epoch milliseconds: the routing time. A universe gateway publishes everything in force at the run's start dated to the run's start, and a change during the run at the moment it takes effect, so this is when a consumer learned of the record. asOfTime, which it may follow by months, is when the record last changed"""
    instrument_id: str = Field(alias="instrumentId")
    """The instrument this names. Must be an instrument in the same universe"""
    scheme: str
    """Where this name is used: the original's pseudonym. Upper case letters, digits and underscores, starting with a letter. An open set, so a new broker or vendor needs no wire change. The recommended vocabulary: EXCHANGE (the listing exchange's own symbol), IB_CONID, IB_LOCAL_SYMBOL, KIBOT, YAHOO, ISIN, CUSIP, SEDOL, FIGI, RIC, BBG_TICKER. ISIN, CUSIP, SEDOL, FIGI and IB_CONID have their formats checked on load"""
    value: str
    """The identifier itself, as text, so a numeric code keeps its leading zeros. Unique within its scheme across the universe"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.identifier_key

    @property
    def datum_time(self) -> int:
        return self.publication_time
