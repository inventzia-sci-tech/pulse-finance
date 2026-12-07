# SPDX-License-Identifier: AGPL-3.0-or-later OR LicenseRef-Inventzia-Commercial
# Copyright (c) 2013-2026 Magrino Bini, Paola Apruzzese, Inventzia Science and Technology Ltd.
#
# This file is part of pulse-finance.
#
# pulse-finance is dual-licensed:
#   - Under the GNU Affero General Public License v3.0 or later (see LICENSE-AGPL-3.0).
#   - Under a commercial license (see LICENSE-COMMERCIAL.txt).
#     Contact operations@inventzia.com.
"""The Python universe client, on exactly what the Java universe gateway publishes.

``tests/fixtures/universe/timeline_2024-03-01_2024-06-30.jsonl`` is the Java gateway's stream for the
sample universe over that run, pinned by the Java UniverseTimelineFixtureTest. Replaying it through a
Python UniverseActor must give the same answers the Java client gives.
"""
from __future__ import annotations

import sys
from datetime import date, datetime, timezone
from decimal import Decimal
from pathlib import Path

import pytest

# The finance sources from this checkout, as test_generated_bindings imports them; pulse-data and
# pulse-beacon come from the environment (CI installs both at their pinned revisions).
# No bytecode: a __pycache__ beside the generated bindings reads as a mismatch to regen.sh --check.
_SRC = Path(__file__).resolve().parents[1] / "src"
if str(_SRC) not in sys.path:
    sys.path.insert(0, str(_SRC))
sys.dont_write_bytecode = True

from inventzia.pulse.data.datum.codec import TaggedCodec
from inventzia.pulse.data.datum.registry import build_registry
from inventzia.pulse.data.schemas.platform.heart_beat import HeartBeat
from inventzia.pulse.finance.schemas.provider import FinanceDatumTypeProvider
from inventzia.pulse.finance.schemas.reference.broker_mapping import BrokerMapping
from inventzia.pulse.finance.schemas.reference.instrument_identifier import InstrumentIdentifier
from inventzia.pulse.finance.schemas.reference.trading_restriction import TradingRestriction
from inventzia.pulse.finance.schemas.reference.universe import Universe
from inventzia.pulse.finance.schemas.reference.universe_member import UniverseMember
from inventzia.pulse.finance.universe import (Decision, IdentifierMap, Permission, SideRule,
                                              TradingRestrictions, UniverseActor, UniverseSets,
                                              UniverseView, BrokerMappings)

_TIMELINE = Path(__file__).parent / "fixtures" / "universe" / "timeline_2024-03-01_2024-06-30.jsonl"


def t(iso: str) -> int:
    return int(datetime.fromisoformat(iso.replace("Z", "+00:00")).astimezone(timezone.utc).timestamp() * 1000)


START = t("2024-03-01T00:00:00Z")


@pytest.fixture(scope="module")
def timeline():
    # An explicit registry rather than entry-point discovery: this checkout's finance sources are on
    # the path but the package is not installed, so discovery would find no finance provider (and
    # would only appear to work where a stale local build left an egg-info under src/).
    codec = TaggedCodec(build_registry([FinanceDatumTypeProvider()]))
    return [codec.from_tagged_json(line) for line in _TIMELINE.read_text().splitlines() if line]


class Probe(UniverseActor):
    """A client that holds the universe and records what else it was given."""

    def __init__(self):
        super().__init__("probe")
        self.changes: list[str] = []
        self.data: list = []

    def on_universe_change(self, topic_name, record):
        self.changes.append(topic_name)

    def on_data(self, topic_name, datum):
        self.data.append(datum)


def replay(timeline, until: int) -> Probe:
    probe = Probe()
    for record in timeline:
        if record.publication_time > until:
            break
        probe.on_event("reference." + type(record).__name__, record)
    return probe


# ---------------------------------------------------------------------------------- the stream

def test_the_stream_is_the_java_gateways_opening_image_then_dated_changes(timeline):
    assert len(timeline) == 144
    assert sum(1 for r in timeline if r.publication_time == START) == 126
    assert [r.publication_time for r in timeline] == sorted(r.publication_time for r in timeline)
    cl = next(r for r in timeline if getattr(r, "instrument_id", None) == "CL_202409"
              and type(r).__name__ == "Instrument")
    assert cl.publication_time == START
    assert cl.as_of_time == t("2024-01-02T00:00:00Z"), "when it last changed, kept"


# ---------------------------------------------------------------------------------- the client

def test_a_python_client_holds_the_same_universe_the_java_client_holds(timeline):
    u = replay(timeline, t("2024-05-15T00:00:00Z")).universe
    assert len(u.instruments) == 13
    oj = u.instrument("OJ_202407")
    assert oj.contract_multiplier * oj.price_unit_factor == Decimal("150")
    assert u.identifiers.instrument_of("IB_CONID", "345678901") == "CL_202409"
    assert u.identifiers.value_of("ISIN", "AAPL") == "US0378331005"
    assert len(u.sets.members("TRADED")) == 8 and u.sets.contains("TRADED", "UST_20340515_4.375")
    assert u.sets.universes_of("AAPL") == ["NDQ100", "SP500", "US_EQTY"]
    assert [i.instrument_id for i in u.instruments_in("US_EQTY")] == ["AAPL", "SPY"]
    resolved = u.brokers.resolve("IB", "CL_202409")
    assert (resolved.broker_symbol, resolved.routing_exchange, resolved.market_data_type) == \
           ("CL", "NYMEX", "MIDPOINT")
    assert resolved.long_cutoff_date == date(2024, 8, 14)
    assert resolved.source_of == {"broker_symbol": "DEFAULT", "routing_exchange": "ROOT",
                                  "market_data_type": "ROOT", "long_cutoff_date": "INSTRUMENT",
                                  "short_cutoff_date": "INSTRUMENT"}
    assert u.last_publication_time == t("2024-05-15T00:00:00Z")


def test_the_client_sees_the_universe_change_at_the_same_moments_as_in_java(timeline):
    # The same moments as the Java UniverseEngineTest's probe.
    halted = replay(timeline, t("2024-03-01T05:30:00Z")).universe
    assert halted.restrictions.permits("EGERIA", "4043", Decimal(300), Decimal(-300)) == Decision(
        False, "the long side of 4043 is frozen, though it must be closed once trading resumes")
    assert halted.restrictions.required_to_close("EGERIA", "4043", Decimal(300)) == Decimal(-300)
    assert len(halted.sets.members("TRADED")) == 7

    lifted = replay(timeline, t("2024-03-01T07:00:00Z")).universe
    assert lifted.restrictions.permits("EGERIA", "4043", Decimal(300), Decimal(-300)).allowed

    june = replay(timeline, t("2024-06-04T12:00:00Z")).universe
    assert june.sets.members("US_EQTY") == frozenset({"AAPL"}), "SPY left on 3 June"
    assert june.brokers.resolve("IB", "CL_202409").market_data_type == "TRADES"


def test_a_subclass_gets_universe_changes_and_its_own_data_separately(timeline):
    probe = replay(timeline, START)
    assert set(probe.changes) == {"reference.Instrument", "reference.InstrumentIdentifier",
                                  "reference.BrokerMapping", "reference.Universe",
                                  "reference.UniverseMember", "reference.TradingRestriction"}
    beat = HeartBeat.model_validate({"beatKey": "SOD", "beatTime": START})
    probe.on_event("valuation", beat)
    assert probe.data == [beat]
    assert not UniverseView.is_universe_record(beat)


# ---------------------------------------------------------------------------------- the rules

def _identifier(iid, scheme, value, at=1):
    return InstrumentIdentifier.model_validate({"identifierKey": f"{iid}|{scheme}", "asOfTime": at,
                                                "publicationTime": at, "instrumentId": iid,
                                                "scheme": scheme, "value": value})


def test_identifiers_stay_bijective_and_standard_codes_are_checked():
    m = IdentifierMap([_identifier("CL_202409", "IB_LOCAL_SYMBOL", "CLU4")])
    with pytest.raises(ValueError, match="IB_LOCAL_SYMBOL 'CLU4' already names CL_202409"):
        m.accept(_identifier("CL_202412", "IB_LOCAL_SYMBOL", "CLU4"))
    m.accept(_identifier("CL_202409", "IB_LOCAL_SYMBOL", "CLV4", 2))
    assert m.instrument_of("IB_LOCAL_SYMBOL", "CLU4") is None, "the old value is freed"
    for scheme, bad, why in (("ISIN", "US0378331006", "wrong check digit"),
                             ("CUSIP", "037833101", "wrong check digit"),
                             ("SEDOL", "BH4HKS4", "wrong check digit"),
                             ("IB_CONID", "26559x", "is not a number")):
        with pytest.raises(ValueError, match=why):
            m.accept(_identifier("AAPL", scheme, bad))
    for scheme, good in (("ISIN", "US0378331005"), ("CUSIP", "037833100"), ("SEDOL", "BH4HKS3")):
        m.accept(_identifier("AAPL", scheme, good))


def _universe(uid, at, count):
    return Universe.model_validate({"universeId": uid, "asOfTime": at, "publicationTime": at,
                                    "memberCount": count})


def _member(uid, at, iid):
    return UniverseMember.model_validate({"memberKey": f"{uid}|{iid}", "asOfTime": at,
                                          "publicationTime": at, "universeId": uid,
                                          "instrumentId": iid})


def test_a_snapshot_is_invisible_until_complete_and_then_replaces_the_last():
    s = UniverseSets()
    s.accept_universe(_universe("A", 1, 1))
    s.accept_member(_member("A", 1, "AAPL"))
    s.accept_universe(_universe("A", 2, 2))
    s.accept_member(_member("A", 2, "CL_202409"))
    assert s.members("A") == frozenset({"AAPL"}), "the old snapshot stays in force"
    s.accept_member(_member("A", 2, "SPY"))
    assert s.members("A") == frozenset({"CL_202409", "SPY"}), "AAPL left"
    with pytest.raises(ValueError, match="is not newer than the one in force"):
        s.accept_universe(_universe("A", 2, 1))
    with pytest.raises(RuntimeError, match="belongs to no announced snapshot"):
        s.accept_member(_member("B", 1, "AAPL"))


def _restriction(scope, iid, long_side, short_side, at=1):
    return TradingRestriction.model_validate({"restrictionKey": f"{scope}|{iid}", "asOfTime": at,
                                              "publicationTime": at, "scope": scope,
                                              "instrumentId": iid, "longSide": long_side,
                                              "shortSide": short_side})


@pytest.mark.parametrize("firm, strategy", [("FROZEN", "CLOSE"), ("CLOSE", "FROZEN")])
def test_a_halt_and_a_liquidation_keep_both_facts_in_either_order(firm, strategy):
    r = TradingRestrictions()
    r.accept(_restriction("ALL", "4043", firm, firm))
    r.accept(_restriction("EGERIA", "4043", strategy, strategy))
    assert r.effective("EGERIA", "4043").long_side == SideRule(Permission.NONE, True)
    assert r.required_to_close("EGERIA", "4043", Decimal(-50)) == Decimal(50)


def test_an_order_is_judged_per_side_in_exact_decimals():
    r = TradingRestrictions()
    r.accept(_restriction("ALL", "AAPL", "REDUCE_ONLY", "REDUCE_ONLY"))
    assert r.permits("S", "AAPL", Decimal(100), Decimal(-60)).allowed
    assert r.permits("S", "AAPL", Decimal(100), Decimal(-160)) == Decision(
        False, "the short side of AAPL may not increase (it is reduce-only)")
    r.accept(_restriction("ALL", "BTCUSD", "OPEN", "REDUCE_ONLY"))
    assert r.permits("S", "BTCUSD", Decimal("0.015"), Decimal("-0.015")).allowed
    assert not r.permits("S", "BTCUSD", Decimal("0.015"), Decimal("-0.01500001")).allowed
    with pytest.raises(ValueError, match="is older than the one in force"):
        r.accept(_restriction("ALL", "AAPL", "OPEN", "OPEN", at=0))


def _mapping(level, subject, **fields):
    payload = {"mappingKey": f"IB|{level}|{subject}", "asOfTime": 1, "publicationTime": 1,
               "broker": "IB", "level": level, "subject": subject}
    payload.update(fields)
    return BrokerMapping.model_validate(payload)


def test_a_mapping_says_something_and_cutoffs_belong_to_contracts():
    b = BrokerMappings(require_known_subjects=False)
    with pytest.raises(ValueError, match="the record sets no field"):
        b.accept(_mapping("ROOT", "CL"))
    with pytest.raises(ValueError, match="cutoff dates belong to one contract"):
        b.accept(_mapping("ROOT", "CL", longCutoffDate="2024-08-14"))
    b.accept(_mapping("INSTRUMENT", "BTCUSD", brokerSymbol="BTC"))
    with pytest.raises(ValueError, match="not in the master"):
        b.resolve("IB", "BTCUSD")
