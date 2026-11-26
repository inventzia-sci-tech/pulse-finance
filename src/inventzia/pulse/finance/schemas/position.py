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
# Source: schemas/position.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from decimal import Decimal
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class Position(BaseModel):
    """
    A position in one instrument at a point in time: signed size and the VWAP at which it was acquired. Ported from com.algotrading.cep.finance.data.position.Position (an A_MktDatum), published by the position manager whenever the position changes. The field set is the original's, with two deliberate departures recorded on the fields themselves: positionVwap becomes an exact decimal, and positionPoint becomes a string code. The original inherited its routing key and time from A_Datum as datumKey/datumTime, and also carried publishedTime and receivedTime. Those two are dropped here, matching the CdfBar precedent in pulse-data: the engine's run recording is where publish and receive provenance belongs, not every domain datum. CONVERSION CONTRACT with PositionTracker, the accounting kernel. The two representations differ deliberately and the mapping is total in both directions:    signedPosition  <-  tracker.signedPosition(), which is a BigDecimal but is                       constrained by the kernel to whole numbers precisely so that it                       cannot reach a state this int64 field cannot carry. A fractional                       position is rejected at the point of the trade, not discovered                       here at publication time. Relaxing either side requires relaxing                       both, as a wire version bump (D1).    positionVwap    <-  tracker.vwap().orElse(ZERO). The kernel reports an absent VWAP for                       a flat position because no average price exists; this datum                       publishes 0, as the original did. The information is not lost:                       signedPosition is carried alongside, so a consumer distinguishes                       "flat" from "acquired at zero" by reading it. A reader that cares                       must check signedPosition first.                        The reverse direction is therefore conditional: a datum with                       signedPosition 0 restores an absent VWAP, whatever positionVwap                       holds. Any other value of positionVwap on a flat Position is                       meaningless rather than wrong, and must be ignored.  Still v1 rather than v2 after gaining the accounting identity: nothing consumes it yet, so there is no deployed reader a version bump would protect. The provider's fingerprint changes either way, and that is what actually detects a mismatch between two runtimes. Note that this datum is a published view, not a recovery record. Restoring a tracker needs its cumulative totals, reporting baseline and applied execution ids, none of which are here - see PositionSnapshot and PositionTracker.restore. Treating a Position as a checkpoint would silently reset PnL and re-admit already-applied fills.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.Position"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "accounting_key"
    DATUM_TIME_FIELD: ClassVar[str] = "publication_time"

    accounting_key: str = Field(alias="accountingKey")
    """The routing key: the canonical encoding of the accounting identity triple (strategyId, portfolioId, instrumentId), identical in form to the key Execution, Cost and EventVoid carry. See AccountingIdentity for the encoding.
This replaced instrumentId as the key. The original kept positions apart by encoding the strategy in the topic name (POS-STATE-PUB_<strategyId>), and this schema was written before D4a made the identity triple explicit, so it inherited instrumentId as its key. But Beacon routes one-to-one per (topic, key), so keying on the instrument alone allows exactly one publisher per instrument on a topic: two strategies holding CL would contend for one routing slot, and their published positions would be indistinguishable from one another. Changed while this schema is unpublished and nothing consumes it, which is the cheapest it will be"""
    strategy_id: str = Field(alias="strategyId")
    """The strategy whose position this is. One component of the accounting identity (D4a).
Carried as its own field rather than only folded into accountingKey, so a consumer can filter and group without parsing the key. The manager keys its trackers by the full triple; this is that identity surviving into the published view instead of being discarded at the last step"""
    portfolio_id: str = Field(alias="portfolioId")
    """The portfolio whose position this is. One component of the accounting identity (D4a)"""
    instrument_id: str = Field(alias="instrumentId")
    """Instrument identifier, and one component of the accounting identity. No longer the routing key: see accountingKey above.
The old position manager keyed its trackers by the fill's datum key, falling back to the fill's instrument id when the key was not a known security for the strategy. Here identity and routing are the same explicit triple, so no fallback is needed"""
    position_time: int = Field(alias="positionTime")
    """The accounting time: when this position held, in epoch milliseconds. The business time of the event that produced the point, so two points are ordered by when they happened rather than by when anybody was told.
WHY THERE ARE TWO TIMES ON THIS MESSAGE. positionTime is when the position held; the publication time is when this message was put on the bus. They are the same for a point published as it is booked, and they differ exactly when something was delayed: an event held waiting for its instrument description is booked when the description arrives, and a point retained through a failed publication reaches the bus later still. The old A_Datum distinguished datumTime from publish and receive time for the same reason, and collapsing them here cost more than the field saved.
One of the two has to be the routing time, and it has to be this one. The bus refuses an event stamped before the current simulation time, so a point published under the accounting time of a transition that happened earlier is not merely confusing, it cannot be published at all: a release across a tick boundary was booked, retained and permanently unsendable. Routing on the publication time makes it sendable; carrying the accounting time as an ordinary field means nothing is lost by doing so"""
    publication_time: int = Field(alias="publicationTime")
    """The routing time: when this message was published, in epoch milliseconds. At or after positionTime, never before.
A republished point keeps its positionTime and takes a new publicationTime, so a retry is visibly a retry rather than a second position at a second moment"""
    signed_position: int = Field(alias="signedPosition")
    """Signed position size. Positive long, negative short, zero flat. An int64 exactly as the original, which forecloses fractional quantities; widening it would be a wire version bump, so it is a decision rather than an oversight"""
    position_vwap: Decimal = Field(alias="positionVwap")
    """Volume-weighted average price per unit at which the position was acquired. Zero when the position is flat, so a consumer must read signedPosition to tell "flat" from "acquired at zero".
Exact decimal, not the original's double. The old Money type routed every read and clone through float, which lost 2.88 on a single clone of 123456789.12 - the measured defect that makes the old monetary model unportable as-is"""
    position_point: str = Field(alias="positionPoint")
    """Why this position point exists, as a string code. One of UNDEF, ID_TRD, REF_TRD, ID_MARK, CASHFLOW, EON, SOD, EOD, SON, CACT, REF - the constants of the original PositionPoint enum, unchanged.
A string rather than an enum because pulse-data's manifest normaliser and generators have no enum support yet; it is validated at application level until they do. This is a generator limitation, not a modelling choice"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.accounting_key

    @property
    def datum_time(self) -> int:
        return self.publication_time
