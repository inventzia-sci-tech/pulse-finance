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

import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reads a universe's {@code broker_mappings.csv}: one sparse row per (broker, level, subject).
 *
 * <pre>
 * broker,level,subject,asOfTime,brokerSymbol,routingExchange,marketDataType,tradingClass,longCutoffDate,shortCutoffDate
 * IB,ROOT,CL,2024-01-02T00:00:00Z,,NYMEX,MIDPOINT,,,
 * IB,INSTRUMENT,CL_202409,2024-01-02T00:00:00Z,,,,,2024-08-14,2024-08-19
 * </pre>
 *
 * <p>Checked against the instrument master: a ROOT subject must be some instrument's rootSymbol,
 * an INSTRUMENT subject an instrument, and a cutoff date may not fall after the exchange's last
 * trade date, since a broker cannot let a position be held past expiry. Every problem is reported
 * at once with its line. Records come back in publication order, by time.
 */
public final class BrokerMappingCsv {

    private static final List<String> COLUMNS = List.of("broker", "level", "subject", "asOfTime",
            "brokerSymbol", "routingExchange", "marketDataType", "tradingClass", "longCutoffDate",
            "shortCutoffDate");
    private static final int MAX_REPORTED = 50;

    private BrokerMappingCsv() {
    }

    /** Read and check a file against the instrument master, refusing it whole if wrong. */
    public static List<BrokerMapping> read(Path file, Collection<Instrument> master) {
        Objects.requireNonNull(file, "file");
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8), file.toString(), master);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
    }

    /** As {@link #read}, from text; {@code source} names it in messages. */
    public static List<BrokerMapping> parse(String text, String source, Collection<Instrument> master) {
        Objects.requireNonNull(master, "master");
        List<List<String>> rows = InstrumentCsv.records(text.startsWith("﻿") ? text.substring(1) : text);
        if (rows.isEmpty()) throw new IllegalArgumentException(source + " is empty: it needs a header row");
        if (!rows.get(0).equals(COLUMNS)) {
            throw failure(source, List.of("line 1: the columns must be " + String.join(",", COLUMNS)));
        }
        Map<String, Instrument> byId = new HashMap<>();
        Set<String> roots = new HashSet<>();
        for (Instrument i : master) {
            byId.put(i.instrumentId(), i);
            if (i.rootSymbol() != null) roots.add(i.rootSymbol());
        }

        List<String> problems = new ArrayList<>();
        List<BrokerMapping> out = new ArrayList<>();
        Map<String, Integer> lineOf = new HashMap<>();
        for (int r = 1; r < rows.size(); r++) {
            List<String> c = rows.get(r);
            int line = r + 1;
            if (c.size() == 1 && c.get(0).isEmpty()) continue;
            if (c.size() != COLUMNS.size()) {
                problems.add("line " + line + ": " + c.size() + " cells for " + COLUMNS.size() + " columns");
                continue;
            }
            String broker = c.get(0), level = c.get(1), subject = c.get(2);
            boolean ok = true;
            long asOf = 0;
            try {
                asOf = Instant.parse(c.get(3)).toEpochMilli();
            } catch (DateTimeParseException e) {
                problems.add("line " + line + ": asOfTime '" + c.get(3)
                             + "' is not an ISO 8601 instant such as 2024-01-02T00:00:00Z");
                ok = false;
            }
            LocalDate longCut = date(c.get(8), "longCutoffDate", line, problems);
            LocalDate shortCut = date(c.get(9), "shortCutoffDate", line, problems);
            if ((!c.get(8).isEmpty() && longCut == null) || (!c.get(9).isEmpty() && shortCut == null)) ok = false;
            if (!ok) continue;

            BrokerMapping m = new BrokerMapping(BrokerMappings.key(broker, level, subject), asOf, asOf, broker,
                    level, subject, blankToNull(c.get(4)), blankToNull(c.get(5)), blankToNull(c.get(6)),
                    blankToNull(c.get(7)), longCut, shortCut);
            for (String v : BrokerMappings.violations(m)) problems.add("line " + line + ": " + v);

            if (BrokerMappings.ROOT.equals(level) && !roots.contains(subject)) {
                problems.add("line " + line + ": root '" + subject
                             + "' is the rootSymbol of no instrument in the master");
            }
            if (BrokerMappings.INSTRUMENT.equals(level)) {
                Instrument i = byId.get(subject);
                if (i == null) {
                    problems.add("line " + line + ": instrument '" + subject + "' is not in the master");
                } else {
                    LocalDate last = i.lastTradeDate();
                    for (Object[] cut : new Object[][]{{"longCutoffDate", longCut}, {"shortCutoffDate", shortCut}}) {
                        LocalDate d = (LocalDate) cut[1];
                        if (d == null) continue;
                        if (last == null) {
                            problems.add("line " + line + ": " + cut[0] + " for " + subject
                                         + ", which has no lastTradeDate to be cut off before");
                        } else if (d.isAfter(last)) {
                            problems.add("line " + line + ": " + cut[0] + " " + d + " is after " + subject
                                         + "'s last trade date " + last);
                        }
                    }
                }
            }
            Integer same = lineOf.putIfAbsent(m.mappingKey() + "@" + asOf, line);
            if (same != null) {
                problems.add("line " + line + ": " + m.mappingKey() + " at " + c.get(3)
                             + " is already given on line " + same);
            }
            out.add(m);
        }
        if (!problems.isEmpty()) throw failure(source, problems);
        out.sort(Comparator.comparingLong(BrokerMapping::asOfTime));
        return out;
    }

    private static LocalDate date(String cell, String field, int line, List<String> problems) {
        if (cell.isEmpty()) return null;
        try {
            return LocalDate.parse(cell);
        } catch (DateTimeParseException e) {
            problems.add("line " + line + ": " + field + " '" + cell + "' is not a YYYY-MM-DD date");
            return null;
        }
    }

    private static String blankToNull(String s) {
        return s.isEmpty() ? null : s;
    }

    private static IllegalArgumentException failure(String source, List<String> problems) {
        List<String> shown = problems.size() > MAX_REPORTED ? problems.subList(0, MAX_REPORTED) : problems;
        return new IllegalArgumentException(source + " has " + problems.size() + " problem(s):\n  "
                + String.join("\n  ", shown) + (problems.size() > MAX_REPORTED ? "\n  ..." : ""));
    }
}
