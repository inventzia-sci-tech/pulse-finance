/*
 * SPDX-License-Identifier: AGPL-3.0-or-later OR LicenseRef-Inventzia-Commercial
 * Copyright (c) 2013-2026 Magrino Bini, Paola Apruzzese, Inventzia Science and Technology Ltd.
 *
 * This file is part of pulse-finance.
 *
 * pulse-finance is dual-licensed:
 *   - Under the GNU Affero General Public License v3.0 or later (see LICENSE-AGPL-3.0).
 *   - Under a commercial license (see LICENSE-COMMERCIAL.txt).
 *     Contact operations@inventzia.com.
 */
package com.inventzia.pulse.finance.universe;

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.reference.TradingRestrictions.SideState;
import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;
import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;
import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * What a universe gateway publishes over a run, and when.
 *
 * <ol>
 *   <li><b>The opening image, at the run's start.</b> For every key, the latest record in force at
 *       the start, its publicationTime set to the start and its asOfTime kept, so a consumer knows
 *       both when it learned of the record and when the record last changed. History superseded
 *       before the start is not published, and a restriction already lifted is simply absent.</li>
 *   <li><b>Changes during the run, at their own time</b>: an instrument issued mid-run, a new
 *       universe snapshot, a halt and its lift. A record after the run's end is not published.</li>
 * </ol>
 *
 * <p>At one instant the order is instruments, identifiers, broker mappings, universes (each header
 * followed by its members), restrictions: what a record refers to always arrives first.
 */
public final class UniverseTimeline {

    private UniverseTimeline() {
    }

    /** A group published together: one record, or a universe header and its members. */
    private record Unit(long at, int rank, int seq, List<Datum> records) {}

    /** Every record to publish over {@code [start, end]}, in publication order, re-stamped. */
    public static List<Datum> of(UniverseData data, long start, long end) {
        if (end < start) throw new IllegalArgumentException("end " + end + " precedes start " + start);
        List<Unit> units = new ArrayList<>();
        int[] seq = {0};

        for (Instrument i : data.instruments()) {
            Long at = when(i.asOfTime(), start, end);
            if (at != null) units.add(new Unit(at, 0, seq[0]++, List.of(i)));
        }
        keyed(units, seq, 1, data.identifiers(), InstrumentIdentifier::identifierKey,
              InstrumentIdentifier::asOfTime, r -> false, start, end);
        keyed(units, seq, 2, data.brokerMappings(), BrokerMapping::mappingKey,
              BrokerMapping::asOfTime, r -> false, start, end);
        snapshots(units, seq, data, start, end);
        keyed(units, seq, 4, data.restrictions(), TradingRestriction::restrictionKey,
              TradingRestriction::asOfTime, UniverseTimeline::isLift, start, end);

        units.sort(Comparator.comparingLong(Unit::at).thenComparingInt(Unit::rank)
                             .thenComparingInt(Unit::seq));
        requireInstrumentsFirst(units);
        List<Datum> out = new ArrayList<>();
        for (Unit u : units) {
            for (Datum d : u.records()) out.add(Republish.at(d, u.at()));
        }
        return out;
    }

    /**
     * Nothing may be published before the instrument it names: a restriction on the Treasury
     * published in April would reach a client that first hears of the Treasury in May. asOfTime is
     * when a record last changed, not when the thing it describes began, so the test is on
     * publication times, which depend on the run's start.
     */
    private static void requireInstrumentsFirst(List<Unit> units) {
        Map<String, Long> published = new LinkedHashMap<>();
        Map<String, Long> rootPublished = new LinkedHashMap<>();
        for (Unit u : units) {
            for (Datum d : u.records()) {
                if (d instanceof Instrument i) {
                    published.merge(i.instrumentId(), u.at(), Math::min);
                    if (i.rootSymbol() != null) rootPublished.merge(i.rootSymbol(), u.at(), Math::min);
                }
            }
        }
        List<String> problems = new ArrayList<>();
        for (Unit u : units) {
            for (Datum d : u.records()) {
                String instrument = null;
                String what = null;
                if (d instanceof InstrumentIdentifier r) {
                    instrument = r.instrumentId(); what = "identifier " + r.identifierKey();
                } else if (d instanceof UniverseMember m) {
                    instrument = m.instrumentId(); what = "membership " + m.memberKey();
                } else if (d instanceof TradingRestriction r) {
                    instrument = r.instrumentId(); what = "restriction " + r.restrictionKey();
                } else if (d instanceof BrokerMapping m) {
                    what = "broker mapping " + m.mappingKey();
                    if ("INSTRUMENT".equals(m.level())) {
                        instrument = m.subject();
                    } else {
                        Long first = rootPublished.get(m.subject());
                        if (first != null && u.at() < first) {
                            problems.add(what + " would be published at " + java.time.Instant.ofEpochMilli(u.at())
                                         + ", before any " + m.subject() + " instrument is ("
                                         + java.time.Instant.ofEpochMilli(first) + ")");
                        }
                        continue;
                    }
                }
                if (instrument == null) continue;
                Long first = published.get(instrument);
                if (first == null) {
                    problems.add(what + " would be published at " + java.time.Instant.ofEpochMilli(u.at())
                                 + ", but " + instrument + " is not published in this run");
                } else if (u.at() < first) {
                    problems.add(what + " would be published at " + java.time.Instant.ofEpochMilli(u.at())
                                 + ", before " + instrument + " is (" + java.time.Instant.ofEpochMilli(first) + ")");
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("the universe cannot be published in order over this run: "
                    + problems.size() + " problem(s):\n  " + String.join("\n  ", problems));
        }
    }

    /** When a record taking effect at {@code asOf} is published: the start, its own time, or never. */
    private static Long when(long asOf, long start, long end) {
        if (asOf <= start) return start;
        return asOf <= end ? asOf : null;
    }

    /** Per key: the latest in force at the start (unless it is a no-op), then each later change. */
    private static <R extends Datum> void keyed(List<Unit> units, int[] seq, int rank, List<R> records,
                                                Function<R, String> key, Function<R, Long> asOf,
                                                Predicate<R> silentInImage, long start, long end) {
        Map<String, List<R>> byKey = new LinkedHashMap<>();
        for (R r : records) byKey.computeIfAbsent(key.apply(r), k -> new ArrayList<>()).add(r);
        for (List<R> history : byKey.values()) {
            history.sort(Comparator.comparingLong(asOf::apply));
            R opening = null;
            for (R r : history) {
                long t = asOf.apply(r);
                if (t <= start) {
                    opening = r;
                } else if (t <= end) {
                    units.add(new Unit(t, rank, seq[0]++, List.of(r)));
                }
            }
            if (opening != null && !silentInImage.test(opening)) {
                units.add(new Unit(start, rank, seq[0]++, List.of(opening)));
            }
        }
    }

    /** Per universe: the latest snapshot at the start, then each later one, members with headers. */
    private static void snapshots(List<Unit> units, int[] seq, UniverseData data, long start, long end) {
        Map<String, List<UniverseMember>> membersOf = new LinkedHashMap<>();
        for (UniverseMember m : data.members()) {
            membersOf.computeIfAbsent(m.universeId() + "@" + m.asOfTime(), k -> new ArrayList<>()).add(m);
        }
        Map<String, List<Universe>> byUniverse = new LinkedHashMap<>();
        for (Universe u : data.universes()) {
            byUniverse.computeIfAbsent(u.universeId(), k -> new ArrayList<>()).add(u);
        }
        for (List<Universe> history : byUniverse.values()) {
            history.sort(Comparator.comparingLong(Universe::asOfTime));
            Universe opening = null;
            for (Universe u : history) {
                if (u.asOfTime() <= start) {
                    opening = u;
                } else if (u.asOfTime() <= end) {
                    units.add(snapshot(u, u.asOfTime(), seq, membersOf));
                }
            }
            if (opening != null) units.add(snapshot(opening, start, seq, membersOf));
        }
    }

    private static Unit snapshot(Universe header, long at, int[] seq, Map<String, List<UniverseMember>> membersOf) {
        List<Datum> records = new ArrayList<>();
        records.add(header);
        records.addAll(membersOf.getOrDefault(header.universeId() + "@" + header.asOfTime(), List.of()));
        return new Unit(at, 3, seq[0]++, records);
    }

    private static boolean isLift(TradingRestriction r) {
        return SideState.OPEN.name().equals(r.longSide()) && SideState.OPEN.name().equals(r.shortSide());
    }
}
