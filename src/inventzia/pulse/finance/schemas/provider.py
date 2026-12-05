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
from inventzia.pulse.finance.schemas.position_state import PositionState
from inventzia.pulse.finance.schemas.common.event_outcome import EventOutcome
from inventzia.pulse.finance.schemas.common.event_void import EventVoid
from inventzia.pulse.finance.schemas.marketdata.quote import Quote
from inventzia.pulse.finance.schemas.orderflow.corp_action import CorpAction
from inventzia.pulse.finance.schemas.orderflow.cost import Cost
from inventzia.pulse.finance.schemas.orderflow.execution import Execution
from inventzia.pulse.finance.schemas.reference.broker_mapping import BrokerMapping
from inventzia.pulse.finance.schemas.reference.instrument import Instrument
from inventzia.pulse.finance.schemas.reference.instrument_identifier import InstrumentIdentifier
from inventzia.pulse.finance.schemas.reference.trading_restriction import TradingRestriction
from inventzia.pulse.finance.schemas.reference.universe import Universe
from inventzia.pulse.finance.schemas.reference.universe_member import UniverseMember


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
            DatumTypeBinding(PositionState.TYPE_ID, PositionState.TYPE_VERSION, PositionState),
            DatumTypeBinding(EventOutcome.TYPE_ID, EventOutcome.TYPE_VERSION, EventOutcome),
            DatumTypeBinding(EventVoid.TYPE_ID, EventVoid.TYPE_VERSION, EventVoid),
            DatumTypeBinding(Quote.TYPE_ID, Quote.TYPE_VERSION, Quote),
            DatumTypeBinding(CorpAction.TYPE_ID, CorpAction.TYPE_VERSION, CorpAction),
            DatumTypeBinding(Cost.TYPE_ID, Cost.TYPE_VERSION, Cost),
            DatumTypeBinding(Execution.TYPE_ID, Execution.TYPE_VERSION, Execution),
            DatumTypeBinding(BrokerMapping.TYPE_ID, BrokerMapping.TYPE_VERSION, BrokerMapping),
            DatumTypeBinding(Instrument.TYPE_ID, Instrument.TYPE_VERSION, Instrument),
            DatumTypeBinding(InstrumentIdentifier.TYPE_ID, InstrumentIdentifier.TYPE_VERSION, InstrumentIdentifier),
            DatumTypeBinding(TradingRestriction.TYPE_ID, TradingRestriction.TYPE_VERSION, TradingRestriction),
            DatumTypeBinding(Universe.TYPE_ID, Universe.TYPE_VERSION, Universe),
            DatumTypeBinding(UniverseMember.TYPE_ID, UniverseMember.TYPE_VERSION, UniverseMember),
        ]

    def manifest(self):
        return "pdm1|com.inventzia.pulse.finance|com.inventzia.pulse.finance.schemas.PositionState:1:694a831bda5dfe6fe1fe332b52981ce2364e941fd9626f7788ae889496438ea5;com.inventzia.pulse.finance.schemas.common.EventOutcome:1:a679335d633ffb1e6aff3caecc746daa18b909124f58bf188227e3b87ef5bb64;com.inventzia.pulse.finance.schemas.common.EventVoid:1:6a968ec8e8b15a4402f4efc74277e60d3775f51e01d3d2981cee10226ce4b74e;com.inventzia.pulse.finance.schemas.marketdata.Quote:1:bba4917f2188bd3ea595ca2ebca5faf7c0ff704b6c0ccdc18418b6d282bd1810;com.inventzia.pulse.finance.schemas.orderflow.CorpAction:1:9461717394518b35356b02c114015d24a804ae7fe554a958c897017e75c83126;com.inventzia.pulse.finance.schemas.orderflow.Cost:1:fa9e11eb9530f25cc7625272d84507838f2832bccb4c6956de4269c9e2c1b55f;com.inventzia.pulse.finance.schemas.orderflow.Execution:1:03bde2494c10fc61d02675f81eccc17eae9cf6f5d671bb6f095b24cfbacc7af2;com.inventzia.pulse.finance.schemas.reference.BrokerMapping:1:5bf4897085cf5c62f7f3f7fa7477206bdc3b99918c5d75c6934e20b8375784b7;com.inventzia.pulse.finance.schemas.reference.Instrument:2:c55c36f012a238e30b6ccc1d4da28e09b5aa69d60568620783cd3a1cf2f803df;com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier:1:2d26232f431c6a0a6e968c3d34d71df3433e7ef1d19daf5666d64589f2b7d10b;com.inventzia.pulse.finance.schemas.reference.TradingRestriction:1:410a82702892c9e3ae79a96c1bbbefb06d36f69d08f3e33296dc5218f4bfaf34;com.inventzia.pulse.finance.schemas.reference.Universe:1:e9aaa8ee716b1e8f75f2594354a073bc401640c26a57996b412be869abd9106c;com.inventzia.pulse.finance.schemas.reference.UniverseMember:1:9fedac777006461a0d35b784d2e8508154e713f3141596204ac5a05fcefb6b62"
