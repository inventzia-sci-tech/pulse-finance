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

import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reads a universe's {@code identifiers.csv}, in wide form: one row per instrument, one column per
 * scheme, which is the shape the original's universe files had (SymbolIB, SymbolHistKibot, ...).
 *
 * <pre>
 * instrumentId,asOfTime,EXCHANGE,IB_CONID,KIBOT,ISIN
 * CL_202409,2024-01-02T00:00:00Z,CLU4,345678901,CLU24,
 * AAPL,2024-01-02T00:00:00Z,AAPL,265598,AAPL,US0378331005
 * </pre>
 *
 * <p>Each non-empty cell becomes one {@link InstrumentIdentifier}; an empty cell means the
 * instrument has no name in that scheme. Every column after the first two is a scheme. Refused,
 * all problems reported at once with line and column: an instrument not in the universe, an
 * instrument on two rows, a value that is malformed for its scheme, and a value that two
 * instruments share within a scheme, which would make the per-scheme map not bijective.
 */
public final class IdentifierCsv {

    private static final String ID = "instrumentId";
    private static final String TIME = "asOfTime";
    private static final int MAX_REPORTED = 50;

    private IdentifierCsv() {
    }

    /** Read and check a file against the universe's instrument ids, refusing it whole if wrong. */
    public static List<InstrumentIdentifier> read(Path file, Set<String> instrumentIds) {
        Objects.requireNonNull(file, "file");
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8), file.toString(), instrumentIds);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
    }

    /** As {@link #read}, from text; {@code source} names it in messages. */
    public static List<InstrumentIdentifier> parse(String text, String source,
                                                   Set<String> instrumentIds) {
        Objects.requireNonNull(instrumentIds, "instrumentIds");
        List<List<String>> rows = InstrumentCsv.records(text.startsWith("﻿") ? text.substring(1) : text);
        List<String> problems = new ArrayList<>();
        if (rows.isEmpty()) throw new IllegalArgumentException(source + " is empty: it needs a header row");

        List<String> header = rows.get(0);
        if (header.size() < 2 || !ID.equals(header.get(0)) || !TIME.equals(header.get(1))) {
            problems.add("line 1: the first two columns must be " + ID + "," + TIME
                         + ", and every column after them is a scheme");
        }
        Set<String> seen = new HashSet<>();
        for (int c = 2; c < header.size(); c++) {
            String scheme = header.get(c);
            if (!seen.add(scheme)) problems.add("line 1: scheme column '" + scheme + "' appears twice");
        }
        if (header.size() == 2) problems.add("line 1: no scheme columns");
        if (!problems.isEmpty()) throw failure(source, problems);

        List<InstrumentIdentifier> out = new ArrayList<>();
        Map<String, Integer> rowOf = new HashMap<>();
        Map<String, Map<String, String>> ownerOf = new HashMap<>();   // scheme -> value -> instrument
        Map<String, Map<String, Integer>> lineOfValue = new HashMap<>();
        for (int r = 1; r < rows.size(); r++) {
            List<String> cells = rows.get(r);
            int line = r + 1;
            if (cells.size() == 1 && cells.get(0).isEmpty()) continue;
            if (cells.size() != header.size()) {
                problems.add("line " + line + ": " + cells.size() + " cells for " + header.size()
                             + " columns");
                continue;
            }
            String id = cells.get(0);
            if (id.isEmpty()) {
                problems.add("line " + line + ": " + ID + " is required");
                continue;
            }
            if (!instrumentIds.contains(id)) {
                problems.add("line " + line + ": instrument '" + id + "' is not in the universe");
            }
            Integer earlier = rowOf.putIfAbsent(id, line);
            if (earlier != null) {
                problems.add("line " + line + ": instrument '" + id + "' already has a row on line "
                             + earlier + "; one row per instrument, one column per scheme");
                continue;
            }
            long asOf;
            try {
                asOf = Instant.parse(cells.get(1)).toEpochMilli();
            } catch (DateTimeParseException e) {
                problems.add("line " + line + ": " + TIME + " '" + cells.get(1)
                             + "' is not an ISO 8601 instant such as 2024-01-02T00:00:00Z");
                continue;
            }
            for (int c = 2; c < header.size(); c++) {
                String value = cells.get(c);
                if (value.isEmpty()) continue;
                String scheme = header.get(c);
                InstrumentIdentifier record;
                try {
                    record = IdentifierRules.of(id, asOf, scheme, value);
                } catch (RuntimeException e) {
                    problems.add("line " + line + " (" + id + ", " + scheme + "): " + e.getMessage());
                    continue;
                }
                for (String v : IdentifierRules.violations(record)) {
                    problems.add("line " + line + " (" + id + "): " + v);
                }
                String other = ownerOf.computeIfAbsent(scheme, s -> new HashMap<>()).putIfAbsent(value, id);
                if (other != null) {
                    problems.add("line " + line + " (" + id + "): " + scheme + " '" + value
                                 + "' already names " + other + " on line "
                                 + lineOfValue.get(scheme).get(value)
                                 + "; within a scheme a value names one instrument");
                } else {
                    lineOfValue.computeIfAbsent(scheme, s -> new HashMap<>()).put(value, line);
                }
                out.add(record);
            }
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
