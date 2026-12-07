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
package com.inventzia.pulse.finance.reference;

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Reads a universe's {@code universes.csv}, in long form, the shape of the original's index
 * constituent files: one row per (universe, snapshot, instrument).
 *
 * <pre>
 * universeId,asOfTime,instrumentId,description
 * SP500,2023-11-01T00:00:00Z,AAPL,S&amp;P 500 constituents
 * SP500,2023-11-01T00:00:00Z,SPY,
 * TRADED,2024-01-02T00:00:00Z,CL_202409,
 * </pre>
 *
 * <p>Rows of one snapshot need not be adjacent. The {@link Universe} headers, with their member
 * counts, are derived from the rows. The optional {@code description} column describes the
 * snapshot: it may be given on any of its rows, and where given more than once must agree.
 *
 * <p>Refused, every problem reported at once with its line: an instrument not in the master, a
 * malformed universe name, an instrument listed twice in one snapshot, and descriptions of one
 * snapshot that disagree.
 *
 * <p>{@link #publicationOrder} gives the records in the order a gateway publishes them: by time,
 * and within a snapshot its header first, so a consumer always knows how many members to expect.
 */
public final class UniverseCsv {

    /** The separator between universeId and instrumentId in a member's routing key. */
    public static final String KEY_SEPARATOR = "|";

    private static final Pattern NAME = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final List<String> REQUIRED = List.of("universeId", "asOfTime", "instrumentId");
    private static final String DESCRIPTION = "description";
    private static final int MAX_REPORTED = 50;

    /** What a file holds: the snapshot headers and their members. */
    public record Contents(List<Universe> universes, List<UniverseMember> members) {

        public Contents {
            universes = List.copyOf(universes);
            members = List.copyOf(members);
        }

        /** Every record, ordered by time, each snapshot's header before its members. */
        public List<Datum> publicationOrder() {
            Map<String, List<UniverseMember>> bySnapshot = new HashMap<>();
            for (UniverseMember m : members) {
                bySnapshot.computeIfAbsent(snapshot(m.universeId(), m.asOfTime()),
                                           k -> new ArrayList<>()).add(m);
            }
            List<Universe> headers = new ArrayList<>(universes);
            headers.sort(java.util.Comparator.comparingLong(Universe::asOfTime)
                                             .thenComparing(Universe::universeId));
            List<Datum> out = new ArrayList<>();
            for (Universe u : headers) {
                out.add(u);
                out.addAll(bySnapshot.getOrDefault(snapshot(u.universeId(), u.asOfTime()), List.of()));
            }
            return out;
        }
    }

    private UniverseCsv() {
    }

    /** The routing key of a membership: {@code SP500|AAPL}. */
    public static String memberKey(String universeId, String instrumentId) {
        return Objects.requireNonNull(universeId, "universeId") + KEY_SEPARATOR
               + Objects.requireNonNull(instrumentId, "instrumentId");
    }

    /** A membership with its key derived from its components. */
    public static UniverseMember member(String universeId, long asOfTime, String instrumentId) {
        return new UniverseMember(memberKey(universeId, instrumentId), asOfTime, asOfTime, universeId,
                                  instrumentId);
    }

    /** Read and check a file against the instrument master, refusing it whole if wrong. */
    public static Contents read(Path file, Set<String> instrumentIds) {
        Objects.requireNonNull(file, "file");
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8), file.toString(), instrumentIds);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
    }

    /** As {@link #read}, from text; {@code source} names it in messages. */
    public static Contents parse(String text, String source, Set<String> instrumentIds) {
        Objects.requireNonNull(instrumentIds, "instrumentIds");
        List<List<String>> rows = InstrumentCsv.records(text.startsWith("﻿") ? text.substring(1) : text);
        List<String> problems = new ArrayList<>();
        if (rows.isEmpty()) throw new IllegalArgumentException(source + " is empty: it needs a header row");

        List<String> header = rows.get(0);
        boolean described = header.size() == 4 && DESCRIPTION.equals(header.get(3));
        if (!header.subList(0, Math.min(3, header.size())).equals(REQUIRED)
                || (header.size() != 3 && !described)) {
            throw failure(source, List.of("line 1: the columns must be universeId,asOfTime,instrumentId"
                                          + " and optionally description"));
        }

        // snapshot -> (instrumentId -> line), in first-seen order of instruments
        Map<String, Map<String, Integer>> members = new TreeMap<>();
        Map<String, String> descriptionOf = new HashMap<>();
        Map<String, Integer> descriptionLine = new HashMap<>();
        Map<String, Long> timeOf = new HashMap<>();
        Map<String, String> nameOf = new HashMap<>();
        for (int r = 1; r < rows.size(); r++) {
            List<String> cells = rows.get(r);
            int line = r + 1;
            if (cells.size() == 1 && cells.get(0).isEmpty()) continue;
            if (cells.size() != header.size()) {
                problems.add("line " + line + ": " + cells.size() + " cells for " + header.size() + " columns");
                continue;
            }
            String universe = cells.get(0);
            String instrument = cells.get(2);
            boolean ok = true;
            if (!NAME.matcher(universe).matches()) {
                problems.add("line " + line + ": universeId '" + universe + "' is not upper-case "
                             + "letters, digits and underscores starting with a letter");
                ok = false;
            }
            if (instrument.isEmpty()) {
                problems.add("line " + line + ": instrumentId is required");
                ok = false;
            } else if (!instrumentIds.contains(instrument)) {
                problems.add("line " + line + ": instrument '" + instrument + "' is not in the master");
                ok = false;
            }
            long asOf;
            try {
                asOf = Instant.parse(cells.get(1)).toEpochMilli();
            } catch (DateTimeParseException e) {
                problems.add("line " + line + ": asOfTime '" + cells.get(1)
                             + "' is not an ISO 8601 instant such as 2024-01-02T00:00:00Z");
                continue;
            }
            if (!ok) continue;
            String snapshot = snapshot(universe, asOf);
            timeOf.put(snapshot, asOf);
            nameOf.put(snapshot, universe);
            Integer earlier = members.computeIfAbsent(snapshot, s -> new java.util.LinkedHashMap<>())
                                     .putIfAbsent(instrument, line);
            if (earlier != null) {
                problems.add("line " + line + ": " + instrument + " is already in " + universe + " at "
                             + cells.get(1) + " on line " + earlier);
            }
            if (described && !cells.get(3).isEmpty()) {
                String given = descriptionOf.putIfAbsent(snapshot, cells.get(3));
                if (given == null) {
                    descriptionLine.put(snapshot, line);
                } else if (!given.equals(cells.get(3))) {
                    problems.add("line " + line + ": description of " + universe + " at " + cells.get(1)
                                 + " disagrees with line " + descriptionLine.get(snapshot));
                }
            }
        }
        if (!problems.isEmpty()) throw failure(source, problems);

        List<Universe> universes = new ArrayList<>();
        List<UniverseMember> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Integer>> e : members.entrySet()) {
            String universe = nameOf.get(e.getKey());
            long asOf = timeOf.get(e.getKey());
            universes.add(new Universe(universe, asOf, asOf, e.getValue().size(), descriptionOf.get(e.getKey())));
            for (String instrument : e.getValue().keySet()) out.add(member(universe, asOf, instrument));
        }
        return new Contents(universes, out);
    }

    static String snapshot(String universeId, long asOfTime) {
        return universeId + KEY_SEPARATOR + asOfTime;
    }

    private static IllegalArgumentException failure(String source, List<String> problems) {
        List<String> shown = problems.size() > MAX_REPORTED ? problems.subList(0, MAX_REPORTED) : problems;
        return new IllegalArgumentException(source + " has " + problems.size() + " problem(s):\n  "
                + String.join("\n  ", shown) + (problems.size() > MAX_REPORTED ? "\n  ..." : ""));
    }
}
