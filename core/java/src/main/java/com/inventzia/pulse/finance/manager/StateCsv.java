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
package com.inventzia.pulse.finance.manager;

import com.inventzia.pulse.finance.schemas.PositionState;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Every published {@link PositionState} of a run, one row each, for analysis in other programs.
 *
 * <p>The analysis trail, not a recovery record: nothing reads it back. The successor of the original
 * manager's per-strategy state CSV, which appended one {@code PositionState} row per update.
 *
 * <ul>
 *   <li><b>Columns are the schema's fields, in schema order</b>, read from the record itself, so
 *       the header cannot drift from the datum it describes.</li>
 *   <li><b>Decimals are exact as published</b>: {@link BigDecimal#toPlainString()}, never scientific
 *       notation, never through a double.</li>
 *   <li><b>Absent is empty, not zero</b>: an unvalued state has no mark, and an empty cell is how a
 *       spreadsheet or pandas says so.</li>
 *   <li><b>RFC 4180 quoting</b>: a field holding a comma, quote or line break is quoted, with quotes
 *       doubled. The original's positional CSV broke on commas, which this is the fix for.</li>
 * </ul>
 *
 * <p>Each row is flushed to the operating system as it is written, so a viewer or a tail can follow
 * a live run. It is not forced to disk: losing the last rows of an analysis trail to a host failure
 * loses nothing that the journal and checkpoint do not hold.
 */
final class StateCsv implements AutoCloseable {

    private static final RecordComponent[] COLUMNS = PositionState.class.getRecordComponents();

    private final Path path;
    private final BufferedWriter out;
    private long rows;

    /** Create the file with its header. It must not already exist: a run folder is one run's. */
    StateCsv(Path path) {
        this.path = Objects.requireNonNull(path, "path");
        try {
            this.out = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                                               StandardOpenOption.CREATE_NEW,
                                               StandardOpenOption.WRITE);
            writeRow(header());
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create " + path, e);
        }
    }

    /** The header, in column order. */
    static List<String> header() {
        List<String> names = new ArrayList<>(COLUMNS.length);
        for (RecordComponent c : COLUMNS) {
            names.add(c.getName());
        }
        return names;
    }

    void append(PositionState state) {
        Objects.requireNonNull(state, "state");
        List<String> cells = new ArrayList<>(COLUMNS.length);
        for (RecordComponent c : COLUMNS) {
            cells.add(format(value(c, state)));
        }
        try {
            writeRow(cells);
            rows++;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot append to " + path, e);
        }
    }

    /** Rows written, the header excluded. */
    long rows() {
        return rows;
    }

    Path path() {
        return path;
    }

    @Override
    public void close() {
        try {
            out.close();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot close " + path, e);
        }
    }

    // ------------------------------------------------------------------

    private void writeRow(List<String> cells) throws IOException {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) out.write(',');
            out.write(quote(cells.get(i)));
        }
        out.write("\r\n");               // RFC 4180's record separator
        out.flush();
    }

    private static Object value(RecordComponent c, PositionState state) {
        try {
            return c.getAccessor().invoke(state);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot read " + c.getName() + " of a PositionState", e);
        }
    }

    static String format(Object value) {
        if (value == null) return "";
        if (value instanceof BigDecimal d) return d.toPlainString();
        return value.toString();
    }

    static String quote(String cell) {
        if (cell.indexOf(',') < 0 && cell.indexOf('"') < 0
                && cell.indexOf('\n') < 0 && cell.indexOf('\r') < 0) {
            return cell;
        }
        return '"' + cell.replace("\"", "\"\"") + '"';
    }
}
