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

import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.common.EventOutcome;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A position server built from its configuration: the store, the manager it opens, the actor over
 * both, and the valuation clock, all set from one {@link PositionServerConfig}.
 *
 * <p>Building is all it does. Registering with the engine stays with the launcher, which owns the
 * topics and their keys: register the actor (high priority, {@code ESSENTIAL}), subscribing to the
 * valuation topic on {@link ValuationClockGateway#KEYS}; then the clock as a publisher on those keys,
 * <em>after</em> the quote feeds (D6 rule 6).
 *
 * <pre>
 * RunConfig config = RunConfig.load(file);
 * PositionServer server = PositionServer.create("PositionManager",
 *         PositionServerConfig.from(config, "PositionManager"),
 *         () -&gt; recording.get().paths().dir(), states, outcomes, valuation);
 * </pre>
 */
public final class PositionServer {

    private final String name;
    private final PositionServerConfig config;
    private final Topic<HeartBeat> valuationTopic;
    private final ManagerStore store;               // null when the run keeps no state
    private final PositionManager manager;
    private final PositionManagerActor actor;

    private PositionServer(String name, PositionServerConfig config, Topic<HeartBeat> valuationTopic,
                           ManagerStore store, PositionManager manager, PositionManagerActor actor) {
        this.name = name;
        this.config = config;
        this.valuationTopic = valuationTopic;
        this.store = store;
        this.manager = manager;
        this.actor = actor;
    }

    /**
     * @param name           the component's registered name: the actor's, the store's folder, and the
     *                       configuration section's
     * @param config         the resolved settings
     * @param runFolder      this run's folder, asked for at start; {@code null} to keep no state
     * @param states         where states are published, or {@code null} to publish none
     * @param outcomes       where outcomes are reported, or {@code null} to leave them to the log
     * @param valuationTopic the topic the valuation clock publishes on, or {@code null} for no
     *                       scheduled points
     */
    public static PositionServer create(String name, PositionServerConfig config,
                                        Supplier<Path> runFolder, Topic<PositionState> states,
                                        Topic<EventOutcome> outcomes,
                                        Topic<HeartBeat> valuationTopic) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(config, "config");

        ManagerStore store = null;
        PositionManager manager;
        if (runFolder != null) {
            PositionServerConfig.Store s = config.store();
            ManagerStore.Builder b = ManagerStore.builder(name, runFolder)
                    .durability(s.durability())
                    .checkpointEvery(s.checkpointEvery());
            if (s.resumeFrom() != null && !s.resumeFrom().isBlank()) {
                b.resumeFrom(Path.of(s.resumeFrom()));
            }
            store = b.build();
            manager = store.openManager();
        } else {
            manager = new PositionManager();
        }

        PositionManagerActor actor = new PositionManagerActor(name, manager, states, outcomes,
                                                              config.failure())
                .publishOnEveryQuote(config.valuation().onEveryQuote())
                .checkpointAtEod(config.store().checkpointAtEod());
        if (valuationTopic != null) {
            actor.valuationTopic(valuationTopic);
        }
        if (store != null) {
            actor.attachStore(store);
        }
        return new PositionServer(name, config, valuationTopic, store, manager, actor);
    }

    /**
     * The valuation clock for a run window, publishing on the valuation topic this server was built
     * with. Register it after the quote feeds.
     */
    public ValuationClockGateway clock(String clockName, long startTime, long endTime) {
        if (valuationTopic == null) {
            throw new IllegalStateException("this server was built without a valuation topic");
        }
        return new ValuationClockGateway(clockName, valuationTopic,
                ValuationSchedule.of(config.valuation()), startTime, endTime);
    }

    public String name()                     { return name; }
    public PositionServerConfig config()     { return config; }
    public PositionManager manager()         { return manager; }
    public PositionManagerActor actor()      { return actor; }
    public Optional<ManagerStore> store()    { return Optional.ofNullable(store); }
}
