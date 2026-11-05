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
from inventzia.pulse.finance.schemas.common.event_void import EventVoid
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
            DatumTypeBinding(EventVoid.TYPE_ID, EventVoid.TYPE_VERSION, EventVoid),
            DatumTypeBinding(Cost.TYPE_ID, Cost.TYPE_VERSION, Cost),
            DatumTypeBinding(Execution.TYPE_ID, Execution.TYPE_VERSION, Execution),
            DatumTypeBinding(Instrument.TYPE_ID, Instrument.TYPE_VERSION, Instrument),
        ]

    def manifest(self):
        return "pdm1|com.inventzia.pulse.finance|com.inventzia.pulse.finance.schemas.Position:1:aee6114c21acc79c24c599ed7147e9d976276c6e8200cbea9fbfe3a2e7f639d4;com.inventzia.pulse.finance.schemas.common.EventVoid:1:6a968ec8e8b15a4402f4efc74277e60d3775f51e01d3d2981cee10226ce4b74e;com.inventzia.pulse.finance.schemas.orderflow.Cost:1:fa9e11eb9530f25cc7625272d84507838f2832bccb4c6956de4269c9e2c1b55f;com.inventzia.pulse.finance.schemas.orderflow.Execution:1:03bde2494c10fc61d02675f81eccc17eae9cf6f5d671bb6f095b24cfbacc7af2;com.inventzia.pulse.finance.schemas.reference.Instrument:1:56589049cfd905c8e121613f57def472aa7556e1fb8d2dc58c45421b719e48d7"
