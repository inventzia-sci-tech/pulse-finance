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

import com.inventzia.pulse.finance.reference.TradingRestrictions.SideState;
import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reads a universe's {@code restrictions.csv}: one row per restriction that is not the default,
 * as the original listed only the names with non-default tradeability.
 *
 * <pre>
 * scope,instrumentId,asOfTime,longSide,shortSide,reason
 * ALL,VOD,2024-01-02T00:00:00Z,OPEN,REDUCE_ONLY,HTB: no new shorts
 * ALL,4043,2024-03-01T05:00:00Z,FROZEN,FROZEN,HALT
 * ALL,4043,2024-03-01T06:30:00Z,OPEN,OPEN,halt lifted
 * </pre>
 *
 * <p>A row of OPEN on both sides is a lift, so it must follow an earlier row for the same scope
 * and instrument: on its own it says nothing. Refused, every problem at once with its line: an
 * instrument not in the master, an unknown side state, two rows for one scope and instrument at
 * the same time, and a lift with nothing to lift. Records come back in publication order, by time.
 */
public final class RestrictionCsv {

    private static final List<String> COLUMNS =
            List.of("scope", "instrumentId", "asOfTime", "longSide", "shortSide", "reason");
    private static final int MAX_REPORTED = 50;

    private RestrictionCsv() {
    }

    /** Read and check a file against the instrument master, refusing it whole if wrong. */
    public static List<TradingRestriction> read(Path file, Set<String> instrumentIds) {
        Objects.requireNonNull(file, "file");
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8), file.toString(), instrumentIds);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
    }

    /** As {@link #read}, from text; {@code source} names it in messages. */
    public static List<TradingRestriction> parse(String text, String source, Set<String> instrumentIds) {
        Objects.requireNonNull(instrumentIds, "instrumentIds");
        List<List<String>> rows = InstrumentCsv.records(text.startsWith("﻿") ? text.substring(1) : text);
        if (rows.isEmpty()) throw new IllegalArgumentException(source + " is empty: it needs a header row");
        if (!rows.get(0).equals(COLUMNS)) {
            throw failure(source, List.of("line 1: the columns must be " + String.join(",", COLUMNS)));
        }

        List<String> problems = new ArrayList<>();
        List<TradingRestriction> out = new ArrayList<>();
        Map<String, Integer> lineOf = new HashMap<>();         // key|time -> line
        for (int r = 1; r < rows.size(); r++) {
            List<String> cells = rows.get(r);
            int line = r + 1;
            if (cells.size() == 1 && cells.get(0).isEmpty()) continue;
            if (cells.size() != COLUMNS.size()) {
                problems.add("line " + line + ": " + cells.size() + " cells for " + COLUMNS.size() + " columns");
                continue;
            }
            String scope = cells.get(0);
            String instrument = cells.get(1);
            boolean ok = true;
            if (!instrumentIds.contains(instrument)) {
                problems.add("line " + line + ": instrument '" + instrument + "' is not in the master");
                ok = false;
            }
            long asOf = 0;
            try {
                asOf = Instant.parse(cells.get(2)).toEpochMilli();
            } catch (DateTimeParseException e) {
                problems.add("line " + line + ": asOfTime '" + cells.get(2)
                             + "' is not an ISO 8601 instant such as 2024-01-02T00:00:00Z");
                ok = false;
            }
            SideState longSide = null;
            SideState shortSide = null;
            try {
                longSide = SideState.parse("longSide", cells.get(3));
            } catch (IllegalArgumentException e) {
                problems.add("line " + line + ": " + e.getMessage());
                ok = false;
            }
            try {
                shortSide = SideState.parse("shortSide", cells.get(4));
            } catch (IllegalArgumentException e) {
                problems.add("line " + line + ": " + e.getMessage());
                ok = false;
            }
            if (!ok) continue;
            TradingRestriction record = TradingRestrictions.of(scope, instrument, asOf, longSide, shortSide,
                                                               cells.get(5).isEmpty() ? null : cells.get(5));
            for (String v : TradingRestrictions.violations(record)) {
                problems.add("line " + line + ": " + v);
            }
            Integer same = lineOf.putIfAbsent(record.restrictionKey() + "@" + asOf, line);
            if (same != null) {
                problems.add("line " + line + ": " + record.restrictionKey() + " at " + cells.get(2)
                             + " is already given on line " + same);
            }
            out.add(record);
        }

        out.sort(Comparator.comparingLong(TradingRestriction::asOfTime));
        Set<String> restricted = new java.util.HashSet<>();
        for (TradingRestriction r : out) {
            boolean lift = r.longSide().equals("OPEN") && r.shortSide().equals("OPEN");
            if (lift && !restricted.contains(r.restrictionKey())) {
                problems.add(r.restrictionKey() + " at " + Instant.ofEpochMilli(r.asOfTime())
                             + ": OPEN on both sides lifts nothing, since no earlier row restricts it; "
                             + "the file lists only restrictions and their lifts");
            }
            if (lift) restricted.remove(r.restrictionKey());
            else restricted.add(r.restrictionKey());
        }
        if (!problems.isEmpty()) throw failure(source, problems);
        return out;
    }

    private static IllegalArgumentException failure(String source, List<String> problems) {
        List<String> shown = problems.size() > MAX_REPORTED ? problems.subList(0, MAX_REPORTED) : problems;
        return new IllegalArgumentException(source + " has " + problems.size() + " problem(s):\n  "
                + String.join("\n  ", shown) + (problems.size() > MAX_REPORTED ? "\n  ..." : ""));
    }
}
