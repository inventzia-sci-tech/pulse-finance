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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inventzia.pulse.beacon.core.AbstractActor;
import com.inventzia.pulse.beacon.core.ActorFailurePolicy;
import com.inventzia.pulse.beacon.core.GatewayStatus;
import com.inventzia.pulse.beacon.core.MultiClientEngine;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.beacon.core.examples.RunUtils;
import com.inventzia.pulse.beacon.core.gateway.file.JsonlReaderGateway;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.manager.PositionServer;
import com.inventzia.pulse.finance.manager.PositionServerConfig;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.inventzia.pulse.finance.universe.UniverseTimelineTest.t;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A universe gateway in a running engine: the position manager takes its instruments from it,
 * and any other client inheriting UniverseActor holds the same universe and sees it change.
 */
class UniverseEngineTest {

    private static final Topic<Execution> FILLS = new Topic<>("fills", Execution.class);
    private static final Topic<PositionState> STATES = new Topic<>("states", PositionState.class);
    private static final Topic<HeartBeat> VALUATION = new Topic<>("valuation", HeartBeat.class);

    private static final AccountingIdentity CL = new AccountingIdentity("alpha", "book1", "CL_202409");
    private static final AccountingIdentity UST = new AccountingIdentity("alpha", "book1", "UST_20340515_4.375");

    /** What a client saw of the universe at each fill. */
    record Seen(boolean egeriaMaySell4043, boolean egeriaMustClose4043, int traded, List<String> usEquities) {}

    /** A client that does nothing but hold the universe and look at it when a fill arrives. */
    static final class Probe extends UniverseActor {
        final Map<String, Seen> atFill = new LinkedHashMap<>();
        final List<String> changes = new CopyOnWriteArrayList<>();

        Probe() { super("probe"); }

        @Override
        protected <P extends Datum> void onUniverseChange(Topic<P> topic, P record) {
            changes.add(topic.name());
        }

        @Override
        protected <P extends Datum> void onData(Topic<P> topic, P payload) {
            if (payload instanceof Execution e) {
                UniverseView u = universe();
                atFill.put(e.eventId(), new Seen(
                        u.restrictions().permits("EGERIA", "4043", BigDecimal.valueOf(300), BigDecimal.valueOf(-300)).allowed(),
                        u.restrictions().requiredToClose("EGERIA", "4043", BigDecimal.valueOf(300)).isPresent(),
                        u.sets().members("TRADED").size(),
                        u.sets().members("US_EQTY").stream().sorted().toList()));
            }
        }
    }

    static final class Capturer extends AbstractActor {
        final List<PositionState> received = new CopyOnWriteArrayList<>();
        Capturer() { super("capturer"); }
        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (payload instanceof PositionState st) received.add(st);
        }
        PositionState last(AccountingIdentity id) {
            return received.stream().filter(s -> s.accountingKey().equals(id.key()))
                           .reduce((a, b) -> b).orElseThrow();
        }
    }

    @Test
    void thePositionManagerAndAnyClientReceiveTheUniverseAndItsChanges(@TempDir Path dir) throws Exception {
        long start = t("2024-03-01T00:00:00Z");
        long end = t("2024-06-30T00:00:00Z");
        UniverseGateway universe = new UniverseGateway("universe", UniverseTimelineTest.sampleData(),
                                                       UniverseTopics.defaults(), start, end);
        PositionServer server = PositionServer.create("PositionManager", PositionServerConfig.defaults(),
                                                      () -> dir.resolve("run"), STATES, null, VALUATION);

        List<Execution> rows = List.of(
                fill(CL, "f1", 2, "78.50", t("2024-03-01T05:30:00Z")),     // during the 4043 halt
                fill(CL, "f2", 2, "79.00", t("2024-03-01T07:00:00Z")),     // after the lift
                fill(UST, "f3", 5, "99.50", t("2024-04-01T12:00:00Z")),    // before the Treasury exists
                fill(UST, "f4", 5, "100.00", t("2024-05-20T12:00:00Z")),
                fill(CL, "f5", -1, "80.00", t("2024-06-04T12:00:00Z")));   // after US_EQTY changed
        Path file = dir.resolve("fills.jsonl");
        ObjectMapper json = new ObjectMapper();
        List<String> lines = new ArrayList<>();
        for (Execution e : rows) lines.add(json.writeValueAsString(e));
        Files.write(file, lines);
        List<String> fillKeys = List.of(CL.key(), UST.key());
        JsonlReaderGateway<Execution> fills = new JsonlReaderGateway<>("fills", FILLS, fillKeys, file, start, end);

        MultiClientEngine engine = new MultiClientEngine("engine", start, end);
        universe.registerWith(engine);
        engine.registerPublisher(fills, FILLS, fillKeys);

        Map<Topic<?>, List<String>> managerSubs = new HashMap<>(universe.subscriptions());
        // Every instrument but BTCUSD: its 8 quantity decimals exceed what D1 lets a position carry,
        // and the manager refuses such an instrument fatally. Decimal quantities (D1) are the open
        // step that lifts this; until then a universe with crypto must not feed the manager crypto.
        managerSubs.put(universe.topics().instruments(), universe.keys(universe.topics().instruments())
                .stream().filter(k -> !k.equals("BTCUSD")).toList());
        managerSubs.put(FILLS, fillKeys);
        engine.registerActor(server.actor(), managerSubs, Map.of(STATES, fillKeys), true,
                             ActorFailurePolicy.ESSENTIAL);
        Probe probe = new Probe();
        Map<Topic<?>, List<String>> probeSubs = new HashMap<>(universe.subscriptions());
        probeSubs.put(FILLS, fillKeys);
        engine.registerActor(probe, probeSubs, Map.of());
        Capturer capturer = new Capturer();
        engine.registerActor(capturer, Map.of(STATES, fillKeys), Map.of());

        Thread engineThread = new Thread(engine, "engine");
        engineThread.start();
        RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);
        Thread u = new Thread(universe);
        Thread f = new Thread(fills);
        u.start();
        f.start();
        engineThread.join(60_000);
        u.join(5_000);
        f.join(5_000);
        assertThat(engine.status()).isIn(GatewayStatus.STOPPED, GatewayStatus.COMPLETE);

        // The position manager booked on the gateway's instruments, at their point values.
        PositionState cl = capturer.last(CL);
        assertThat(cl.signedPosition()).isEqualTo(3);
        assertThat(cl.cumulativeRealizedPnl()).as("(80 - 78.75) x 1 x 1000")
                .isEqualByComparingTo("1250");
        PositionState ust = capturer.last(UST);
        assertThat(ust.signedPosition()).as("the April fill waited for the Treasury and was then booked")
                .isEqualTo(10);
        assertThat(capturer.received.stream().filter(s -> s.accountingKey().equals(UST.key())).toList())
                .extracting(PositionState::signedPosition).as("released on issue, then the May fill")
                .containsExactly(5L, 10L);

        // The manager holds the whole universe, not only what it books on.
        UniverseView managerView = server.actor().universe();
        assertThat(managerView.identifiers().valueOf("IB_CONID", "CL_202409")).contains("345678901");
        assertThat(managerView.instrument("CL_202409")).get()
                .satisfies(i -> {
                    assertThat(i.publicationTime()).as("learned at the run's start").isEqualTo(start);
                    assertThat(i.asOfTime()).as("last changed").isEqualTo(t("2024-01-02T00:00:00Z"));
                });

        // Another client sees the same universe change under it.
        assertThat(probe.atFill.get("f1")).as("4043 halted while EGERIA liquidates it")
                .isEqualTo(new Seen(false, true, 7, List.of("AAPL", "SPY")));
        assertThat(probe.atFill.get("f2")).as("the halt lifted")
                .isEqualTo(new Seen(true, true, 7, List.of("AAPL", "SPY")));
        assertThat(probe.atFill.get("f4").traded()).as("the Treasury joined TRADED on issue").isEqualTo(8);
        assertThat(probe.atFill.get("f5").usEquities()).as("SPY left US_EQTY on 3 June").containsExactly("AAPL");
        assertThat(probe.changes).contains("reference.instruments", "reference.identifiers",
                "reference.brokerMappings", "reference.universes", "reference.universeMembers",
                "reference.restrictions");
    }

    private static Execution fill(AccountingIdentity id, String eventId, long signedQty, String price, long at) {
        return new Execution(id.key(), at, eventId, id.instrumentId(), "alpha", "book1", "ibkr",
                             signedQty > 0 ? "BUY" : "SELL", Math.abs(signedQty), new BigDecimal(price), "USD",
                             "venue-" + eventId, null, null, null, null, null, null, null, null, null);
    }
}
