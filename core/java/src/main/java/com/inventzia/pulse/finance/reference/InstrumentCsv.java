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

import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads a universe's {@code instruments.csv}: one row per {@link Instrument}, one column per field,
 * named as the field.
 *
 * <p>Strict, because a spreadsheet saving a file is the usual way a universe is damaged: a leading
 * zero dropped, {@code 1E5} written for 100000, a month turned into a date. So every cell is read as
 * text and parsed by its field's own type, and anything that does not parse exactly is refused:
 *
 * <ul>
 *   <li>the header names only fields of {@link Instrument}, each once, and includes every required
 *       one; columns may come in any order and optional ones may be left out;</li>
 *   <li>decimals and integers are plain digits, never exponent or grouping separators;</li>
 *   <li>{@code asOfTime} is an ISO 8601 instant ({@code 2024-01-02T00:00:00Z}); dates are
 *       {@code YYYY-MM-DD}; booleans are {@code true} or {@code false};</li>
 *   <li>an empty cell is absent, which a required field may not be;</li>
 *   <li>every row is checked by {@link InstrumentRules}, and the file as a whole for unique ids and
 *       for each {@code underlyingId} naming an instrument in it.</li>
 * </ul>
 *
 * <p>Every problem is reported, with its line and field, so a file is fixed in one pass. RFC 4180
 * quoting; UTF-8.
 */
public final class InstrumentCsv {

    private static final RecordComponent[] FIELDS = Instrument.class.getRecordComponents();
    private static final Map<String, RecordComponent> BY_NAME = new LinkedHashMap<>();
    static {
        for (RecordComponent c : FIELDS) BY_NAME.put(c.getName(), c);
    }

    private static final Pattern DECIMAL = Pattern.compile("-?\\d+(\\.\\d+)?");
    private static final Pattern INTEGER = Pattern.compile("-?\\d+");
    private static final int MAX_REPORTED = 50;

    private InstrumentCsv() {
    }

    /** The field a file never carries: the gateway stamps it when it publishes. */
    static final String PUBLICATION_TIME = "publicationTime";

    /** The fields a file must have a column for: the schema's required ones but publicationTime. */
    public static Set<String> requiredColumns() {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (RecordComponent c : FIELDS) {
            if (!nullable(c) && !c.getName().equals(PUBLICATION_TIME)) out.add(c.getName());
        }
        return out;
    }

    /** Read and check a file, refusing it whole if any row is wrong. */
    public static List<Instrument> read(Path file) {
        Objects.requireNonNull(file, "file");
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
        return parse(text, file.toString());
    }

    /** As {@link #read}, from text; {@code source} names it in messages. */
    public static List<Instrument> parse(String text, String source) {
        List<List<String>> rows = records(text.startsWith("﻿") ? text.substring(1) : text);
        List<String> problems = new ArrayList<>();
        if (rows.isEmpty()) {
            throw new IllegalArgumentException(source + " is empty: it needs a header row");
        }
        List<String> header = rows.get(0);
        Set<String> seen = new HashSet<>();
        for (String column : header) {
            if (column.equals(PUBLICATION_TIME)) {
                problems.add("line 1: column 'publicationTime' is not a file column; it is set when "
                             + "the record is published, and asOfTime says when it last changed");
            } else if (!BY_NAME.containsKey(column)) {
                problems.add("line 1: unknown column '" + column + "'; columns are Instrument "
                             + "fields, named exactly as the schema names them");
            } else if (!seen.add(column)) {
                problems.add("line 1: column '" + column + "' appears twice");
            }
        }
        for (String required : requiredColumns()) {
            if (!header.contains(required)) {
                problems.add("line 1: required column '" + required + "' is missing");
            }
        }
        if (!problems.isEmpty()) {
            throw failure(source, problems);
        }

        List<Instrument> out = new ArrayList<>();
        Map<String, Integer> lineOf = new HashMap<>();
        for (int r = 1; r < rows.size(); r++) {
            List<String> cells = rows.get(r);
            int line = r + 1;
            if (cells.size() == 1 && cells.get(0).isEmpty()) continue;       // a blank line
            if (cells.size() != header.size()) {
                problems.add("line " + line + ": " + cells.size() + " cells for " + header.size()
                             + " columns");
                continue;
            }
            Map<String, String> byColumn = new HashMap<>();
            for (int c = 0; c < header.size(); c++) byColumn.put(header.get(c), cells.get(c));
            Instrument i = build(byColumn, line, problems);
            if (i == null) continue;
            for (String v : InstrumentRules.violations(i)) {
                problems.add("line " + line + " (" + i.instrumentId() + "): " + v);
            }
            Integer earlier = lineOf.putIfAbsent(i.instrumentId(), line);
            if (earlier != null) {
                problems.add("line " + line + ": instrumentId '" + i.instrumentId()
                             + "' already defined on line " + earlier);
            }
            out.add(i);
        }
        for (Instrument i : out) {
            if (i.underlyingId() != null && !lineOf.containsKey(i.underlyingId())) {
                problems.add("line " + lineOf.get(i.instrumentId()) + " (" + i.instrumentId()
                             + "): underlyingId '" + i.underlyingId() + "' is not an instrument "
                             + "in this universe");
            }
        }
        if (!problems.isEmpty()) {
            throw failure(source, problems);
        }
        return out;
    }

    // ------------------------------------------------------------------

    private static Instrument build(Map<String, String> cells, int line, List<String> problems) {
        Object[] args = new Object[FIELDS.length];
        Class<?>[] types = new Class<?>[FIELDS.length];
        boolean ok = true;
        int publication = -1;
        for (int f = 0; f < FIELDS.length; f++) {
            RecordComponent c = FIELDS[f];
            types[f] = c.getType();
            if (c.getName().equals(PUBLICATION_TIME)) {
                publication = f;                 // stamped from asOfTime below
                continue;
            }
            String cell = cells.get(c.getName());
            if (cell == null || cell.isEmpty()) {
                if (!nullable(c)) {
                    problems.add("line " + line + ": " + c.getName() + " is required");
                    ok = false;
                }
                continue;
            }
            try {
                args[f] = parse(c, cell);
            } catch (IllegalArgumentException | DateTimeParseException e) {
                problems.add("line " + line + ": " + c.getName() + " '" + cell + "' " + e.getMessage());
                ok = false;
            }
        }
        if (!ok) return null;
        int asOf = java.util.Arrays.asList(FIELDS).indexOf(BY_NAME.get("asOfTime"));
        args[publication] = args[asOf];          // until a gateway publishes it
        try {
            Constructor<Instrument> ctor = Instrument.class.getDeclaredConstructor(types);
            return ctor.newInstance(args);
        } catch (InvocationTargetException e) {
            problems.add("line " + line + ": " + e.getCause().getMessage());
            return null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot construct an Instrument", e);
        }
    }

    private static Object parse(RecordComponent c, String cell) {
        Class<?> t = c.getType();
        if (t == String.class) return cell;
        if (t == BigDecimal.class) {
            if (!DECIMAL.matcher(cell).matches()) {
                throw new IllegalArgumentException("is not a plain decimal (no exponent, no "
                                                   + "grouping separators)");
            }
            return new BigDecimal(cell);
        }
        if (t == long.class || t == Long.class) {
            if (c.getName().equals("asOfTime")) {
                return Instant.parse(cell).toEpochMilli();
            }
            if (!INTEGER.matcher(cell).matches()) throw new IllegalArgumentException("is not an integer");
            return Long.parseLong(cell);
        }
        if (t == int.class || t == Integer.class) {
            if (!INTEGER.matcher(cell).matches()) throw new IllegalArgumentException("is not an integer");
            return Integer.parseInt(cell);
        }
        if (t == boolean.class || t == Boolean.class) {
            String b = cell.toLowerCase(Locale.ROOT);
            if (!b.equals("true") && !b.equals("false")) {
                throw new IllegalArgumentException("is not true or false");
            }
            return Boolean.parseBoolean(b);
        }
        if (t == LocalDate.class) {
            return LocalDate.parse(cell);
        }
        throw new IllegalStateException("no CSV parsing for " + t);
    }

    private static boolean nullable(RecordComponent c) {
        if (c.getType().isPrimitive()) return false;
        for (Annotation a : c.getAnnotatedType().getAnnotations()) {
            if (a.annotationType().getSimpleName().equals("Nullable")) return true;
        }
        for (Annotation a : c.getAnnotations()) {
            if (a.annotationType().getSimpleName().equals("Nullable")) return true;
        }
        return false;
    }

    /** RFC 4180 records: quoted fields may hold commas, quotes (doubled) and line breaks. */
    static List<List<String>> records(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < n && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(ch);
                }
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (ch == '\r' || ch == '\n') {
                if (ch == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') i++;
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else {
                cell.append(ch);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }

    private static IllegalArgumentException failure(String source, List<String> problems) {
        List<String> shown = problems.size() > MAX_REPORTED
                ? problems.subList(0, MAX_REPORTED) : problems;
        return new IllegalArgumentException(source + " has " + problems.size() + " problem(s):\n  "
                + String.join("\n  ", shown)
                + (problems.size() > MAX_REPORTED ? "\n  ..." : ""));
    }
}
