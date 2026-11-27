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
# Source: schemas/common/event_outcome.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class EventOutcome(BaseModel):
    """
    The position manager's own account of what it did with an event: held it, released it, refused it, or booked it and failed to tell anybody. WHY THIS EXISTS. A recording holds what travelled the bus. Everything the manager declines to do travels nothing: a fill held because its instrument has not arrived publishes no position, a distribution quarantined for being in the wrong currency publishes no position, and a publication that throws never reaches the recorder by definition. Those were visible only in the run's console log, which is prose, is not ordered with the data, and cannot be filtered or followed. Yet they are exactly the facts a reader of the stream needs, because each one is the books knowing something a subscriber does not. THE SAME MOVE pulse-beacon MADE FOR ITS OWN LIFECYCLE. Engine and gateway transitions arrive on the status topic as ordinary events, so they sort, filter and follow like the data around them and need no special handling anywhere downstream. This is that, for the layer above: the manager's lifecycle in the same stream as the bookings it explains. NOT A SECOND SOURCE OF TRUTH. The ledger remains the record of what state an event is in, and the quarantine remains the durable store of what is held and why. This is a notification that one of those things happened, carrying enough to be read on its own without being the thing that anybody recovers from. A run that drops these events is less legible; it is not less correct. WHAT IS DELIBERATELY NOT HERE. A benign duplicate: a redelivery that matches what was already booked means nothing moved, which is the deduplication working, and in a replay those are routine enough to drown the stream they are meant to clarify. A duplicate whose payload CONFLICTS with what was booked is a different matter and is quarantined, so it appears here as a quarantine like any other.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.common.EventOutcome"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "component"
    DATUM_TIME_FIELD: ClassVar[str] = "outcome_time"

    component: str
    """The routing key: the name of the actor reporting the outcome.
The component rather than a single constant, so that two managers in one engine can report on one topic. Beacon routes one-to-one per (topic, key) and refuses a conflicting registration, so a constant key would not merely crowd them together, it would stop the second one being registered at all. The same lesson as the published position, which keyed on instrumentId until two strategies holding one instrument proved it could not"""
    outcome_time: int = Field(alias="outcomeTime")
    """When the manager reached this outcome, in epoch milliseconds: the dispatch time of whatever it was handling, not the time of the event being reported on.
The two differ exactly when it matters. A fill held on Monday and released on Tuesday, because its instrument description arrived then, produces a RELEASED outcome at Tuesday's time about an event timed Monday; stamping it Monday would place a fact before the moment it became true. The event's own time is carried separately in eventTime, so both are available and neither has to be inferred from the other"""
    outcome: str
    """What happened, as a string code. One of:
QUARANTINED, the event was received and refused, and is held in the durable quarantine with the reason in detail. Nothing was booked. HELD is the ledger's word for the same state.
RELEASED, an event that had been quarantined was retried and booked, usually because the instrument description it was waiting for arrived. The position point it produced is published separately, on the position topic.
PUBLICATION_FAILED, the booking stands and the subscriber was not told. The event remains BOOKED rather than PUBLISHED and the update is retained for republication, so what a subscriber is missing stays answerable.
PUBLICATION_REPAIRED, a retained update reached the bus on a later attempt. Its position is published on the position topic as it originally stood, so the two together say that the gap is closed and when it closed.
QUOTE_REFUSED, a quote did not become the mark. Not an error in itself: the ordinary reasons are a one-sided market and a price in units a corporate action has superseded, both of which are the valuation policy working. Recorded because a position reporting no valuation, with quotes plainly arriving, is otherwise unexplainable from the stream.
UNHANDLED, a payload arrived on a subscribed topic that this actor has no handler for. A subscription nobody handles looks like a quiet feed, which is the one failure that reads as success.
A string rather than an enum for the same reason as positionPoint: pulse-data's generators have no enum support yet, so it is validated at application level until they do"""
    detail: str
    """Why, in the manager's own words, and the reason this type is worth carrying at all.
Every refusal in the manager names what it is waiting for or what it could not reconcile, and that sentence is the part a reader acts on. It is free text and must not be parsed: the outcome code is what a program branches on"""

    event_id: Optional[str] = Field(None, alias="eventId")
    """The event this outcome is about, where there is one.
Optional because a blank or missing event id is itself a quarantinable condition, and that incident must be reportable: an event with no deduplication identity cannot be booked, but it was still received, and dropping the report because the field it lacks is the field we would key it by would lose exactly the arrival that needs explaining.
There is deliberately no receiptId beside this. For a held event the quarantine's receipt IS the event id, so a second field would restate it; for an incident the receipt is generated and currently reaches the caller only inside detail. Carrying it properly means putting it on IngestionResult, which is worth doing and is not done here: a field nothing can fill is worse than an absent one"""
    event_time: Optional[int] = Field(None, alias="eventTime")
    """The business time of the event being reported on, where it has one. See outcomeTime for why both are carried"""
    event_type_id: Optional[str] = Field(None, alias="eventTypeId")
    """The datum type of the event being reported on, as its TYPE_ID. Named eventTypeId rather than typeId so it cannot be confused with this message's own type on the wire"""
    source_id: Optional[str] = Field(None, alias="sourceId")
    """The source that sent the event being reported on, where it has one. A refusal is often a property of the feed rather than of the event, so the count by source is the first thing worth knowing"""
    accounting_key: Optional[str] = Field(None, alias="accountingKey")
    """The accounting identity the event belonged to, where it is known: the canonical (strategyId, portfolioId, instrumentId) encoding, as on Execution and PositionState.
Carried as an ordinary field rather than as the routing key, because this stream is keyed by component. A reader who wants one identity's outcomes filters on it; one who wants a manager's outcomes subscribes"""
    strategy_id: Optional[str] = Field(None, alias="strategyId")
    """The strategy of the event being reported on, where it is known"""
    portfolio_id: Optional[str] = Field(None, alias="portfolioId")
    """The portfolio of the event being reported on, where it is known"""
    instrument_id: Optional[str] = Field(None, alias="instrumentId")
    """The instrument of the event being reported on, where it is known. Present for a refused quote, which has an instrument but no accounting identity: a quote is not booked to anyone"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.component

    @property
    def datum_time(self) -> int:
        return self.outcome_time
