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

import com.inventzia.pulse.beacon.core.AbstractActor;
import com.inventzia.pulse.beacon.core.GatewayStatus;
import com.inventzia.pulse.beacon.core.MultiClientEngine;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.beacon.core.examples.RunUtils;
import com.inventzia.pulse.beacon.core.gateway.periodic.HeartBeatGateway;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionSnapshot;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.schemas.Position;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The end-to-end scenario as a program rather than a test: run it and read what happened.
 *
 * <p>A deliberate copy of {@code PositionManagerActorEngineTest#oneRunExercisesEveryPathAndSurvives
 * ARestart}, not a refactoring of it. The test's job is to fail when behaviour changes, so it
 * states expectations and says nothing when they hold; this one's job is to show the sequence, so
 * it narrates every offer, publication and refusal as it happens and prints the accounting at the
 * end. Sharing a fixture between the two would make the test's failure messages depend on code
 * that exists for reading, which is how a diagnostic ends up dictating a contract.
 *
 * <p>It lives beside the test, in test sources, because it is the same scenario and belongs next to
 * it. Surefire's default includes are {@code *Test}, {@code Test*}, {@code *Tests} and
 * {@code *TestCase}, and this pom does not override them, so the name keeps it out of the test run:
 * {@code mvn test} compiles this class and never executes it.
 *
 * <p>Run it with:
 * <pre>
 *   mvn -q -f core/java/pom.xml test-compile
 *   mvn -q -f core/java/pom.xml dependency:build-classpath \
 *       -Dmdep.includeScope=test -Dmdep.outputFile=/tmp/cp.txt
 *   java -cp "core/java/target/test-classes:core/java/target/classes:$(cat /tmp/cp.txt)" \
 *       com.inventzia.pulse.finance.manager.PositionManagerActorEngineRun
 * </pre>
 *
 * <p>Exits 0 when the run reproduced what it should and 1 when it did not, so it is usable as a
 * smoke check, but the exit code is the lesser half: the output is the point.
 */
public final class PositionManagerActorEngineRun {

    private PositionManagerActorEngineRun() {
    }

    private static final long START = 1_000L;
    private static final long END = 100_000L;
    private static final long FIRST_BEAT = 2_000L;
    private static final long BEAT_PERIOD = 5_000L;

    private static final Topic<HeartBeat> BEATS = new Topic<>("beats", HeartBeat.class);
    private static final Topic<Instrument> INSTRUMENTS = new Topic<>("instruments", Instrument.class);
    private static final Topic<Execution> FILLS = new Topic<>("fills", Execution.class);
    private static final Topic<Position> POSITIONS = new Topic<>("positions", Position.class);
    private static final Topic<CorpAction> ACTIONS = new Topic<>("actions", CorpAction.class);
    private static final Topic<Quote> QUOTES = new Topic<>("quotes", Quote.class);

    private static final AccountingIdentity ALPHA = new AccountingIdentity("alpha", "book1", "CL");

    /** Collected as the run proceeds, so a failure is readable in the order it happened. */
    private static final List<String> problems = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("position-manager-run");
        System.out.println("working directory: " + dir);
        System.out.println();

        MultiClientEngine engine = new MultiClientEngine("engine", START, END);
        HeartBeatGateway beat = new HeartBeatGateway("beat", BEATS, "B", BEAT_PERIOD, FIRST_BEAT,
                                                     START, END);
        Scenario source = new Scenario("source");
        PositionManager m = new PositionManager();
        EventJournal journal = new EventJournal(dir.resolve("run.jsonl"));
        m.attachJournal(journal);
        Narrating manager = new Narrating("positions", m, POSITIONS);
        Capturer capturer = new Capturer("capturer");

        engine.registerPublisher(beat, BEATS, List.of("B"));
        engine.registerActor(source, Map.of(BEATS, List.of("B")),
                             Map.of(INSTRUMENTS, List.of("CL"),
                                    FILLS, List.of(ALPHA.key()),
                                    ACTIONS, List.of(ALPHA.key()),
                                    QUOTES, List.of("CL")));
        engine.registerActor(manager,
                             Map.of(INSTRUMENTS, List.of("CL"),
                                    FILLS, List.of(ALPHA.key()),
                                    ACTIONS, List.of(ALPHA.key()),
                                    QUOTES, List.of("CL")),
                             Map.of(POSITIONS, List.of(ALPHA.key())), true);
        engine.registerActor(capturer, Map.of(POSITIONS, List.of(ALPHA.key())), Map.of());

        banner("the run");
        Thread engineThread = new Thread(engine, "engine");
        engineThread.start();
        RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);
        new Thread(beat, "beat").start();
        engineThread.join(20_000);
        System.out.println("engine finished in status " + engine.status());

        banner("the accounting");
        PositionTracker t = m.trackerFor(ALPHA).orElseThrow();
        System.out.println("  position           " + t.signedPosition()
                           + "   (10 + 7 held fills, doubled by the split)");
        System.out.println("  cumulative income  " + t.cumulativeIncome());
        System.out.println("  withholding        " + t.cumulativeWithholding());
        System.out.println("  cash               " + t.cash()
                           + "  (850 paid out for 17 units, 85 net back from the distribution)");
        System.out.println("  residual at mark 0 " + t.reconciliationDiscrepancy(BigDecimal.ZERO)
                           + "      (the identity, where it is mark-independent)");
        check("position is 34", t.signedPosition().compareTo(new BigDecimal("34")) == 0);
        check("income is 100", t.cumulativeIncome().compareTo(new BigDecimal("100")) == 0);
        check("withholding is 15", t.cumulativeWithholding().compareTo(new BigDecimal("15")) == 0);
        check("cash is -765", t.cash().compareTo(new BigDecimal("-765")) == 0);
        check("the identity holds",
              t.reconciliationDiscrepancy(BigDecimal.ZERO).signum() == 0);

        banner("valuation");
        System.out.println("  valuation floor    " + m.valuationFloorFor("CL").orElse(null)
                           + "   (the split's event time; quotes at or before it are refused)");
        System.out.println("  quotes accepted    " + manager.markAcceptedCount());
        System.out.println("  quotes refused     " + manager.markRejectedCount()
                           + "       (the one priced in pre-split units)");
        System.out.println("  mark in force      "
                           + m.markFor("CL").map(mk -> mk.price().toPlainString()).orElse("none")
                           + "      (mid of the post-split 30 / 32)");
        check("the floor is the split's event time",
              m.valuationFloorFor("CL").orElse(-1L) == Scenario.splitAt);
        check("exactly one quote was refused", manager.markRejectedCount() == 1);
        check("the mark is 31",
              m.markFor("CL").map(mk -> mk.price().compareTo(new BigDecimal("31")) == 0)
                      .orElse(false));

        banner("quarantine");
        for (Quarantine.Entry e : m.quarantine().held()) {
            System.out.println("  held  " + e.eventId() + "  " + e.reason());
        }
        check("only the foreign-currency distribution is held",
              m.quarantine().held().size() == 1
              && m.quarantine().held().get(0).eventId().equals("ca-eur"));

        banner("what is owed");
        System.out.println("  publication failures " + manager.publishFailureCount()
                           + "     (the distribution's first attempt)");
        System.out.println("  still unpublished    " + manager.unpublished().size());
        System.out.println("  booked, unpublished  " + m.bookedButUnpublished().size());
        System.out.println("  unannounced updates  " + m.unannouncedUpdates().size());
        check("the failed publication was repaired", manager.publishFailureCount() == 1
              && manager.unpublished().isEmpty());
        check("nothing is owed", m.bookedButUnpublished().isEmpty()
              && m.unannouncedUpdates().isEmpty());

        banner("the published sequence, as a subscriber saw it");
        for (Position p : capturer.received) {
            System.out.printf("  t=%-6d %-8s %4d units  vwap %-14s key %s%n",
                              p.positionTime(), p.positionPoint(), p.signedPosition(),
                              p.positionVwap().toPlainString(), p.getDatumKey());
        }
        check("the sequence is 10, 17, 17, 34",
              capturer.received.stream().map(Position::signedPosition).toList()
                      .equals(List.of(10L, 17L, 17L, 34L)));
        check("the points are ID_TRD, ID_TRD, CACT, CACT",
              capturer.received.stream().map(Position::positionPoint).toList()
                      .equals(List.of("ID_TRD", "ID_TRD", "CACT", "CACT")));
        check("every one routed on the accounting identity",
              capturer.routedKeys.stream().allMatch(k -> k.equals(ALPHA.key())));

        banner("the restart");
        PositionSnapshot before = t.snapshot();
        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        journal.close();
        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("run.jsonl")));
        PositionSnapshot after = restored.trackerFor(ALPHA).orElseThrow().snapshot();

        System.out.println("  before  " + before);
        System.out.println("  after   " + after);
        System.out.println("  floor   " + restored.valuationFloorFor("CL").orElse(null));
        System.out.println("  mark    "
                           + restored.markFor("CL").map(mk -> mk.price().toPlainString())
                                   .orElse("none"));
        System.out.println("  held    " + restored.quarantine().held().size());
        check("every accumulator survived, not just the quantity", after.equals(before));
        check("the floor survived", restored.valuationFloorFor("CL").orElse(-1L)
              == Scenario.splitAt);
        check("the mark survived",
              restored.markFor("CL").map(mk -> mk.price().compareTo(new BigDecimal("31")) == 0)
                      .orElse(false));
        check("the quarantined action survived", restored.quarantine().held().size() == 1);
        check("nothing came back owed", restored.unannouncedUpdates().isEmpty()
              && restored.bookedButUnpublished().isEmpty());

        banner("result");
        if (problems.isEmpty()) {
            System.out.println("  the run reproduced every expected state");
            System.exit(0);
        }
        problems.forEach(p -> System.out.println("  WRONG: " + p));
        System.exit(1);
    }

    private static void banner(String title) {
        System.out.println();
        System.out.println("== " + title + " "
                           + "=".repeat(Math.max(0, 70 - title.length())));
    }

    private static void check(String what, boolean held) {
        System.out.println((held ? "  ok   " : "  WRONG ") + what);
        if (!held) problems.add(what);
    }

    /**
     * The manager, narrating each offer's outcome, and failing one publication on purpose.
     *
     * <p>The failure is arranged on the distribution because another event follows it within that
     * same tick: the bus refuses a publish stamped before the current simulation time, so a
     * republication is only possible while the tick that carries the update is still current.
     */
    private static final class Narrating extends PositionManagerActor {
        private boolean failed;

        Narrating(String name, PositionManager m, Topic<Position> topic) { super(name, m, topic); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (!unpublished().isEmpty()
                    && unpublished().get(0).positionTime() == payload.getDatumTime()) {
                System.out.println("    repairing " + unpublished().size()
                                   + " unpublished update(s) on the live bus");
                republishUnpublished();
            }
            System.out.printf("  t=%-6d offer  %-10s %s%n", payload.getDatumTime(),
                              topic.name(), describe(payload));

            // A quote's outcome has no reporting hook: it returns a MarkResult, and nothing on the
            // actor surfaces one. Reading the counters either side of the call is enough to
            // narrate it, and is better than adding a seam to the production class for the sake
            // of a diagnostic - that is how a diagnostic ends up shaping a contract.
            long acceptedBefore = markAcceptedCount();
            long refusedBefore = markRejectedCount();
            long supersededBefore = markSupersededCount();
            super.onEvent(topic, payload);
            if (payload instanceof Quote) {
                if (markRejectedCount() > refusedBefore) {
                    System.out.println("    quote REFUSED as a mark (priced in superseded units, "
                                       + "or one-sided)");
                } else if (markSupersededCount() > supersededBefore) {
                    System.out.println("    quote superseded by a newer mark already in force");
                } else if (markAcceptedCount() > acceptedBefore) {
                    System.out.println("    quote accepted as the mark");
                }
            }
        }

        @Override
        protected void emit(Position position) {
            if (!failed && PositionUpdate.CORPORATE_ACTION.equals(position.positionPoint())) {
                failed = true;
                System.out.println("    publication FAILS (subscriber unavailable), update kept");
                throw new IllegalStateException("subscriber unavailable");
            }
            super.emit(position);
        }

        @Override
        protected void onNotApplied(IngestionResult result, Datum payload) {
            System.out.println("    " + result.kind() + ": " + result.detail());
            super.onNotApplied(result, payload);
        }

        private static String describe(Datum payload) {
            if (payload instanceof Execution e) {
                return e.eventId() + " " + e.side() + " " + e.quantity() + " @ "
                       + e.price().toPlainString() + " " + e.currency();
            }
            if (payload instanceof CorpAction a) {
                return a.eventId() + " " + a.explanation()
                       + " net=" + a.cashAddend().toPlainString()
                       + " ccy=" + a.cashCurrency()
                       + " ratio=" + a.shareAftUnit() + "-for-" + a.sharePreUnit();
            }
            if (payload instanceof Quote q) {
                return "bid " + q.bidPrice().toPlainString()
                       + " ask " + q.askPrice().toPlainString();
            }
            if (payload instanceof Instrument i) {
                return i.instrumentId() + " settles in " + i.currency()
                       + ", multiplier " + i.multiplier().toPlainString();
            }
            return String.valueOf(payload);
        }
    }

    /**
     * One step per beat, in the order a day would deliver them.
     *
     * <p>Every event is stamped with the tick that carries it, because the bus refuses an acausal
     * publish. The two cases that look like exceptions are not: the held fills are released on the
     * tick they arrived on, by publishing their instrument after them within that same tick, and
     * the ineligible quote is stamped exactly at the split's event time, which is the valuation
     * floor, so it is refused as pre-split pricing without needing to be backdated.
     */
    private static final class Scenario extends AbstractActor {
        private int step;
        static volatile long splitAt;

        Scenario(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            long t = payload.getDatumTime();
            switch (step++) {
                case 0 -> {
                    System.out.println("-- two fills, then the instrument they were waiting for");
                    publish(FILLS, fill("f1", 10L, "50", t));
                    publish(FILLS, fill("f2", 7L, "50", t));
                    publish(INSTRUMENTS, instrument(t));
                }
                case 1 -> {
                    System.out.println("-- a distribution in the wrong currency, then a good one, "
                                       + "then a quote");
                    publish(ACTIONS, distribution("ca-eur", t, "EUR", "100", "0", "100"));
                    publish(ACTIONS, distribution("ca-usd", t, "USD", "100", "15", "85"));
                    publish(QUOTES, quote(t, "60", "62"));
                }
                case 2 -> {
                    System.out.println("-- a 2-for-1 split, then a quote still priced in old units");
                    splitAt = t;
                    publish(ACTIONS, split("ca-split", t));
                    publish(QUOTES, quote(t, "60", "62"));
                }
                case 3 -> {
                    System.out.println("-- a post-split quote, which is eligible");
                    publish(QUOTES, quote(t, "30", "32"));
                }
                default -> { }
            }
        }

        private static Execution fill(String eventId, long qty, String price, long t) {
            return new Execution(ALPHA.key(), t, eventId, "CL", "alpha", "book1", "ibkr",
                                 "BUY", qty, new BigDecimal(price), "USD", "v-" + eventId,
                                 null, null, null, null, null, null, null, null, null);
        }

        private static Instrument instrument(long t) {
            return new Instrument("CL", t, "FUT", "USD", BigDecimal.ONE, 0,
                                  2, "NYMEX", null, "Energy", "Crude", "WTI");
        }

        private static Quote quote(long t, String bid, String ask) {
            return new Quote("CL", t, "feed", "USD", new BigDecimal(bid), new BigDecimal(ask),
                             null, null, null);
        }

        private static CorpAction distribution(String eventId, long t, String ccy,
                                               String gross, String withheld, String net) {
            return new CorpAction(ALPHA.key(), t, eventId, "CA-" + eventId, null, "CL",
                                  "alpha", "book1", "ibkr", "cash distribution",
                                  1L, 1L, 0L, new BigDecimal(net), ccy, ccy, ccy,
                                  new BigDecimal(gross), new BigDecimal(withheld));
        }

        private static CorpAction split(String eventId, long t) {
            return new CorpAction(ALPHA.key(), t, eventId, "CA-" + eventId, null, "CL",
                                  "alpha", "book1", "ibkr", "2-for-1 split",
                                  1L, 2L, 0L, BigDecimal.ZERO, null, null, null, null, null);
        }
    }

    /** Receives published positions, recording the routing key the engine delivered them under. */
    private static final class Capturer extends AbstractActor {
        final List<Position> received = new CopyOnWriteArrayList<>();
        final List<String> routedKeys = new CopyOnWriteArrayList<>();

        Capturer(String name) { super(name); }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (payload instanceof Position p) {
                received.add(p);
                routedKeys.add(p.getDatumKey());
                System.out.printf("    published %4d units as %s at t=%d%n",
                                  p.signedPosition(), p.positionPoint(), p.positionTime());
            }
        }
    }
}
