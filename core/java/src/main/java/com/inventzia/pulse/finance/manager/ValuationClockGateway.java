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

import com.inventzia.pulse.beacon.core.AbstractGateway;
import com.inventzia.pulse.beacon.core.Gateway;
import com.inventzia.pulse.beacon.core.GatewayStatus;
import com.inventzia.pulse.beacon.core.OperatingMode;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Emits the valuation points of a {@link ValuationSchedule} as pulse-data {@link HeartBeat}s, keyed
 * {@code SOD}, {@code EOD} or {@code IDY}, so the position manager can stay clockless (D6).
 *
 * <p>A clock-driving source, like beacon's {@code HeartBeatGateway}: in compressed time each point is
 * a dispatched event at its own time; in real time the gateway waits for it. A point already in the
 * past when a real-time run starts is emitted at once rather than skipped, as the heartbeat does; what
 * passed while nothing was running at all is not caught up (D6 rule 5), because this run's window
 * starts after it.
 *
 * <p><b>Register it after the quote feeds.</b> Among sources of equal priority the engine dispatches
 * equal times in registration order, so a quote stamped exactly at a point's time is then applied
 * before the point values it (D6 rule 6).
 */
public final class ValuationClockGateway extends AbstractGateway {

    /** The keys this gateway publishes on, for registering it as a publisher. */
    public static final List<String> KEYS =
            Arrays.stream(ValuationSchedule.Kind.values()).map(Enum::name).toList();

    private final Topic<HeartBeat> topic;
    private final ValuationSchedule schedule;

    public ValuationClockGateway(String name, Topic<HeartBeat> topic, ValuationSchedule schedule,
                                 long startTime, long endTime) {
        super(name, startTime, endTime);
        this.topic = Objects.requireNonNull(topic, "topic");
        this.schedule = Objects.requireNonNull(schedule, "schedule");
        setDriveClock(true);
    }

    @Override
    public void run() {
        initialize();
        connect();
        setStatus(GatewayStatus.STARTED);
        boolean realTime = operatingMode() == OperatingMode.REAL_TIME;
        try {
            for (ValuationSchedule.Point p : schedule.points(startTime(), endTime())) {
                if (!connected()) break;
                if (realTime) {
                    long wait = p.time() - System.currentTimeMillis();
                    if (wait > 0) Thread.sleep(wait);
                    if (!connected()) break;
                }
                String key = p.kind().name();
                Gateway downstream = subscriberForKey(topic, key);
                if (downstream != null) {
                    downstream.onEvent(topic, new HeartBeat(key, p.time()));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        disconnect();
        setStatus(GatewayStatus.STOPPED);
    }

    @Override
    public <P extends Datum> void publish(Topic<P> topic, P payload) {
        throw new UnsupportedOperationException(name() + ": the valuation clock only produces");
    }

    @Override
    public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
        throw new UnsupportedOperationException(name() + ": the valuation clock only produces");
    }
}
