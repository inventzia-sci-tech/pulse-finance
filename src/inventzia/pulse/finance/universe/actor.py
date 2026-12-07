# SPDX-License-Identifier: AGPL-3.0-or-later OR LicenseRef-Inventzia-Commercial
# Copyright (c) 2013-2026 Magrino Bini, Paola Apruzzese, Inventzia Science and Technology Ltd.
#
# This file is part of pulse-finance.
#
# pulse-finance is dual-licensed:
#   - Under the GNU Affero General Public License v3.0 or later (see LICENSE-AGPL-3.0).
#   - Under a commercial license (see LICENSE-COMMERCIAL.txt).
#     Contact operations@inventzia.com.
"""
The base of every Python client that uses the universe: the mirror of the Java ``UniverseActor``.

It receives what a universe gateway publishes, keeps it in one :class:`UniverseView`, and hands
everything else to the subclass's :meth:`on_data`. A subclass reads the universe through
:attr:`universe` and may override :meth:`on_universe_change`, called after the view already holds
the change.
"""
from __future__ import annotations

from abc import abstractmethod

from inventzia.pulse.beacon.core.actor import BeaconActor
from inventzia.pulse.data.datum.datum import Datum
from inventzia.pulse.finance.universe.view import UniverseView


class UniverseActor(BeaconActor):
    """A client holding the universe. Subclasses implement :meth:`on_data`."""

    def __init__(self, name: str):
        super().__init__(name)
        self._universe = UniverseView()

    @property
    def universe(self) -> UniverseView:
        """What this client knows about the universe."""
        return self._universe

    def on_event(self, topic_name: str, datum: Datum) -> None:
        """Route a record: a universe record to the view, anything else to :meth:`on_data`.

        A subclass may wrap this but must call it, or the view stops being kept.
        """
        if self._universe.apply(datum):
            self.on_universe_change(topic_name, datum)
        else:
            self.on_data(topic_name, datum)

    def on_universe_change(self, topic_name: str, record: Datum) -> None:
        """A universe record has been applied to the view. Default: nothing."""

    @abstractmethod
    def on_data(self, topic_name: str, datum: Datum) -> None:
        """Anything that is not a universe record."""
