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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inventzia.pulse.beacon.core.AbstractActor;
import com.inventzia.pulse.beacon.core.ActorFailurePolicy;
import com.inventzia.pulse.beacon.core.GatewayStatus;
import com.inventzia.pulse.beacon.core.MultiClientEngine;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.beacon.core.config.RunConfig;
import com.inventzia.pulse.beacon.core.examples.RunUtils;
import com.inventzia.pulse.beacon.core.gateway.file.JsonlReaderGateway;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Valuation points (D6): when they fall, how they are configured, and what one publishes.
 */
class ValuationPointsTest {

    private static final long DAY = Instant.parse("2026-03-02T00:00:00Z").toEpochMilli();

    private static long at(String hhmm) {
        return Instant.parse("2026-03-02T" + hhmm + ":00Z").toEpochMilli();
    }

    // ------------------------------------------------------------------
    // The schedule
    // ------------------------------------------------------------------

    @Test
    void theDefaultDayIsSodHourlyIntradayThenEod() {
        ValuationSchedule s = ValuationSchedule.of(PositionServerConfig.defaults().valuation());

        List<ValuationSchedule.Point> day = s.points(DAY, DAY + Duration.ofDays(1).toMillis() - 1);

        assertThat(day).first().isEqualTo(new ValuationSchedule.Point(at("10:00"), ValuationSchedule.Kind.SOD));
        assertThat(day).last().isEqualTo(new ValuationSchedule.Point(at("22:00"), ValuationSchedule.Kind.EOD));
        assertThat(day).filteredOn(p -> p.kind() == ValuationSchedule.Kind.IDY)
                .as("whole hours strictly between, never at SOD or EOD")
                .extracting(ValuationSchedule.Point::time)
                .containsExactly(at("11:00"), at("12:00"), at("13:00"), at("14:00"), at("15:00"),
                                 at("16:00"), at("17:00"), at("18:00"), at("19:00"), at("20:00"),
                                 at("21:00"));
        assertThat(day).extracting(ValuationSchedule.Point::time).isSorted();
    }

    @Test
    void theWindowClipsThePointsAndEveryCalendarDayHasThem() {
        ValuationSchedule s = new ValuationSchedule(OffsetTime.parse("10:00Z"),
                                                    OffsetTime.parse("22:00Z"), null);
        List<ValuationSchedule.Point> threeDays = s.points(at("12:00"), at("12:00")
                + Duration.ofDays(2).toMillis());
        assertThat(threeDays).extracting(ValuationSchedule.Point::kind).containsExactly(
                ValuationSchedule.Kind.EOD, ValuationSchedule.Kind.SOD, ValuationSchedule.Kind.EOD,
                ValuationSchedule.Kind.SOD);
    }

    @Test
    void timesAreTakenInUtcAndAnyPointCanBeSwitchedOff() {
        ValuationSchedule s = new ValuationSchedule(OffsetTime.parse("09:00+01:00"), null, null);
        assertThat(s.points(DAY, DAY + Duration.ofDays(1).toMillis() - 1))
                .containsExactly(new ValuationSchedule.Point(at("08:00"), ValuationSchedule.Kind.SOD));
        assertThat(new ValuationSchedule(null, null, null).points(DAY, DAY + 1_000_000)).isEmpty();
    }

    @Test
    void aScheduleThatCannotRunIsRefused() {
        assertThatThrownBy(() -> new ValuationSchedule(OffsetTime.parse("22:00Z"),
                                                       OffsetTime.parse("10:00Z"), null))
                .hasMessageContaining("must fall before end of day");
        assertThatThrownBy(() -> new ValuationSchedule(null, null, Duration.ofMinutes(7)))
                .hasMessageContaining("divide a day");
    }

    // ------------------------------------------------------------------
    // The configuration section
    // ------------------------------------------------------------------

    @Test
    void theSectionOverridesOnlyWhatItNames() {
        RunConfig config = RunConfig.parse("""
                components:
                  PositionManager:
                    kind: finance.position-server
                    valuation: { eod: "21:00Z", intraday: PT30M }
                    store: { durability: AT_CHECKPOINT }
                """);

        PositionServerConfig c = PositionServerConfig.from(config, "PositionManager");

        assertThat(c.valuation().sod()).isEqualTo(OffsetTime.parse("10:00Z"));
        assertThat(c.valuation().eod()).isEqualTo(OffsetTime.parse("21:00Z"));
        assertThat(c.valuation().intraday()).isEqualTo(Duration.ofMinutes(30));
        assertThat(c.valuation().onEveryQuote()).isFalse();
        assertThat(c.store().durability()).isEqualTo(ManagerStore.Durability.AT_CHECKPOINT);
        assertThat(c.store().checkpointAtEod()).isTrue();
        assertThat(c.failure()).isEqualTo(PositionManagerActor.FailurePolicy.HALT);
    }

    @Test
    void aMisspelledOrImpossibleSettingFailsAtStart() {
        assertThatThrownBy(() -> PositionServerConfig.from(RunConfig.parse("""
                components:
                  PositionManager: { kind: finance.position-server, valuation: { eodd: "21:00Z" } }
                """), "PositionManager"))
                .hasMessageContaining("unknown key 'eodd'");
        assertThatThrownBy(() -> PositionServerConfig.from(RunConfig.parse("""
                components:
                  PositionManager: { kind: finance.position-server, valuation: { sod: "23:00Z" } }
                """), "PositionManager"))
                .hasMessageContaining("must fall before end of day");
    }

    // ------------------------------------------------------------------
    // One day through a real engine
    // ------------------------------------------------------------------

    private static final Topic<Instrument> INSTRUMENTS = new Topic<>("instruments", Instrument.class);
    private static final Topic<Execution> FILLS = new Topic<>("fills", Execution.class);
    private static final Topic<Quote> QUOTES = new Topic<>("quotes", Quote.class);
    private static final Topic<PositionState> STATES = new Topic<>("states", PositionState.class);
    private static final Topic<HeartBeat> VALUATION = new Topic<>("valuation", HeartBeat.class);

    private static final AccountingIdentity CL = on("CL");
    private static final AccountingIdentity NG = on("NG");
    private static final AccountingIdentity HO = on("HO");

    @Test
    void oneDayValuesEveryPositionAtEachPointAtTheLatestMarkKnown(@TempDir Path dir)
            throws Exception {
        PositionServer server = PositionServer.create("PositionManager",
                PositionServerConfig.defaults(), () -> dir, STATES, null, VALUATION);

        long start = at("09:00");
        long end = at("23:00");
        MultiClientEngine engine = new MultiClientEngine("engine", start, end);

        // The feeds, then the clock: equal times dispatch in registration order (D6 rule 6).
        JsonlReaderGateway<Instrument> instruments = feed(dir, "instruments", INSTRUMENTS,
                List.of("CL", "NG", "HO"), start, end,
                instrument("CL", at("09:30")), instrument("NG", at("09:30")),
                instrument("HO", at("09:30")));
        JsonlReaderGateway<Execution> fills = feed(dir, "fills", FILLS,
                List.of(CL.key(), NG.key(), HO.key()), start, end,
                fill(CL, "c1", "BUY", 10, "50", at("09:45")),
                fill(NG, "n1", "BUY", 5, "3", at("09:50")),
                fill(HO, "h1", "BUY", 1, "50", at("09:55")),
                fill(HO, "h2", "SELL", 1, "60", at("12:30")));            // flat by the close
        JsonlReaderGateway<Quote> quotes = feed(dir, "quotes", QUOTES, List.of("CL"), start, end,
                quote("CL", at("10:30"), "60", "62"),
                quote("CL", at("22:00"), "70", "72"));                     // exactly at EOD
        ValuationClockGateway clock = server.clock("ValuationClock", start, end);

        engine.registerPublisher(instruments, INSTRUMENTS, List.of("CL", "NG", "HO"));
        engine.registerPublisher(fills, FILLS, List.of(CL.key(), NG.key(), HO.key()));
        engine.registerPublisher(quotes, QUOTES, List.of("CL"));
        engine.registerPublisher(clock, VALUATION, ValuationClockGateway.KEYS);
        engine.registerActor(server.actor(),
                Map.of(INSTRUMENTS, List.of("CL", "NG", "HO"),
                       FILLS, List.of(CL.key(), NG.key(), HO.key()),
                       QUOTES, List.of("CL"),
                       VALUATION, ValuationClockGateway.KEYS),
                Map.of(STATES, List.of(CL.key(), NG.key(), HO.key())),
                true, ActorFailurePolicy.ESSENTIAL);
        Capturer capturer = new Capturer("capturer");
        engine.registerActor(capturer, Map.of(STATES, List.of(CL.key(), NG.key(), HO.key())),
                             Map.of());

        Thread engineThread = new Thread(engine, "engine");
        engineThread.start();
        RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);
        List<Thread> sources = new ArrayList<>();
        for (Runnable g : List.of(instruments, fills, quotes, clock)) {
            Thread t = new Thread(g);
            sources.add(t);
            t.start();
        }
        engineThread.join(30_000);
        for (Thread t : sources) t.join(5_000);
        assertThat(engine.status()).isIn(GatewayStatus.STOPPED, GatewayStatus.COMPLETE);

        assertThat(server.actor().valuationPointCount()).as("SOD, eleven hours, EOD").isEqualTo(13);
        assertThat(capturer.received).extracting(PositionState::positionPoint)
                .as("quotes publish nothing by default").doesNotContain("ID_MARK");

        List<PositionState> eod = capturer.at("EOD");
        assertThat(eod).as("every position, one common time").hasSize(3)
                .allSatisfy(st -> assertThat(st.stateTime()).isEqualTo(at("22:00")));
        PositionState cl = capturer.of(eod, CL);
        assertThat(cl.markPrice()).as("the quote stamped at 22:00 counts").isEqualByComparingTo("71");
        assertThat(cl.markTime()).isEqualTo(at("22:00"));
        assertThat(cl.valuationStatus()).isEqualTo("AVAILABLE");
        PositionState ng = capturer.of(eod, NG);
        assertThat(ng.valuationStatus()).as("never quoted: unvalued, not zero").isEqualTo("NO_QUOTE");
        assertThat(ng.markPrice()).isNull();
        PositionState ho = capturer.of(eod, HO);
        assertThat(ho.signedPosition()).as("flat, and still reported").isZero();
        assertThat(ho.cumulativeRealizedPnl()).as("the day's realized PnL").isEqualByComparingTo("10");

        PositionState clAtSod = capturer.of(capturer.at("SOD"), CL);
        assertThat(clAtSod.valuationStatus()).as("no quote yet at 10:00").isEqualTo("NO_QUOTE");
        PositionState clAtEleven = capturer.received.stream()
                .filter(st -> "IDY".equals(st.positionPoint()) && st.stateTime() == at("11:00")
                              && st.accountingKey().equals(CL.key()))
                .findFirst().orElseThrow();
        assertThat(clAtEleven.markPrice()).as("the latest mark at 11:00").isEqualByComparingTo("61");
        assertThat(clAtEleven.markTime()).as("with its own age").isEqualTo(at("10:30"));

        assertThat(server.store().orElseThrow().checkpointsWritten())
                .as("start, the end of day, and shutdown").isEqualTo(3);
    }

    @Test
    void perQuotePublicationIsStillAvailable() {
        List<PositionState> states = new ArrayList<>();
        PositionManagerActor capturing = new PositionManagerActor("PositionManager",
                new PositionManager(), STATES) {
            @Override protected void emitState(PositionState s) { states.add(s); }
        }.publishOnEveryQuote(true);
        capturing.onEvent(INSTRUMENTS, instrument("CL", 1_000L));
        capturing.onEvent(FILLS, fill(CL, "c1", "BUY", 10, "50", 1_100L));
        states.clear();
        capturing.onEvent(QUOTES, quote("CL", 1_200L, "60", "62"));
        assertThat(states).extracting(PositionState::positionPoint).containsExactly("ID_MARK");
    }

    // ------------------------------------------------------------------

    private static final class Capturer extends AbstractActor {
        final List<PositionState> received = new CopyOnWriteArrayList<>();

        Capturer(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (payload instanceof PositionState st) received.add(st);
        }

        List<PositionState> at(String point) {
            return received.stream().filter(st -> point.equals(st.positionPoint())).toList();
        }

        PositionState of(List<PositionState> states, AccountingIdentity id) {
            return states.stream().filter(st -> st.accountingKey().equals(id.key()))
                    .findFirst().orElseThrow();
        }
    }

    @SafeVarargs
    private static <P extends Datum> JsonlReaderGateway<P> feed(Path dir, String name, Topic<P> topic,
            List<String> keys, long start, long end, P... rows) throws Exception {
        ObjectMapper json = new ObjectMapper();
        List<String> lines = new ArrayList<>();
        for (P row : rows) lines.add(json.writeValueAsString(row));
        Path file = dir.resolve(name + ".jsonl");
        Files.write(file, lines);
        return new JsonlReaderGateway<>(name, topic, keys, file, start, end);
    }

    private static AccountingIdentity on(String instrumentId) {
        return new AccountingIdentity("alpha", "book1", instrumentId);
    }

    private static Instrument instrument(String id, long at) {
        return TestInstruments.of(id, at, "FUT", "USD", BigDecimal.ONE, 0,
                              2, "NYMEX", null, "Energy", "Crude", "WTI");
    }

    private static Execution fill(AccountingIdentity id, String eventId, String side, long qty,
                                  String price, long at) {
        return new Execution(id.key(), at, eventId, id.instrumentId(), "alpha", "book1", "ibkr",
                             side, qty, new BigDecimal(price), "USD", "venue-" + eventId,
                             null, null, null, null, null, null, null, null, null);
    }

    private static Quote quote(String id, long at, String bid, String ask) {
        return new Quote(id, at, "feed", "USD", new BigDecimal(bid), new BigDecimal(ask),
                         null, null, null);
    }
}
