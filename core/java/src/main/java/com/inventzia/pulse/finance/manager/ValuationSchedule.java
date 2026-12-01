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

import java.time.Duration;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * When the valuation points fall: start of day, end of day, and intraday between them (D6).
 *
 * <ul>
 *   <li><b>SOD and EOD</b> once per UTC calendar day, at their configured times. Either may be off.</li>
 *   <li><b>IDY</b> on a grid of the configured interval aligned to UTC midnight (whole hours for an
 *       hour), strictly between SOD and EOD, so it never coincides with either. With SOD off it runs
 *       from midnight; with EOD off, to midnight.</li>
 *   <li>Every calendar day; a trading calendar is deferred.</li>
 * </ul>
 *
 * <p>Times are converted to UTC. SOD must fall before EOD once converted: a day that ends before it
 * starts would leave IDY no window, and a window across midnight is not supported yet.
 */
public final class ValuationSchedule {

    /** Which point a time is. The codes are the {@code positionPoint} the published states carry. */
    public enum Kind {
        SOD, EOD, IDY
    }

    /** One scheduled point. */
    public record Point(long time, Kind kind) {}

    private static final long DAY = Duration.ofDays(1).toMillis();

    private final Long sod;          // millis after UTC midnight, or null when off
    private final Long eod;
    private final Long intraday;     // interval in millis, or null when off

    /**
     * @param sod      start of day, or {@code null} for none
     * @param eod      end of day, or {@code null} for none
     * @param intraday interval between intraday points, or {@code null} for none
     */
    public ValuationSchedule(OffsetTime sod, OffsetTime eod, Duration intraday) {
        this.sod = sod == null ? null : millisAfterMidnightUtc(sod);
        this.eod = eod == null ? null : millisAfterMidnightUtc(eod);
        if (intraday != null && (intraday.isZero() || intraday.isNegative()
                                 || intraday.toMillis() > DAY || DAY % intraday.toMillis() != 0)) {
            throw new IllegalArgumentException("the intraday interval must be positive and divide a "
                    + "day exactly, so the points fall on the same times every day; was " + intraday);
        }
        this.intraday = intraday == null ? null : intraday.toMillis();
        if (this.sod != null && this.eod != null && this.sod >= this.eod) {
            throw new IllegalArgumentException("start of day " + sod + " must fall before end of day "
                    + eod + " in UTC: a valuation day across midnight is not supported");
        }
    }

    /** The schedule a position server's settings describe. */
    public static ValuationSchedule of(PositionServerConfig.Valuation v) {
        return new ValuationSchedule(v.sod(), v.eod(), v.intraday());
    }

    /** Whether any point is scheduled at all. */
    public boolean isEmpty() {
        return sod == null && eod == null && intraday == null;
    }

    /** Every point in {@code [start, end]}, in time order. */
    public List<Point> points(long start, long end) {
        List<Point> out = new ArrayList<>();
        if (end < start || isEmpty()) {
            return out;
        }
        long day = Math.floorDiv(start, DAY) * DAY;
        for (; day <= end; day += DAY) {
            if (sod != null) add(out, day + sod, Kind.SOD, start, end);
            if (intraday != null) {
                long from = sod == null ? 0 : sod;
                long to = eod == null ? DAY : eod;
                for (long t = (from / intraday + 1) * intraday; t < to; t += intraday) {
                    add(out, day + t, Kind.IDY, start, end);
                }
            }
            if (eod != null) add(out, day + eod, Kind.EOD, start, end);
        }
        return out;
    }

    private static void add(List<Point> out, long time, Kind kind, long start, long end) {
        if (time >= start && time <= end) {
            out.add(new Point(time, kind));
        }
    }

    private static long millisAfterMidnightUtc(OffsetTime t) {
        Objects.requireNonNull(t, "time");
        return t.withOffsetSameInstant(ZoneOffset.UTC).toLocalTime().toNanoOfDay() / 1_000_000L;
    }
}
