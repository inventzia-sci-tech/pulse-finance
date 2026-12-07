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
# Source: schemas/reference/universe.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class Universe(BaseModel):
    """
    One dated snapshot of a named set of instruments: an index's constituents, a screen, or the list a strategy trades. Its members are UniverseMember records with the same universeId and asOfTime. The original kept a universe as a dated file (universe_us_eqty_20231101.csv) and Universe.java carried the date as yyyymmddUniverseDate. Index membership was folded onto each instrument in four fixed slots (Index, Index_2, Index_3, Index_4) from one constituent file per index per date, and screens were extra columns (a compliance status). Here every one of those is the same thing, a named set as of a date, so there is no limit on how many sets an instrument belongs to and a screen needs no new field. The instrument master (Instrument records) stays separate: it holds everything anything refers to, including underlyings and hedges no universe trades. EACH SNAPSHOT IS COMPLETE. A later snapshot of the same universe replaces the earlier one entirely, so an instrument absent from it has left, and removal needs no record of its own. memberCount says how many member records make the snapshot, so a consumer knows when it has the whole set rather than a prefix of it. Each snapshot is published at its own asOfTime, so in a backtest a universe changes on the dates it really changed: no look-ahead, no survivorship bias. Hedge factors (the original's Factor_1 = SPY) are not membership: they belong to strategy configuration, as agreed for the universe layering.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.reference.Universe"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "universe_id"
    DATUM_TIME_FIELD: ClassVar[str] = "publication_time"

    universe_id: str = Field(alias="universeId")
    """The universe's name: SP500, NDQ100, SHARIA_COMPLIANT, TRADED. Upper-case letters, digits and underscores, starting with a letter. The run configuration names the one a strategy trades"""
    as_of_time: int = Field(alias="asOfTime")
    """When this snapshot takes effect, in epoch milliseconds. Its members carry the same time"""
    publication_time: int = Field(alias="publicationTime")
    """When this record was published, in epoch milliseconds: the routing time. A universe gateway publishes everything in force at the run's start dated to the run's start, and a change during the run at the moment it takes effect, so this is when a consumer learned of the record. asOfTime, which it may follow by months, is when the record last changed"""
    member_count: int = Field(alias="memberCount")
    """How many UniverseMember records belong to this snapshot. Positive"""

    description: Optional[str] = None
    """Human-readable description. Never parsed"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.universe_id

    @property
    def datum_time(self) -> int:
        return self.publication_time
