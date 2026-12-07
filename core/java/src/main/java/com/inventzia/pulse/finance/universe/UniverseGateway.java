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

import com.inventzia.pulse.beacon.core.config.RunConfig;
import com.inventzia.pulse.beacon.core.AbstractEngine;
import com.inventzia.pulse.beacon.core.AbstractGateway;
import com.inventzia.pulse.beacon.core.Gateway;
import com.inventzia.pulse.beacon.core.GatewayStatus;
import com.inventzia.pulse.beacon.core.OperatingMode;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.data.datum.Datum;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Publishes a universe into a run: the instruments, their identifiers and broker mappings, the
 * universe snapshots and the trading restrictions, from the files a run configuration names.
 *
 * <p>Everything in force at the run's start goes out at the start, dated to it; changes dated
 * during the run go out at their own time (see {@link UniverseTimeline}). Every file is loaded and
 * checked at construction, so a broken universe fails before the run begins rather than part-way
 * through it. Register it with {@link #registerWith}, which makes it high priority: reference data
 * at an instant reaches actors before a fill or a quote at the same instant.
 *
 * <p>An actor receives the universe by subscribing to {@link #subscriptions()}: every topic and
 * every key. Any number of actors may; a {@code UniverseActor} keeps it all in one view.
 */
public final class UniverseGateway extends AbstractGateway {

    private final UniverseTopics topics;
    private final List<Datum> timeline;
    private final Map<Topic<?>, List<String>> keys = new LinkedHashMap<>();

    public UniverseGateway(String name, UniverseData data, UniverseTopics topics, long startTime,
                           long endTime) {
        super(name, startTime, endTime);
        this.topics = Objects.requireNonNull(topics, "topics");
        this.timeline = List.copyOf(UniverseTimeline.of(Objects.requireNonNull(data, "data"),
                                                        startTime, endTime));
        Map<Topic<?>, Set<String>> seen = new LinkedHashMap<>();
        for (Topic<?> t : topics.all()) seen.put(t, new LinkedHashSet<>());
        for (Datum d : timeline) seen.get(topics.topicFor(d)).add(d.getDatumKey());
        seen.forEach((t, k) -> keys.put(t, List.copyOf(k)));
        setDriveClock(true);
    }

    /** From a run configuration's section: loads and checks the files it names. */
    public static UniverseGateway fromConfig(String name, RunConfig config, String section,
                                             long startTime, long endTime) {
        UniverseGatewayConfig c = UniverseGatewayConfig.from(config, section);
        Path base = config.source().map(Path::getParent).orElse(null);
        return new UniverseGateway(name, UniverseData.load(c, base), UniverseTopics.defaults(),
                                   startTime, endTime);
    }

    /** What this gateway will publish, in order, re-stamped. */
    public List<Datum> timeline() {
        return timeline;
    }

    /** The topics it publishes on. */
    public UniverseTopics topics() {
        return topics;
    }

    /** The keys published on a topic. */
    public List<String> keys(Topic<?> topic) {
        return keys.getOrDefault(topic, List.of());
    }

    /** Every topic and key: what an actor subscribes to in order to receive the whole universe. */
    public Map<Topic<?>, List<String>> subscriptions() {
        Map<Topic<?>, List<String>> out = new LinkedHashMap<>();
        keys.forEach((t, k) -> { if (!k.isEmpty()) out.put(t, k); });
        return out;
    }

    /** Register as a high-priority publisher of every topic and key it has. */
    public void registerWith(AbstractEngine engine) {
        subscriptions().forEach((t, k) -> engine.registerPublisher(this, t, k, true));
    }

    @Override
    public void run() {
        initialize();
        connect();
        setStatus(GatewayStatus.STARTED);
        boolean realTime = operatingMode() == OperatingMode.REAL_TIME;
        try {
            for (Datum d : timeline) {
                if (!connected()) break;
                if (realTime) {
                    long wait = d.getDatumTime() - System.currentTimeMillis();
                    if (wait > 0) Thread.sleep(wait);
                    if (!connected()) break;
                }
                send(topics.topicFor(d), d);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        disconnect();
        setStatus(GatewayStatus.STOPPED);
    }

    private <D extends Datum> void send(Topic<D> topic, D record) {
        Gateway downstream = subscriberForKey(topic, record.getDatumKey());
        if (downstream != null) downstream.onEvent(topic, record);
    }

    @Override
    public <P extends Datum> void publish(Topic<P> topic, P payload) {
        throw new UnsupportedOperationException(name() + ": the universe gateway only produces");
    }

    @Override
    public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
        throw new UnsupportedOperationException(name() + ": the universe gateway only produces");
    }
}
