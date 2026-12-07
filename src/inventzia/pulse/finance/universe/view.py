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
What a client knows about the universe: the Python mirror of the Java ``UniverseView`` and the
lookups it is built from (``IdentifierMap``, ``UniverseSets``, ``TradingRestrictions``,
``BrokerMappings``).

Each class follows its Java counterpart rule for rule, with the same messages, so a client behaves
the same in either language. Records are the generated pydantic models, received as a universe
gateway publishes them.
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from datetime import date
from decimal import Decimal
from enum import Enum
from typing import Iterable, Optional

from inventzia.pulse.finance.schemas.reference.broker_mapping import BrokerMapping
from inventzia.pulse.finance.schemas.reference.instrument import Instrument
from inventzia.pulse.finance.schemas.reference.instrument_identifier import InstrumentIdentifier
from inventzia.pulse.finance.schemas.reference.trading_restriction import TradingRestriction
from inventzia.pulse.finance.schemas.reference.universe import Universe
from inventzia.pulse.finance.schemas.reference.universe_member import UniverseMember

KEY_SEPARATOR = "|"
_NAME = re.compile(r"[A-Z][A-Z0-9_]*")


# ----------------------------------------------------------------------------------------------
# Identifiers (schema B)
# ----------------------------------------------------------------------------------------------

_ISIN = re.compile(r"[A-Z]{2}[A-Z0-9]{9}[0-9]")
_CUSIP = re.compile(r"[A-Z0-9]{8}[0-9]")
_SEDOL = re.compile(r"[0-9B-DF-HJ-NP-TV-Z]{6}[0-9]")
_FIGI = re.compile(r"[B-DF-HJ-NP-TV-Z]{2}G[B-DF-HJ-NP-TV-Z0-9]{8}[0-9]")
_DIGITS = re.compile(r"[0-9]+")


def _value(c: str) -> int:
    return int(c) if c.isdigit() else ord(c) - ord("A") + 10


def _isin_check(body: str) -> int:
    digits = "".join(str(_value(c)) for c in body)
    total, twice = 0, True
    for ch in reversed(digits):
        d = int(ch)
        if twice:
            d *= 2
            if d > 9:
                d -= 9
        total += d
        twice = not twice
    return (10 - total % 10) % 10


def _cusip_check(body: str) -> int:
    total = 0
    for i, c in enumerate(body):
        v = _value(c) * (2 if i % 2 == 1 else 1)
        total += v // 10 + v % 10
    return (10 - total % 10) % 10


def _sedol_check(body: str) -> int:
    return (10 - sum(_value(c) * w for c, w in zip(body, (1, 3, 1, 7, 3, 9))) % 10) % 10


def identifier_format_problem(scheme: str, value: str) -> Optional[str]:
    """Why a value is not a valid identifier of a standard scheme, or None."""
    if scheme == "ISIN":
        if not _ISIN.fullmatch(value):
            return "is not 2 letters, 9 alphanumerics and a digit"
        return None if _isin_check(value[:11]) == int(value[11]) else "has a wrong check digit"
    if scheme == "CUSIP":
        if not _CUSIP.fullmatch(value):
            return "is not 8 alphanumerics and a digit"
        return None if _cusip_check(value[:8]) == int(value[8]) else "has a wrong check digit"
    if scheme == "SEDOL":
        if not _SEDOL.fullmatch(value):
            return "is not 6 SEDOL characters and a digit"
        return None if _sedol_check(value[:6]) == int(value[6]) else "has a wrong check digit"
    if scheme == "FIGI":
        return None if _FIGI.fullmatch(value) else \
            "is not a FIGI (12 characters, third G, no vowels, digit last)"
    if scheme == "IB_CONID":
        return None if _DIGITS.fullmatch(value) else "is not a number"
    return None


def identifier_violations(r: InstrumentIdentifier) -> list[str]:
    v = []
    if not r.instrument_id.strip():
        v.append("instrumentId is blank")
    if KEY_SEPARATOR in r.instrument_id:
        v.append(f"instrumentId '{r.instrument_id}' contains the key separator '|'")
    if not _NAME.fullmatch(r.scheme):
        v.append(f"scheme '{r.scheme}' is not upper-case letters, digits and underscores "
                 "starting with a letter")
    if not r.value.strip() or r.value != r.value.strip():
        v.append(f"{r.scheme} value '{r.value}' is blank or has surrounding spaces")
    expected = r.instrument_id + KEY_SEPARATOR + r.scheme
    if r.identifier_key != expected:
        v.append(f"identifierKey '{r.identifier_key}' does not match its fields, which give "
                 f"'{expected}'")
    problem = identifier_format_problem(r.scheme, r.value)
    if problem:
        v.append(f"{r.scheme} '{r.value}' {problem}")
    return v


class IdentifierMap:
    """The original's per-pseudonym bijective maps: an instrument's name in each scheme, both ways."""

    def __init__(self, records: Iterable[InstrumentIdentifier] = ()):
        self._value_by_instrument: dict[str, dict[str, str]] = {}
        self._instrument_by_value: dict[str, dict[str, str]] = {}
        for r in records:
            self.accept(r)

    def accept(self, r: InstrumentIdentifier) -> None:
        v = identifier_violations(r)
        if v:
            raise ValueError(f"identifier {r.identifier_key}: " + "; ".join(v))
        forward = self._value_by_instrument.setdefault(r.scheme, {})
        back = self._instrument_by_value.setdefault(r.scheme, {})
        owner = back.get(r.value)
        if owner is not None and owner != r.instrument_id:
            raise ValueError(f"{r.scheme} '{r.value}' already names {owner}, so it cannot also "
                             f"name {r.instrument_id}")
        previous = forward.get(r.instrument_id)
        if previous is not None:
            back.pop(previous, None)
        forward[r.instrument_id] = r.value
        back[r.value] = r.instrument_id

    def value_of(self, scheme: str, instrument_id: str) -> Optional[str]:
        """The instrument's name in the scheme: what to send under."""
        return self._value_by_instrument.get(scheme, {}).get(instrument_id)

    def instrument_of(self, scheme: str, value: str) -> Optional[str]:
        """The instrument a name in the scheme refers to: what a received name means."""
        return self._instrument_by_value.get(scheme, {}).get(value)

    def schemes(self) -> list[str]:
        return sorted(self._value_by_instrument)

    def missing(self, scheme: str, instrument_ids: Iterable[str]) -> list[str]:
        forward = self._value_by_instrument.get(scheme, {})
        return sorted(i for i in instrument_ids if i not in forward)

    def require_complete(self, scheme: str, instrument_ids: Iterable[str]) -> None:
        gap = self.missing(scheme, instrument_ids)
        if gap:
            raise RuntimeError(f"{len(gap)} instrument(s) have no {scheme} identifier: {gap}")


# ----------------------------------------------------------------------------------------------
# Universe membership (schema C)
# ----------------------------------------------------------------------------------------------

class UniverseSets:
    """The current membership of each universe; a snapshot replaces the last only once complete."""

    def __init__(self):
        self._pending: dict[str, tuple[Universe, list[str]]] = {}
        self._header: dict[str, Universe] = {}
        self._current: dict[str, frozenset[str]] = {}

    def accept_universe(self, u: Universe) -> None:
        if u.member_count <= 0:
            raise ValueError(f"universe {u.universe_id} announces {u.member_count} members; "
                             "a snapshot has at least one")
        in_force = self._header.get(u.universe_id)
        if in_force is not None and u.as_of_time <= in_force.as_of_time:
            raise ValueError(f"universe {u.universe_id} snapshot at {u.as_of_time} is not newer "
                             f"than the one in force at {in_force.as_of_time}")
        open_ = self._pending.get(u.universe_id)
        if open_ is not None:
            header, members = open_
            raise RuntimeError(f"universe {u.universe_id} snapshot at {header.as_of_time} is still "
                               f"incomplete ({len(members)} of {header.member_count} members) "
                               "when the next is announced")
        self._pending[u.universe_id] = (u, [])

    def accept_member(self, m: UniverseMember) -> None:
        expected = m.universe_id + KEY_SEPARATOR + m.instrument_id
        if m.member_key != expected:
            raise ValueError(f"memberKey '{m.member_key}' does not match its fields, which give "
                             f"'{expected}'")
        open_ = self._pending.get(m.universe_id)
        if open_ is None or open_[0].as_of_time != m.as_of_time:
            raise RuntimeError(f"member {m.member_key} at {m.as_of_time} belongs to no announced "
                               f"snapshot of {m.universe_id}")
        header, members = open_
        if m.instrument_id in members:
            raise ValueError(f"member {m.member_key} arrived twice")
        members.append(m.instrument_id)
        if len(members) == header.member_count:
            del self._pending[m.universe_id]
            self._header[m.universe_id] = header
            self._current[m.universe_id] = frozenset(members)

    def members(self, universe_id: str) -> frozenset[str]:
        return self._current.get(universe_id, frozenset())

    def contains(self, universe_id: str, instrument_id: str) -> bool:
        return instrument_id in self.members(universe_id)

    def in_force(self, universe_id: str) -> Optional[Universe]:
        return self._header.get(universe_id)

    def universes_of(self, instrument_id: str) -> list[str]:
        """The universes an instrument is in now: the original's Index..Index_4, unbounded."""
        return sorted(u for u, members in self._current.items() if instrument_id in members)

    def universes(self) -> list[str]:
        return sorted(self._current)


# ----------------------------------------------------------------------------------------------
# Trading restrictions (schema D)
# ----------------------------------------------------------------------------------------------

class SideState(str, Enum):
    OPEN = "OPEN"
    REDUCE_ONLY = "REDUCE_ONLY"
    FROZEN = "FROZEN"
    CLOSE = "CLOSE"

    @classmethod
    def parse(cls, field_name: str, value: str) -> "SideState":
        try:
            return cls(value)
        except ValueError:
            raise ValueError(f"{field_name} '{value}' is not OPEN, REDUCE_ONLY, FROZEN or CLOSE") \
                from None


class Permission(int, Enum):
    """What may change on a side, tightest last."""
    INCREASE_OR_REDUCE = 0
    REDUCE = 1
    NONE = 2


@dataclass(frozen=True)
class SideRule:
    permission: Permission
    must_close: bool

    @staticmethod
    def of(s: SideState) -> "SideRule":
        return {SideState.OPEN: SideRule(Permission.INCREASE_OR_REDUCE, False),
                SideState.REDUCE_ONLY: SideRule(Permission.REDUCE, False),
                SideState.FROZEN: SideRule(Permission.NONE, False),
                SideState.CLOSE: SideRule(Permission.REDUCE, True)}[s]

    def and_(self, other: "SideRule") -> "SideRule":
        return SideRule(max(self.permission, other.permission), self.must_close or other.must_close)

    def may_increase(self) -> bool:
        return self.permission == Permission.INCREASE_OR_REDUCE

    def may_reduce(self) -> bool:
        return self.permission != Permission.NONE


_OPEN_RULE = SideRule(Permission.INCREASE_OR_REDUCE, False)


@dataclass(frozen=True)
class Effective:
    long_side: SideRule
    short_side: SideRule

    def is_unrestricted(self) -> bool:
        return self.long_side == _OPEN_RULE and self.short_side == _OPEN_RULE


@dataclass(frozen=True)
class Decision:
    allowed: bool
    reason: Optional[str] = None


def restriction_violations(r: TradingRestriction) -> list[str]:
    v = []
    if not r.scope.strip() or KEY_SEPARATOR in r.scope:
        v.append(f"scope '{r.scope}' is blank or contains '|'")
    if not r.instrument_id.strip():
        v.append("instrumentId is blank")
    expected = r.scope + KEY_SEPARATOR + r.instrument_id
    if r.restriction_key != expected:
        v.append(f"restrictionKey '{r.restriction_key}' does not match its fields, which give "
                 f"'{expected}'")
    for name, value in (("longSide", r.long_side), ("shortSide", r.short_side)):
        try:
            SideState.parse(name, value)
        except ValueError as e:
            v.append(str(e))
    return v


class TradingRestrictions:
    """The restrictions in force, and whether an order may go: firm-wide (ALL) and per strategy."""

    ALL = "ALL"

    def __init__(self):
        self._in_force: dict[str, TradingRestriction] = {}

    def accept(self, r: TradingRestriction) -> None:
        v = restriction_violations(r)
        if v:
            raise ValueError(f"restriction {r.restriction_key}: " + "; ".join(v))
        previous = self._in_force.get(r.restriction_key)
        if previous is not None and r.as_of_time < previous.as_of_time:
            raise ValueError(f"restriction {r.restriction_key} at {r.as_of_time} is older than "
                             f"the one in force at {previous.as_of_time}")
        self._in_force[r.restriction_key] = r

    def record(self, scope: str, instrument_id: str) -> Optional[TradingRestriction]:
        return self._in_force.get(scope + KEY_SEPARATOR + instrument_id)

    def effective(self, strategy_id: str, instrument_id: str) -> Effective:
        long_side, short_side = _OPEN_RULE, _OPEN_RULE
        for scope in (self.ALL, strategy_id):
            r = self._in_force.get(scope + KEY_SEPARATOR + instrument_id)
            if r is None:
                continue
            long_side = long_side.and_(SideRule.of(SideState(r.long_side)))
            short_side = short_side.and_(SideRule.of(SideState(r.short_side)))
        return Effective(long_side, short_side)

    def permits(self, strategy_id: str, instrument_id: str, position: Decimal,
                quantity: Decimal) -> Decision:
        """Whether an order (positive buys) may go from ``position``, judged per side."""
        if quantity == 0:
            return Decision(True)
        e = self.effective(strategy_id, instrument_id)
        after = position + quantity
        zero = Decimal(0)
        long_change = _sign(max(after, zero) - max(position, zero))
        short_change = _sign(max(-after, zero) - max(-position, zero))
        d = _judge("long", long_change, e.long_side, instrument_id)
        if not d.allowed:
            return d
        return _judge("short", short_change, e.short_side, instrument_id)

    def required_to_close(self, strategy_id: str, instrument_id: str,
                          position: Decimal) -> Optional[Decimal]:
        e = self.effective(strategy_id, instrument_id)
        if (position > 0 and e.long_side.must_close) or (position < 0 and e.short_side.must_close):
            return -position
        return None


def _sign(x: Decimal) -> int:
    return (x > 0) - (x < 0)


def _judge(side: str, change: int, rule: SideRule, instrument_id: str) -> Decision:
    if change > 0 and not rule.may_increase():
        why = "it must be closed" if rule.must_close else \
            ("it is frozen" if rule.permission == Permission.NONE else "it is reduce-only")
        return Decision(False, f"the {side} side of {instrument_id} may not increase ({why})")
    if change < 0 and not rule.may_reduce():
        return Decision(False, f"the {side} side of {instrument_id} is frozen"
                        + (", though it must be closed once trading resumes" if rule.must_close else ""))
    return Decision(True)


# ----------------------------------------------------------------------------------------------
# Broker mappings (schema E)
# ----------------------------------------------------------------------------------------------

MAPPING_FIELDS = ("broker_symbol", "routing_exchange", "market_data_type", "trading_class",
                  "long_cutoff_date", "short_cutoff_date")


@dataclass(frozen=True)
class Resolved:
    """What one broker needs for one instrument, with where each field came from."""
    broker: str
    instrument_id: str
    broker_symbol: str
    routing_exchange: Optional[str]
    market_data_type: Optional[str]
    trading_class: Optional[str]
    long_cutoff_date: Optional[date]
    short_cutoff_date: Optional[date]
    source_of: dict = field(default_factory=dict)   # field -> "ROOT" | "INSTRUMENT" | "DEFAULT"


def mapping_violations(m: BrokerMapping) -> list[str]:
    v = []
    if not _NAME.fullmatch(m.broker):
        v.append(f"broker '{m.broker}' is not upper-case letters, digits and underscores "
                 "starting with a letter")
    if m.level not in ("ROOT", "INSTRUMENT"):
        v.append(f"level '{m.level}' is not ROOT or INSTRUMENT")
    if not m.subject.strip() or KEY_SEPARATOR in m.subject:
        v.append(f"subject '{m.subject}' is blank or contains '|'")
    expected = KEY_SEPARATOR.join((m.broker, m.level, m.subject))
    if m.mapping_key != expected:
        v.append(f"mappingKey '{m.mapping_key}' does not match its fields, which give '{expected}'")
    if m.level == "ROOT" and (m.long_cutoff_date or m.short_cutoff_date):
        v.append("cutoff dates belong to one contract, so to an INSTRUMENT record, not a ROOT one")
    values = [getattr(m, f) for f in MAPPING_FIELDS]
    for value in values:
        if isinstance(value, str) and (not value.strip() or value != value.strip()):
            v.append(f"a field is blank or has surrounding spaces: '{value}'")
    if all(value is None for value in values):
        v.append("the record sets no field, so it maps nothing")
    return v


class BrokerMappings:
    """Root records overridden field by field by instrument records; the broker symbol defaults
    to ours (the rootSymbol for a derivative)."""

    def __init__(self, instruments: Iterable[Instrument] = (), require_known_subjects: bool = True):
        self._root_of: dict[str, Optional[str]] = {}
        self._in_force: dict[str, BrokerMapping] = {}
        self._strict = require_known_subjects
        for i in instruments:
            self.add_instrument(i)

    def add_instrument(self, i: Instrument) -> None:
        self._root_of[i.instrument_id] = i.root_symbol

    def accept(self, m: BrokerMapping) -> None:
        v = mapping_violations(m)
        if self._strict and m.level == "INSTRUMENT" and m.subject not in self._root_of:
            v.append(f"instrument '{m.subject}' is not in the master")
        if self._strict and m.level == "ROOT" and m.subject not in self._root_of.values():
            v.append(f"root '{m.subject}' is the rootSymbol of no instrument in the master")
        if v:
            raise ValueError(f"mapping {m.mapping_key}: " + "; ".join(v))
        previous = self._in_force.get(m.mapping_key)
        if previous is not None and m.as_of_time < previous.as_of_time:
            raise ValueError(f"mapping {m.mapping_key} at {m.as_of_time} is older than the one in "
                             f"force at {previous.as_of_time}")
        self._in_force[m.mapping_key] = m

    def resolve(self, broker: str, instrument_id: str) -> Resolved:
        if instrument_id not in self._root_of:
            raise ValueError(f"instrument '{instrument_id}' is not in the master")
        root = self._root_of[instrument_id]
        root_record = self._in_force.get(f"{broker}|ROOT|{root}") if root else None
        own = self._in_force.get(f"{broker}|INSTRUMENT|{instrument_id}")
        values, source = {}, {}
        for f in MAPPING_FIELDS:
            from_own = getattr(own, f) if own else None
            from_root = getattr(root_record, f) if root_record else None
            if from_own is not None:
                values[f], source[f] = from_own, "INSTRUMENT"
            elif from_root is not None:
                values[f], source[f] = from_root, "ROOT"
        if "broker_symbol" not in values:
            values["broker_symbol"], source["broker_symbol"] = root or instrument_id, "DEFAULT"
        return Resolved(broker, instrument_id, values["broker_symbol"],
                        values.get("routing_exchange"), values.get("market_data_type"),
                        values.get("trading_class"), values.get("long_cutoff_date"),
                        values.get("short_cutoff_date"), source)

    def missing(self, broker: str, field_name: str, instrument_ids: Iterable[str]) -> list[str]:
        if field_name not in MAPPING_FIELDS:
            raise ValueError(f"no mapping field '{field_name}'")
        return sorted(i for i in instrument_ids
                      if getattr(self.resolve(broker, i), field_name) is None)

    def require_complete(self, broker: str, field_name: str, instrument_ids: Iterable[str]) -> None:
        gap = self.missing(broker, field_name, instrument_ids)
        if gap:
            raise RuntimeError(f"{len(gap)} instrument(s) have no {field_name} at {broker}: {gap}")


# ----------------------------------------------------------------------------------------------
# The view
# ----------------------------------------------------------------------------------------------

UNIVERSE_RECORD_TYPES = (Instrument, InstrumentIdentifier, Universe, UniverseMember,
                         TradingRestriction, BrokerMapping)


class UniverseView:
    """Everything a client knows about the universe, kept current from a universe gateway."""

    def __init__(self):
        self._instruments: dict[str, Instrument] = {}
        self.identifiers = IdentifierMap()
        self.sets = UniverseSets()
        self.restrictions = TradingRestrictions()
        # Lenient: a client may subscribe to part of the universe (see the Java UniverseView).
        self.brokers = BrokerMappings(require_known_subjects=False)
        self._last_publication_time: Optional[int] = None

    @staticmethod
    def is_universe_record(d) -> bool:
        return isinstance(d, UNIVERSE_RECORD_TYPES)

    def apply(self, d) -> bool:
        """Apply a universe record; False, untouched, for anything else."""
        if isinstance(d, Instrument):
            held = self._instruments.get(d.instrument_id)
            if held is None or d.as_of_time >= held.as_of_time:
                self._instruments[d.instrument_id] = d
                self.brokers.add_instrument(d)
        elif isinstance(d, InstrumentIdentifier):
            self.identifiers.accept(d)
        elif isinstance(d, Universe):
            self.sets.accept_universe(d)
        elif isinstance(d, UniverseMember):
            self.sets.accept_member(d)
        elif isinstance(d, TradingRestriction):
            self.restrictions.accept(d)
        elif isinstance(d, BrokerMapping):
            self.brokers.accept(d)
        else:
            return False
        t = d.publication_time
        if self._last_publication_time is None or t > self._last_publication_time:
            self._last_publication_time = t
        return True

    def instrument(self, instrument_id: str) -> Optional[Instrument]:
        return self._instruments.get(instrument_id)

    @property
    def instruments(self) -> dict[str, Instrument]:
        """Every instrument known, by id, in arrival order (a copy)."""
        return dict(self._instruments)

    def instruments_in(self, universe_id: str) -> list[Instrument]:
        return [self._instruments[i] for i in sorted(self.sets.members(universe_id))
                if i in self._instruments]

    @property
    def last_publication_time(self) -> Optional[int]:
        return self._last_publication_time
