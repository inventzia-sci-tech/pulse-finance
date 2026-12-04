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
# Source: schemas/common/event_void.yaml
# Regenerate: python schemas/schemas-generators/generate_python.py

from __future__ import annotations
from pydantic import BaseModel, ConfigDict, Field
from typing import ClassVar, Optional


class EventVoid(BaseModel):
    """
    An earlier booked event is invalidated: it is to be treated as though it had never been applied. ONE TYPE, BECAUSE THE OPERATION IS ONE OPERATION. A venue busting a trade, correcting a trade, and reversing a fee are the same act on three different events, and the mechanism that carries them out, replay with exclusion, works by event id regardless of what the event was. Separate ExecutionVoid, CostVoid and CorpActionVoid types would share every field and differ in none of the ones that matter, which is the duplication that left the old code with eleven message classes whose copy-pasted fields had silently drifted apart. WHY THIS LIVES IN common/ AND NOT orderflow/. It serves fills, costs and corporate actions alike, so naming it for any one of those families would misdescribe it. The directory sets the generated package and therefore the TYPE_ID, so this is a wire-visible choice rather than filing. A CORRECTION IS A VOID PLUS A REPLACEMENT. There is no separate correction type and no corrected values on this one. The corrected version arrives as an ordinary event of its own kind, with its own event id, and replacedByEventId names it. That falls out of D4a rather than being an extra rule: every message already needs a new immutable event id, so a corrected fill must be a new event in any case, since reusing the original's id would have it deduplicated and discarded. Carrying replacement values here instead would restate every field of Execution and make "optional" mean two different things at once, absent because unchanged or absent because this is an outright bust. HOW IT IS APPLIED: REPLAY WITH EXCLUSION (D7), NEVER AN OPPOSITE TRADE. No composition of the kernel's entry points reverses a fill that later fills have built on: the allocation the voided fill performed against the exposure of the moment is not recoverable from the current state, and an opposite-side trade manufactures new realized PnL instead of unwinding an allocation. So the position is rebuilt: every event booked against it is re-applied in its original application order, without the voided one, and a replacement on the same position takes the voided event's place in that order. The voided event is retained as VOIDED, never deleted, and the corrected state is published as a COR- point (COR-TRD, COR-CASHFLOW, COR-CACT). A VOID FOR AN EVENT WE NEVER BOOKED IS A RECONCILIATION ITEM, NOT AN ERROR. Nothing is excluded, so it is arithmetically harmless; but it is strong evidence that the original event was missed, which is more serious than the void itself, so it must be surfaced rather than quietly dropped. The same rule as a fill arriving for an order this process has no record of.
    """

    model_config = ConfigDict(extra="ignore", frozen=True)

    TYPE_ID:      ClassVar[str] = "com.inventzia.pulse.finance.schemas.common.EventVoid"
    TYPE_VERSION: ClassVar[int] = 1
    DATUM_KEY_FIELD:  ClassVar[str] = "accounting_key"
    DATUM_TIME_FIELD: ClassVar[str] = "event_time"

    accounting_key: str = Field(alias="accountingKey")
    """The routing key: the canonical encoding of the accounting identity triple (strategyId, portfolioId, instrumentId), identical in form to Execution's and Cost's, so a void reaches the same tracker as the event it invalidates. See AccountingIdentity"""
    event_time: int = Field(alias="eventTime")
    """The business time of the void itself, in epoch milliseconds: when the source invalidated the event, not when the voided event happened. The original's own time stays on the original. Duplicating it here would create a second account of one fact that could disagree with the first"""
    event_id: str = Field(alias="eventId")
    """This message's own identity, mandatory because every mutating input carries one (D4a) and a void is a mutation like any other. Adapter-composed and source-scoped exactly as Execution's is. Distinct from voidedEventId below, which identifies a different event entirely: a void that reused the voided event's id would be discarded as an already-applied duplicate"""
    instrument_id: str = Field(alias="instrumentId")
    """The instrument of the voided event. One component of the accounting identity"""
    strategy_id: str = Field(alias="strategyId")
    """The strategy whose position the voided event was booked against. One component of the accounting identity (D4a)"""
    portfolio_id: str = Field(alias="portfolioId")
    """The portfolio whose position the voided event was booked against. One component of the accounting identity (D4a)"""
    source_id: str = Field(alias="sourceId")
    """The source that produced this message, scoping every external identifier on it. Required for the same reason as on Execution: two sources may issue the same external reference, and nothing can separate them afterwards if the namespace was not recorded at ingestion"""
    voided_event_id: str = Field(alias="voidedEventId")
    """The event id of the event being invalidated: what the exclusion set is expressed in, and so the only field the replay mechanism needs.
The adapter recomposes it from the same source-scoped tuple it used when it built the original event's id. This is the reason that composition has to be deterministic rather than merely unique, stated as a requirement on Execution's eventId: a random id per message would leave a later void with no way to name what it voids"""
    voided_type_id: str = Field(alias="voidedTypeId")
    """The TYPE_ID of the event being invalidated, as the source's message was classified by the adapter: for example com.inventzia.pulse.finance.schemas.orderflow.Execution.
A fact about this message rather than a copy of the original, which is why it is carried despite the journal already knowing the answer. It earns its place in the case that matters most, a void whose original was never booked: there the journal has nothing to consult, and triage needs to know whether a fill or a fee went missing. Where the original IS present and this field disagrees with it, that is a conflict to report, exactly as a changed payload under an already-seen identity is, and never a reason to reinterpret the original"""

    voided_source_reference: Optional[str] = Field(None, alias="voidedSourceReference")
    """The source's own reference for the voided event, scoped by sourceId: for an execution the venue's ExecRefID (19), for a charge whatever id it was billed under.
What a reconciliation against a broker statement matches on, and the evidence from which voidedEventId was derived. Optional rather than required, because the event being voided may itself have had no source identifier: Cost.venueChargeId is optional precisely because many sources bill in aggregate without one, and a void of such a charge can hardly supply what the charge did not have"""
    replaced_by_event_id: Optional[str] = Field(None, alias="replacedByEventId")
    """The event id of the replacement, when this void is one half of a correction. Absent means an outright bust with nothing taking the voided event's place.
This is what makes a half-applied correction detectable rather than silent. A correction is two events where the source sent one, so the window in which the void has been applied and the replacement has not is a window in which the position is short an event. A monitor can flag a void whose named replacement never arrived; without this field the same situation is indistinguishable from an ordinary bust.
Ordering needs no special handling: both events land in the journal, replay applies them in order, and the exclusion set is computed from the voids, so a replacement arriving before its void is harmless"""
    reason: Optional[str] = None
    """Why the source invalidated the event, in free text, where it says. Optional, because the fact of the void is complete without it, unlike Cost.explanation, which identifies what a charge actually is and is therefore required. Never parsed to make a booking decision"""

    # -- Datum protocol ---------------------------------------------------

    @property
    def datum_key(self) -> str:
        return self.accounting_key

    @property
    def datum_time(self) -> int:
        return self.event_time
