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
# Source: schemas/reference/universe_member.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class UniverseMember(BaseModel):
    """
    One instrument's membership of one universe snapshot: AAPL is in SP500 as of 2023-11-01. See Universe, which announces the snapshot and how many of these complete it. The original's index constituent files had exactly this shape, one row per (index, instrument) for a dated file; this is that row with the date carried as asOfTime.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.reference.UniverseMember"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "member_key"
    DATUM_TIME_FIELD: ClassVar[str] = "publication_time"

    member_key: str = Field(alias="memberKey")
    """The routing key: universeId and instrumentId joined by "|", SP500|AAPL. Redundant with the fields below by construction, as identifierKey is, and checked against them"""
    as_of_time: int = Field(alias="asOfTime")
    """The snapshot this membership belongs to: equal to its Universe record's asOfTime"""
    publication_time: int = Field(alias="publicationTime")
    """When this record was published, in epoch milliseconds: the routing time. A universe gateway publishes everything in force at the run's start dated to the run's start, and a change during the run at the moment it takes effect, so this is when a consumer learned of the record. asOfTime, which it may follow by months, is when the record last changed"""
    universe_id: str = Field(alias="universeId")
    """The universe"""
    instrument_id: str = Field(alias="instrumentId")
    """The member. Must be an instrument in the master"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.member_key

    @property
    def datum_time(self) -> int:
        return self.publication_time
