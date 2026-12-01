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

import com.inventzia.pulse.beacon.core.config.RunConfig;
import com.inventzia.pulse.finance.manager.PositionManagerActor.FailurePolicy;

import java.time.Duration;
import java.time.OffsetTime;
import java.util.Objects;

/**
 * The position server's section of the run configuration, kind {@value #KIND}.
 *
 * <pre>
 * components:
 *   PositionManager:
 *     kind: finance.position-server
 *     valuation: { sod: "10:00Z", eod: "22:00Z", intraday: PT1H, onEveryQuote: false }
 *     failure: HALT
 *     store: { durability: PER_EVENT, checkpointEvery: 0, checkpointAtEod: true, resumeFrom: null }
 * </pre>
 *
 * <p>Every value has a default here, the file overrides what it names, and the resolved record is
 * saved with the run. See {@code docs/spec-accounting-decisions.md} D6 for the valuation policy and D4e
 * for the store, and pulse-beacon's {@code docs/pulse-run-config.md} for the file.
 */
public record PositionServerConfig(Valuation valuation, FailurePolicy failure, Store store) {

    /** The {@code kind} a section must declare to configure a position server. */
    public static final String KIND = "finance.position-server";

    public PositionServerConfig {
        Objects.requireNonNull(valuation, "valuation");
        Objects.requireNonNull(failure, "failure");
        Objects.requireNonNull(store, "store");
    }

    /**
     * When every position is valued at one common time (D6).
     *
     * @param sod          start of day, or {@code null} for none
     * @param eod          end of day, or {@code null} for none
     * @param intraday     interval between intraday points from SOD to EOD, or {@code null} for none
     * @param onEveryQuote also publish a state per holder on every accepted quote ({@code ID_MARK});
     *                     off by default, because on a live feed it floods the bus and the CSV
     */
    public record Valuation(OffsetTime sod, OffsetTime eod, Duration intraday, boolean onEveryQuote) {
        public Valuation {
            new ValuationSchedule(sod, eod, intraday);     // refuses what the schedule cannot run
        }
    }

    /**
     * How the books are persisted (D4e).
     *
     * @param durability      when the journal is forced to disk
     * @param checkpointEvery also checkpoint every this many bookings; 0 for start, end and EOD only
     * @param checkpointAtEod checkpoint at every end-of-day point, so each day is a resume point
     * @param resumeFrom      the previous run folder to resume from, or {@code null} to start empty
     */
    public record Store(ManagerStore.Durability durability, int checkpointEvery,
                        boolean checkpointAtEod, String resumeFrom) {
        public Store {
            Objects.requireNonNull(durability, "durability");
            if (checkpointEvery < 0) {
                throw new IllegalArgumentException("checkpointEvery must be >= 0, was "
                        + checkpointEvery);
            }
        }
    }

    /** SOD 10:00 UTC, EOD 22:00 UTC, hourly between; HALT; per-event durability, EOD checkpoints. */
    public static PositionServerConfig defaults() {
        return new PositionServerConfig(
                new Valuation(OffsetTime.parse("10:00Z"), OffsetTime.parse("22:00Z"),
                              Duration.ofHours(1), false),
                FailurePolicy.HALT,
                new Store(ManagerStore.Durability.PER_EVENT, 0, true, null));
    }

    /** The section configuring the position server registered as {@code name}, over the defaults. */
    public static PositionServerConfig from(RunConfig config, String name) {
        return config.component(name, KIND, defaults());
    }
}
