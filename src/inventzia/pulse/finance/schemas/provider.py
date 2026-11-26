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
# Source: all schemas under schemas_yaml/
# Regenerate: python schemas/schemas-generators/generate_python.py

"""The datum-type provider (generated) for com.inventzia.pulse.finance."""

from inventzia.pulse.data.datum.provider import DatumTypeBinding
from inventzia.pulse.finance.schemas.position import Position
from inventzia.pulse.finance.schemas.position_state import PositionState
from inventzia.pulse.finance.schemas.common.event_outcome import EventOutcome
from inventzia.pulse.finance.schemas.common.event_void import EventVoid
from inventzia.pulse.finance.schemas.marketdata.quote import Quote
from inventzia.pulse.finance.schemas.orderflow.corp_action import CorpAction
from inventzia.pulse.finance.schemas.orderflow.cost import Cost
from inventzia.pulse.finance.schemas.orderflow.execution import Execution
from inventzia.pulse.finance.schemas.reference.instrument import Instrument


class FinanceDatumTypeProvider:
    """Datum types contributed by com.inventzia.pulse.finance, discovered via the SPI."""

    def provider_id(self) -> str:
        return "com.inventzia.pulse.finance"

    def spi_version(self) -> int:
        return 1

    def package_version(self) -> str:
        return "0.1.0.dev0"

    def bindings(self) -> "list[DatumTypeBinding]":
        return [
            DatumTypeBinding(Position.TYPE_ID, Position.TYPE_VERSION, Position),
            DatumTypeBinding(PositionState.TYPE_ID, PositionState.TYPE_VERSION, PositionState),
            DatumTypeBinding(EventOutcome.TYPE_ID, EventOutcome.TYPE_VERSION, EventOutcome),
            DatumTypeBinding(EventVoid.TYPE_ID, EventVoid.TYPE_VERSION, EventVoid),
            DatumTypeBinding(Quote.TYPE_ID, Quote.TYPE_VERSION, Quote),
            DatumTypeBinding(CorpAction.TYPE_ID, CorpAction.TYPE_VERSION, CorpAction),
            DatumTypeBinding(Cost.TYPE_ID, Cost.TYPE_VERSION, Cost),
            DatumTypeBinding(Execution.TYPE_ID, Execution.TYPE_VERSION, Execution),
            DatumTypeBinding(Instrument.TYPE_ID, Instrument.TYPE_VERSION, Instrument),
        ]

    def manifest(self):
        return "pdm1|com.inventzia.pulse.finance|com.inventzia.pulse.finance.schemas.Position:1:82b20d11c9c5278feb77629f4a0309e0686f2230115b746e935f5a906f2fcaed;com.inventzia.pulse.finance.schemas.PositionState:1:694a831bda5dfe6fe1fe332b52981ce2364e941fd9626f7788ae889496438ea5;com.inventzia.pulse.finance.schemas.common.EventOutcome:1:a679335d633ffb1e6aff3caecc746daa18b909124f58bf188227e3b87ef5bb64;com.inventzia.pulse.finance.schemas.common.EventVoid:1:6a968ec8e8b15a4402f4efc74277e60d3775f51e01d3d2981cee10226ce4b74e;com.inventzia.pulse.finance.schemas.marketdata.Quote:1:bba4917f2188bd3ea595ca2ebca5faf7c0ff704b6c0ccdc18418b6d282bd1810;com.inventzia.pulse.finance.schemas.orderflow.CorpAction:1:9461717394518b35356b02c114015d24a804ae7fe554a958c897017e75c83126;com.inventzia.pulse.finance.schemas.orderflow.Cost:1:fa9e11eb9530f25cc7625272d84507838f2832bccb4c6956de4269c9e2c1b55f;com.inventzia.pulse.finance.schemas.orderflow.Execution:1:03bde2494c10fc61d02675f81eccc17eae9cf6f5d671bb6f095b24cfbacc7af2;com.inventzia.pulse.finance.schemas.reference.Instrument:1:56589049cfd905c8e121613f57def472aa7556e1fb8d2dc58c45421b719e48d7"
