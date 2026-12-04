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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.inventzia.pulse.beacon.core.AbstractActor;
import com.inventzia.pulse.beacon.core.ActorFailurePolicy;
import com.inventzia.pulse.beacon.core.ComponentReporter;
import com.inventzia.pulse.beacon.core.GatewayStatus;
import com.inventzia.pulse.beacon.core.MultiClientEngine;
import com.inventzia.pulse.beacon.core.RunInfo;
import com.inventzia.pulse.beacon.core.Slf4jReporter;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.beacon.core.config.RunConfig;
import com.inventzia.pulse.beacon.core.examples.RunUtils;
import com.inventzia.pulse.beacon.core.gateway.periodic.HeartBeatGateway;
import com.inventzia.pulse.beacon.core.run.RunLayout;
import com.inventzia.pulse.beacon.core.run.RunRecording;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionSnapshot;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.common.EventOutcome;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The end-to-end position-manager scenario as a recorded pulse-beacon run.
 *
 * <p>The same flow as {@code PositionManagerActorEngineTest#oneRunExercisesEveryPathAndSurvives
 * ARestart}, assembled the way a pulse-beacon application is assembled and producing the standard
 * run output: {@code $PULSE_OUTPUT/<tier>/<app>/<runId>/} holding {@code run.json},
 * {@code events.jsonl} and {@code console.log}, with the finance run's own two artifacts beside
 * them. The application name is this class's simple name, so every run of it lands under one
 * folder; the run id is {@link RunLayout#newRunId()}, as for any other beacon run, because a run
 * id has to be unique per run and a class name is not.
 *
 * <p>A deliberate copy of the test rather than a refactoring of it. The test's job is to fail when
 * behaviour changes, so it states expectations and stays silent while they hold; this one's job is
 * to show the sequence and leave a recording behind. Sharing a fixture would make the test's
 * failure messages depend on code that exists for reading.
 *
 * <h2>What is recorded</h2>
 *
 * <p>Every route is tapped, the engine's own status topic included, so {@code events.jsonl} holds
 * the inputs, the published positions and the lifecycle in one ordered stream. That is possible
 * because beacon's one-to-one routing counts subscriber <em>sinks</em>, and an actor is not a sink:
 * the manager and the in-process subscriber coexist with the recorder on the same routes. Keeping
 * that subscriber is what lets the run cross-check its own recording, by comparing the positions
 * read back out of {@code events.jsonl} against the ones a live subscriber actually received.
 *
 * <h2>Where the manager's state lives: its own folder in each run</h2>
 *
 * <p>A {@link ManagerStore} writes {@code <run>/PositionManager/}: the start checkpoint, the latest
 * one, this run's journal and a CSV of every published state. It opens them on the actor's
 * {@code onStartUp}, after the engine has created the run folder, so nothing has to be staged
 * elsewhere and moved in. The restart is then a <em>second recorded run</em>, resuming from the
 * first one's folder into a folder of its own, which is the chain of runs the store is built for.
 *
 * <p>It lives in test sources, beside the test it mirrors. Surefire's default includes are
 * {@code *Test}, {@code Test*}, {@code *Tests} and {@code *TestCase}, and this pom does not
 * override them, so the name keeps it out of the test run: {@code mvn test} compiles this class and
 * never executes it.
 *
 * <p>Run it with:
 * <pre>
 *   mvn -q -f core/java/pom.xml test-compile
 *   mvn -q -f core/java/pom.xml dependency:build-classpath \
 *       -Dmdep.includeScope=test -Dmdep.outputFile=/tmp/cp.txt
 *   java -cp "core/java/target/test-classes:core/java/target/classes:$(cat /tmp/cp.txt)" \
 *       com.inventzia.pulse.finance.manager.PositionManagerActorEngineRun [outputRoot] [config.yaml]
 * </pre>
 *
 * <p>The run configuration defaults to {@code PositionManagerActorEngineRun.yaml} beside this class
 * in test resources, which compresses a day's valuation points into the 99-second window; the
 * resolved configuration is saved in the run folder as {@code config.yaml}.
 *
 * <p>Exits 0 when the run reproduced every expected state and 1 when it did not, so it is usable as
 * a smoke check; the recording and the narration are the point.
 */
public final class PositionManagerActorEngineRun {

    // ------------------------------------------------------------------
    // Generic definitions
    // ------------------------------------------------------------------

    /** The application name: this class, so every run of it collects under one folder. */
    private static final String APP = PositionManagerActorEngineRun.class.getSimpleName();

    private static final ComponentReporter LOG =
            new ComponentReporter("position-manager-run", Slf4jReporter.shared());

    /**
     * A window entirely in the past, so the engine selects COMPRESSED_TIME and the run replays.
     *
     * <p>A real trading session rather than a few thousand millis past the epoch. The unit test
     * this mirrors uses a window starting at 1,000, which is right there: the numbers are
     * arbitrary, small enough to read, and nothing renders them. Here they are recorded and read
     * back as dates, and an epoch-relative window shows up in the viewer as 1970 beside the
     * wall-clock-stamped lifecycle events of the actual run, which reads as corruption rather
     * than as the two clocks it is. Parsed from an instant rather than written as a literal so
     * the date is legible in the source, and fixed rather than relative to today so two runs of
     * this class produce comparable recordings.
     */
    private static final long START =
            Instant.parse("2026-03-02T14:30:00Z").toEpochMilli();   // a Monday, at the open
    private static final long END = START + 99_000L;
    private static final long FIRST_BEAT = START + 2_000L;
    private static final long BEAT_PERIOD = 5_000L;

    private static final String INSTRUMENT = "CL";
    private static final AccountingIdentity ALPHA =
            new AccountingIdentity("alpha", "book1", INSTRUMENT);

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Collected as the run proceeds, so a failure reads in the order it happened. */
    private static final List<String> problems = new ArrayList<>();

    private PositionManagerActorEngineRun() {
    }

    public static void main(String[] args) throws Exception {
        // An explicit root beats $PULSE_OUTPUT, which beats ~/.pulse/runs. Passing it as an
        // argument is usually easier than adding an environment variable to an IDE launch config.
        Path root = args.length > 0 && !args[0].isBlank() ? Path.of(args[0].trim()) : null;

        // ------------------------------------------------------------------
        // Configuration: a file given as the second argument, else the one beside this class
        // ------------------------------------------------------------------
        RunConfig config = args.length > 1 && !args[1].isBlank()
                ? RunConfig.load(Path.of(args[1].trim()))
                : RunConfig.parse(new String(PositionManagerActorEngineRun.class
                        .getResourceAsStream("/PositionManagerActorEngineRun.yaml").readAllBytes(),
                        StandardCharsets.UTF_8));
        PositionServerConfig settings = PositionServerConfig.from(config, "PositionManager");
        config.requireAllClaimed();

        // ------------------------------------------------------------------
        // Topics
        // ------------------------------------------------------------------
        Topic<HeartBeat> beats = new Topic<>("beats", HeartBeat.class);
        Topic<Instrument> instruments = new Topic<>("reference.instruments", Instrument.class);
        Topic<Execution> fills = new Topic<>("orderflow.fills", Execution.class);
        Topic<CorpAction> actions = new Topic<>("orderflow.actions", CorpAction.class);
        Topic<Quote> quotes = new Topic<>("marketdata.quotes", Quote.class);
        Topic<PositionState> states = new Topic<>("finance.states", PositionState.class);
        Topic<EventOutcome> outcomes = new Topic<>("finance.outcomes", EventOutcome.class);
        Topic<HeartBeat> valuation = new Topic<>("finance.valuation", HeartBeat.class);

        // ------------------------------------------------------------------
        // Engine
        // ------------------------------------------------------------------
        MultiClientEngine engine = new MultiClientEngine("Engine", START, END);

        // ------------------------------------------------------------------
        // Gateways and clients
        // ------------------------------------------------------------------
        HeartBeatGateway beater = new HeartBeatGateway(
                "Beater", beats, "B", BEAT_PERIOD, FIRST_BEAT, START, END);

        Scenario source = new Scenario("Scenario", instruments, fills, actions, quotes);

        // The valuation points, as configured: emitted as heartbeats keyed SOD, IDY or EOD.
        ValuationClockGateway clock = new ValuationClockGateway("ValuationClock", valuation,
                ValuationSchedule.of(settings.valuation()), START, END);

        // The run folder does not exist until the engine initialises, so the store asks for it then.
        AtomicReference<RunRecording> recording = new AtomicReference<>();
        ManagerStore store = ManagerStore.builder("PositionManager",
                        () -> recording.get().paths().dir())
                .durability(settings.store().durability())
                .checkpointEvery(settings.store().checkpointEvery())
                .build();
        PositionManager manager = store.openManager();
        Narrating positionManager =
                new Narrating("PositionManager", manager, states, outcomes, settings.failure());
        positionManager.attachStore(store)
                .valuationTopic(valuation)
                .publishOnEveryQuote(settings.valuation().onEveryQuote())
                .checkpointAtEod(settings.store().checkpointAtEod());

        Capturer subscriber = new Capturer("Subscriber");

        // ------------------------------------------------------------------
        // Registrations
        // ------------------------------------------------------------------
        engine.registerPublisher(beater, beats, List.of("B"));
        // After every other source: at equal times the engine dispatches in registration order, so a
        // point is valued after whatever arrived at the same instant (D6 rule 6).
        engine.registerPublisher(clock, valuation, ValuationClockGateway.KEYS);

        engine.registerActor(source,
                Map.of(beats, List.of("B")),
                Map.of(instruments, List.of(INSTRUMENT),
                       fills, List.of(ALPHA.key()),
                       actions, List.of(ALPHA.key()),
                       quotes, List.of(INSTRUMENT)));

        // High priority: the manager must book before anything downstream of it runs. Essential:
        // if its books stop, the run fails rather than carrying on without positions.
        engine.registerActor(positionManager,
                Map.of(instruments, List.of(INSTRUMENT),
                       fills, List.of(ALPHA.key()),
                       actions, List.of(ALPHA.key()),
                       quotes, List.of(INSTRUMENT),
                       valuation, ValuationClockGateway.KEYS),
                Map.of(states, List.of(ALPHA.key()),
                       outcomes, List.of("PositionManager")),
                true, ActorFailurePolicy.ESSENTIAL);

        engine.registerActor(subscriber, Map.of(states, List.of(ALPHA.key())), Map.of());

        // ------------------------------------------------------------------
        // The run
        // ------------------------------------------------------------------
        RunInfo info;
        RunLayout.RunPaths paths;
        try (RunRecording run = RunRecording.start(APP, engine, START, END,
                "engine:" + engine.name(), 1 << 16, root)) {
            recording.set(run);
            run.attachConfig(config);                 // saved resolved, as config.yaml

            // Every route, so the recording holds the inputs and the published positions alike.
            // The recorder is the only subscriber *sink* on each; the manager and the subscriber
            // are actors, not sinks, so they do not contend for these routes (Stage A).
            run.recordRoute(engine, instruments, List.of(INSTRUMENT));
            run.recordRoute(engine, fills, List.of(ALPHA.key()));
            run.recordRoute(engine, actions, List.of(ALPHA.key()));
            run.recordRoute(engine, quotes, List.of(INSTRUMENT));
            run.recordRoute(engine, valuation, ValuationClockGateway.KEYS);
            // The published states, bookings and valuation points alike: the only output, and the
            // only place valuation is reported.
            run.recordRoute(engine, states, List.of(ALPHA.key()));
            // The manager's own lifecycle, for the same reason the engine's is recorded: what it
            // declined to do travels no position, so without this it is in the log alone.
            run.recordRoute(engine, outcomes, List.of("PositionManager"));

            // The run's own lifecycle, in the same stream as its data.
            run.recordStatus(engine, beater, clock);

            // Run-scoped threads, so what these log lands in this run's console.log.
            Thread engineThread = run.scoped(engine, "engine");
            engineThread.start();
            RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);

            paths = run.paths();
            System.out.println("run output: " + (paths == null ? "(not created)" : paths.dir()));

            banner("the run");
            Thread beaterThread = run.scoped(beater, "Beater");
            Thread clockThread = run.scoped(clock, "ValuationClock");
            beaterThread.start();
            clockThread.start();

            engineThread.join(20_000);
            beaterThread.join(5_000);
            clockThread.join(5_000);

            info = engine.runInfo();
            LOG.info("mode=" + info.mode()
                    + " window=[" + info.startTime() + ".." + info.endTime() + "]"
                    + " typeFingerprint=" + info.typeFingerprint()
                    + " providers=" + info.providerIds()
                    + " status=" + engine.status());
        }

        // ------------------------------------------------------------------
        // What the run produced
        // ------------------------------------------------------------------
        check("the engine completed", engine.status() == GatewayStatus.COMPLETE);
        report(manager, positionManager, subscriber);
        valuationPoints(positionManager, store, subscriber, paths);
        restart(manager, store, subscriber, paths, root);
        recording(paths, subscriber);

        banner("result");
        if (paths != null) {
            System.out.println("  run directory " + paths.dir());
            try (var listing = Files.list(paths.dir())) {
                listing.sorted().forEach(f -> System.out.println("    " + f.getFileName()));
            }
        }
        if (problems.isEmpty()) {
            System.out.println("  the run reproduced every expected state");
            System.exit(0);
        }
        problems.forEach(p -> System.out.println("  WRONG: " + p));
        System.exit(1);
    }

    // ------------------------------------------------------------------
    // Reporting
    // ------------------------------------------------------------------

    private static void report(PositionManager m, Narrating actor, Capturer subscriber) {
        banner("the accounting");
        PositionTracker t = m.trackerFor(ALPHA).orElseThrow();
        System.out.println("  position           " + t.signedPosition()
                           + "   (10 + 7 held, doubled by the split, plus a last 5)");
        System.out.println("  cumulative income  " + t.cumulativeIncome());
        System.out.println("  withholding        " + t.cumulativeWithholding());
        System.out.println("  cash               " + t.cash()
                           + "  (850 then 150 paid out, 85 net back from the distribution)");
        System.out.println("  residual at mark 0 " + t.reconciliationDiscrepancy(BigDecimal.ZERO)
                           + "      (the identity, where it is mark-independent)");
        check("position is 39", t.signedPosition().compareTo(new BigDecimal("39")) == 0);
        check("income is 100", t.cumulativeIncome().compareTo(new BigDecimal("100")) == 0);
        check("withholding is 15", t.cumulativeWithholding().compareTo(new BigDecimal("15")) == 0);
        check("cash is -915", t.cash().compareTo(new BigDecimal("-915")) == 0);
        check("the identity holds", t.reconciliationDiscrepancy(BigDecimal.ZERO).signum() == 0);

        banner("valuation");
        System.out.println("  valuation floor    " + m.valuationFloorFor(INSTRUMENT).orElse(null)
                           + "   (the split's event time; quotes at or before it are refused)");
        System.out.println("  quotes accepted    " + actor.markAcceptedCount());
        System.out.println("  quotes refused     " + actor.markRejectedCount()
                           + "       (the one priced in pre-split units)");
        System.out.println("  mark in force      "
                           + m.markFor(INSTRUMENT).map(mk -> mk.price().toPlainString())
                                   .orElse("none")
                           + "      (mid of the post-split 30 / 32)");
        check("the floor is the split's event time",
              m.valuationFloorFor(INSTRUMENT).orElse(-1L) == Scenario.splitAt);
        check("exactly one quote was refused", actor.markRejectedCount() == 1);
        check("the mark is 31", m.markFor(INSTRUMENT)
                .map(mk -> mk.price().compareTo(new BigDecimal("31")) == 0).orElse(false));

        banner("quarantine");
        for (Quarantine.Entry e : m.quarantine().held()) {
            System.out.println("  held  " + e.eventId() + "  " + e.reason());
        }
        check("only the foreign-currency distribution is held",
              m.quarantine().held().size() == 1
              && m.quarantine().held().get(0).eventId().equals("ca-eur"));

        banner("what is owed");
        System.out.println("  publication failures " + actor.publishFailureCount()
                           + "     (the distribution's first attempt, then the last fill's)");
        System.out.println("  points still owed    " + actor.owedCount());
        System.out.println("  booked, unpublished  " + m.bookedButUnpublished().size());
        System.out.println("  unannounced updates  " + m.unannouncedUpdates().size());
        // Two refusals, two outcomes: the distribution's was repaired within its tick, and the
        // last fill's was left outstanding on purpose, for the checkpoint to carry.
        check("every refusal was accounted for", actor.publishFailureCount() == 2);
        check("the distribution's publication was repaired",
              m.stateOf("ca-usd").orElseThrow() == EventState.PUBLISHED);
        check("exactly one point is still owed, which is the one left outstanding",
              actor.owedCount() == 1 && m.bookedButUnpublished().size() == 1);

        banner("the booked sequence, as the subscriber saw it");
        System.out.println("  accounting  on the bus  point    units  vwap");
        for (PositionState p : subscriber.bookings()) {
            System.out.printf("  %-11d %-11d %-8s %4d  %s%n",
                              p.stateTime(), p.publicationTime(), p.positionPoint(),
                              p.signedPosition(), p.positionVwap().toPlainString());
        }
        check("a point released a tick after its fill was published under the later time",
              subscriber.bookings().stream()
                      .anyMatch(p -> p.publicationTime() > p.stateTime()));
        check("and never before the transition it describes",
              subscriber.received.stream()
                      .allMatch(p -> p.publicationTime() >= p.stateTime()));

        banner("every published state, bookings and revaluations, with valuation");
        for (PositionState st : subscriber.received) {
            System.out.printf("  t=%-11d %-8s %4d units  %-9s mark %s%n",
                              st.stateTime(), st.positionPoint(), st.signedPosition(),
                              st.valuationStatus(),
                              st.markPrice() == null ? "none" : st.markPrice().toPlainString());
        }
        PositionState splitPoint = subscriber.received.stream()
                .filter(st -> "CACT".equals(st.positionPoint()) && st.signedPosition() == 34L)
                .findFirst().orElse(null);
        check("the split published a state", splitPoint != null);
        check("and it reports NO valuation, because the split changed the unit its mark was in",
              splitPoint != null && "NO_QUOTE".equals(splitPoint.valuationStatus())
              && splitPoint.markPrice() == null);
        check("the sequence is 10, 17, 17, 34",
              subscriber.bookings().stream().map(PositionState::signedPosition).toList()
                      .equals(List.of(10L, 17L, 17L, 34L)));
        check("the points are ID_TRD, ID_TRD, CACT, CACT",
              subscriber.bookings().stream().map(PositionState::positionPoint).toList()
                      .equals(List.of("ID_TRD", "ID_TRD", "CACT", "CACT")));
        check("every one routed on the accounting identity",
              subscriber.routedKeys.stream().allMatch(k -> k.equals(ALPHA.key())));
    }

    /**
     * Resume in a second recorded run from the folder the first one left, and check the chain.
     *
     * <p>Nothing is checkpointed or copied by hand: the first run's store wrote its final checkpoint
     * at shutdown, and the second run's store reads it, replays nothing past it (the first run ended
     * cleanly), and writes its own folder.
     */
    private static void restart(PositionManager m, ManagerStore store, Capturer subscriber,
                                RunLayout.RunPaths paths, Path root) throws Exception {
        banner("the restart");
        if (paths == null) {
            check("a run directory was created", false);
            return;
        }
        Path run1 = paths.dir();
        System.out.println("  first run's manager folder  " + run1.relativize(store.folder()));
        listFolder(store.folder());

        ManagerCheckpoint last = ManagerCheckpoint.readFrom(store.checkpointFile());
        PositionSnapshot before = m.trackerFor(ALPHA).orElseThrow().snapshot();
        check("the final checkpoint was written at shutdown, and is the books as they ended",
              before.equals(last.accounting().get(ALPHA.key())));
        check("it carries the one publication still owed",
              last.unannounced().size() == 1
              && last.unannounced().get(0).eventTime() == Scenario.outstandingFrom);
        check("the states CSV holds every state that reached the bus",
              store.statesWritten() == subscriber.received.size());
        String firstRun = digest(store.folder());

        // A second engine and a second recording: a new run, with a folder of its own.
        long recoveryStart = Scenario.outstandingFrom + BEAT_PERIOD;
        long recoveryEnd = recoveryStart + BEAT_PERIOD * 4;
        MultiClientEngine recoveryEngine =
                new MultiClientEngine("RecoveryEngine", recoveryStart, recoveryEnd);
        Topic<HeartBeat> beats = new Topic<>("beats", HeartBeat.class);
        Topic<PositionState> states = new Topic<>("finance.states", PositionState.class);
        HeartBeatGateway beat = new HeartBeatGateway("RecoveryBeat", beats, "B", BEAT_PERIOD,
                                                     recoveryStart + 1_000L,
                                                     recoveryStart, recoveryEnd);

        AtomicReference<RunRecording> recording = new AtomicReference<>();
        ManagerStore resumed = ManagerStore.builder(store.name(),
                () -> recording.get().paths().dir()).resumeFrom(run1).build();
        PositionManager restored = resumed.openManager();
        PositionSnapshot after = restored.trackerFor(ALPHA).orElseThrow().snapshot();
        System.out.println("  before     " + before);
        System.out.println("  after      " + after);
        check("every accumulator survived, not just the quantity", after.equals(before));
        check("the floor survived",
              restored.valuationFloorFor(INSTRUMENT).orElse(-1L) == Scenario.splitAt);
        check("the mark survived", restored.markFor(INSTRUMENT)
                .map(mk -> mk.price().compareTo(new BigDecimal("31")) == 0).orElse(false));
        check("the quarantined action survived", restored.quarantine().held().size() == 1);

        PositionManagerActor recovering =
                new PositionManagerActor(store.name(), restored, states).attachStore(resumed);
        Capturer after2 = new Capturer("RecoverySubscriber");
        recoveryEngine.registerPublisher(beat, beats, List.of("B"));
        recoveryEngine.registerActor(recovering, Map.of(beats, List.of("B")),
                Map.of(states, List.of(ALPHA.key())), true, ActorFailurePolicy.ESSENTIAL);
        recoveryEngine.registerActor(after2, Map.of(states, List.of(ALPHA.key())), Map.of());

        RunLayout.RunPaths paths2;
        try (RunRecording run2 = RunRecording.start(APP, recoveryEngine, recoveryStart,
                recoveryEnd, "engine:" + recoveryEngine.name(), 1 << 16, root)) {
            recording.set(run2);
            run2.recordRoute(recoveryEngine, states, List.of(ALPHA.key()));
            run2.recordStatus(recoveryEngine, beat);
            Thread t2 = run2.scoped(recoveryEngine, "recovery-engine");
            t2.start();
            RunUtils.awaitStatus(recoveryEngine, GatewayStatus.STARTED, 5_000);
            paths2 = run2.paths();
            Thread beatThread = run2.scoped(beat, "RecoveryBeat");
            beatThread.start();
            t2.join(20_000);
            beatThread.join(5_000);
        }

        check("the outstanding publication was recovered and sent exactly once",
              after2.received.size() == 1);
        check("it kept the accounting time of the booking it describes",
              after2.received.size() == 1
              && after2.received.get(0).stateTime() == Scenario.outstandingFrom);
        check("and was offered under this run's clock, not the one that failed",
              after2.received.size() == 1
              && after2.received.get(0).publicationTime() >= recoveryStart);
        check("and nothing is owed afterwards",
              restored.bookedButUnpublished().isEmpty()
              && restored.unannouncedUpdates().isEmpty()
              && recovering.owedCount() == 0);

        banner("the chain of runs");
        System.out.println("  second run " + (paths2 == null ? "(not created)" : paths2.dir()));
        if (paths2 == null) {
            check("a second run directory was created", false);
            return;
        }
        System.out.println("  its manager folder  " + paths2.dir().relativize(resumed.folder()));
        listFolder(resumed.folder());
        ManagerCheckpoint start2 = ManagerCheckpoint.readFrom(resumed.startCheckpointFile());
        check("the second run's state is in a folder of its own",
              resumed.folder().startsWith(paths2.dir()) && !paths2.dir().equals(run1));
        check("its start checkpoint is the first run's final state",
              before.equals(start2.accounting().get(ALPHA.key())));
        check("and names the run it resumed from",
              run1.toAbsolutePath().toString().equals(start2.resumedFrom()));
        check("the first run's folder was read and left exactly as it was",
              firstRun.equals(digest(store.folder())));
    }

    private static void listFolder(Path folder) throws IOException {
        try (var listing = Files.list(folder)) {
            listing.sorted().forEach(f -> {
                try {
                    System.out.printf("    %-40s %6d bytes%n", f.getFileName(), Files.size(f));
                } catch (IOException e) {
                    System.out.println("    " + f.getFileName());
                }
            });
        }
    }

    /** Every byte of every file under {@code dir}, as one digest. */
    private static String digest(Path dir) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (var files = Files.walk(dir)) {
            for (Path f : files.filter(Files::isRegularFile).sorted().toList()) {
                md.update(dir.relativize(f).toString().getBytes(StandardCharsets.UTF_8));
                md.update(Files.readAllBytes(f));
            }
        }
        return java.util.HexFormat.of().formatHex(md.digest());
    }

    private static boolean isValuationPoint(String positionPoint) {
        return "SOD".equals(positionPoint) || "IDY".equals(positionPoint)
               || "EOD".equals(positionPoint);
    }

    /**
     * The configured valuation points: a day compressed into the window, each valuing the position
     * at one common time at the latest mark known then.
     */
    private static void valuationPoints(Narrating actor, ManagerStore store, Capturer subscriber,
                                        RunLayout.RunPaths paths) throws IOException {
        banner("valuation points, as configured");
        System.out.println("  point  at          units  valuation  mark   mark time");
        for (PositionState st : subscriber.points()) {
            System.out.printf("  %-6s %-11d %5d  %-9s  %-6s %s%n", st.positionPoint(),
                              st.stateTime(), st.signedPosition(), st.valuationStatus(),
                              st.markPrice() == null ? "-" : st.markPrice().toPlainString(),
                              st.markTime() == null ? "-" : st.markTime());
        }
        List<PositionState> points = subscriber.points();
        check("four points: SOD, two intraday, EOD", actor.valuationPointCount() == 4
              && points.stream().map(PositionState::positionPoint).toList()
                       .equals(List.of("SOD", "IDY", "IDY", "EOD")));
        check("at the configured times",
              points.stream().map(PositionState::stateTime).toList().equals(List.of(
                      START + 9_000L, START + 15_000L, START + 30_000L, START + 40_000L)));
        check("SOD: the released 17 units, and nothing quoted yet",
              points.size() == 4 && points.get(0).signedPosition() == 17L
              && "NO_QUOTE".equals(points.get(0).valuationStatus()));
        check("the first intraday point: 17 units at the latest mark, 61",
              points.size() == 4 && points.get(1).signedPosition() == 17L
              && points.get(1).markPrice() != null
              && points.get(1).markPrice().compareTo(new BigDecimal("61")) == 0);
        check("the second: 39 units at the post-split mark, 31, with that mark's own time",
              points.size() == 4 && points.get(2).signedPosition() == 39L
              && points.get(2).markPrice() != null
              && points.get(2).markPrice().compareTo(new BigDecimal("31")) == 0
              && points.get(2).markTime() != null && points.get(2).markTime() < START + 30_000L);
        check("EOD: 39 units at 31",
              points.size() == 4 && points.get(3).signedPosition() == 39L
              && points.get(3).markPrice() != null
              && points.get(3).markPrice().compareTo(new BigDecimal("31")) == 0);
        check("no state was published per quote: onEveryQuote is off",
              subscriber.received.stream().noneMatch(st -> "ID_MARK".equals(st.positionPoint())));
        check("the end of day wrote a checkpoint: start, EOD and shutdown",
              store.checkpointsWritten() == 3);
        if (paths != null) {
            Path configFile = paths.dir().resolve(RunRecording.CONFIG_FILE);
            String saved = Files.exists(configFile) ? Files.readString(configFile) : "";
            System.out.println("  " + RunRecording.CONFIG_FILE + "  "
                               + (saved.isEmpty() ? "(missing)" : saved.lines().count() + " lines"));
            check("the run folder saved the configuration it used",
                  saved.contains("sod: \"14:30:09Z\"") && saved.contains("intraday: \"PT15S\""));
            check("resolved: with the defaults the file never mentioned",
                  saved.contains("checkpointEvery: 0") && saved.contains("resumeFrom: null"));
        }
    }

    /**
     * Read the recording back and check it against what the live subscriber saw.
     *
     * <p>The reason to keep both: a recording that agrees with the subscriber is evidence the run
     * recorded what happened, where either one alone is only evidence about itself.
     */
    private static void recording(RunLayout.RunPaths paths, Capturer subscriber) throws IOException {
        banner("the recording");
        if (paths == null) {
            check("a run directory was created", false);
            return;
        }
        List<String> lines = Files.readAllLines(paths.events());
        List<Long> recordedStates = new ArrayList<>();
        int events = 0;
        int statusEvents = 0;
        String mode = "?";
        for (String line : lines) {
            JsonNode n = JSON.readTree(line);
            switch (n.path("kind").asText()) {
                case "header" -> mode = n.path("operatingMode").asText();
                case "event" -> {
                    events++;
                    String topic = n.path("topic").asText();
                    if (topic.equals("finance.states")) {
                        recordedStates.add(n.path("payload").path("signedPosition").asLong());
                    } else if (topic.startsWith("engine.")) {
                        statusEvents++;
                    }
                }
                default -> { }
            }
        }
        System.out.println("  " + paths.events().getFileName() + "  " + lines.size()
                           + " lines, " + events + " events, mode " + mode);
        System.out.println("  status events        " + statusEvents);
        System.out.println("  recorded states      " + recordedStates);
        System.out.println("  manifest             " + paths.manifest().getFileName()
                           + "  runStatus "
                           + JSON.readTree(paths.manifest().toFile()).path("runStatus").asText());
        System.out.println("  console              " + paths.console().getFileName() + "  "
                           + Files.readAllLines(paths.console()).size() + " lines");
        check("the run replayed in compressed time", mode.equals("COMPRESSED_TIME"));
        check("the recording holds the published states the subscriber saw, in order",
              !recordedStates.isEmpty() && recordedStates.equals(
                      subscriber.received.stream().map(PositionState::signedPosition).toList()));
        check("the recording holds the inputs too", events > recordedStates.size());
        check("the manifest was finalized as completed",
              JSON.readTree(paths.manifest().toFile()).path("runStatus").asText()
                      .equals("completed"));
    }

    private static void banner(String title) {
        System.out.println();
        System.out.println("== " + title + " " + "=".repeat(Math.max(0, 70 - title.length())));
    }

    private static void check(String what, boolean held) {
        System.out.println((held ? "  ok   " : "  WRONG ") + what);
        if (!held) problems.add(what);
    }

    // ------------------------------------------------------------------
    // Clients
    // ------------------------------------------------------------------

    /**
     * The manager, narrating each offer's outcome, and failing one publication on purpose.
     *
     * <p>The failure is arranged on the distribution because another event follows it within that
     * same tick: the bus refuses a publish stamped before the current simulation time, so a
     * republication is only possible while the tick carrying the update is still current.
     */
    private static final class Narrating extends PositionManagerActor {
        private boolean failed;

        Narrating(String name, PositionManager m, Topic<PositionState> states,
                  Topic<EventOutcome> outcomes, FailurePolicy failure) {
            super(name, m, states, outcomes, failure);
        }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (!unpublished().isEmpty()
                    && unpublished().get(0).stateTime() == payload.getDatumTime()) {
                System.out.println("    repairing " + unpublished().size()
                                   + " unpublished update(s) on the live bus");
                republishUnpublished();
            }
            System.out.printf("  t=%-6d offer  %-22s %s%n", payload.getDatumTime(),
                              topic.name(), describe(payload));

            // A quote's outcome has no reporting hook: it returns a MarkResult, and nothing on the
            // actor surfaces one. Reading the counters either side of the call narrates it, and is
            // better than adding a seam to the production class for a diagnostic's sake, which is
            // how a diagnostic ends up shaping a contract.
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
        protected void emitState(PositionState state) {
            refuseIfScripted(state.positionPoint(), state.publicationTime());
            super.emitState(state);
        }

        /**
         * Two scripted refusals: one repaired within its tick, one left outstanding on purpose so
         * the checkpoint has something to carry and the restart has something to recover.
         */
        private void refuseIfScripted(String positionPoint, long publishedAt) {
            if (isValuationPoint(positionPoint)) {
                return;                  // the script refuses bookings only; points go out
            }
            if (publishedAt >= Scenario.outstandingFrom) {
                System.out.println("    publication FAILS and is left outstanding");
                throw new IllegalStateException("subscriber unavailable");
            }
            if (!failed && PositionUpdate.CORPORATE_ACTION.equals(positionPoint)) {
                failed = true;
                System.out.println("    publication FAILS (subscriber unavailable), point kept");
                throw new IllegalStateException("subscriber unavailable");
            }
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
                       + ", point value " + com.inventzia.pulse.finance.reference.InstrumentCatalog.pointValue(i).toPlainString();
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
        private final Topic<Instrument> instruments;
        private final Topic<Execution> fills;
        private final Topic<CorpAction> actions;
        private final Topic<Quote> quotes;
        private int step;
        static volatile long splitAt;
        static volatile long outstandingFrom = Long.MAX_VALUE;

        Scenario(String name, Topic<Instrument> instruments, Topic<Execution> fills,
                 Topic<CorpAction> actions, Topic<Quote> quotes) {
            super(name);
            this.instruments = instruments;
            this.fills = fills;
            this.actions = actions;
            this.quotes = quotes;
        }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            long t = payload.getDatumTime();
            switch (step++) {
                case 0 -> {
                    System.out.println("-- two fills, before anything describes the instrument");
                    publish(fills, fill("f1", 10L, "50", t));
                    publish(fills, fill("f2", 7L, "50", t));
                }
                case 1 -> {
                    // A tick later, which is the case that could not be published at all while
                    // the accounting and bus times were one field.
                    System.out.println("-- the instrument, a tick later: both fills release");
                    publish(instruments, instrument(t));
                }
                case 2 -> {
                    System.out.println("-- a distribution in the wrong currency, then a good one, "
                                       + "then a quote");
                    publish(actions, distribution("ca-eur", t, "EUR", "100", "0", "100"));
                    publish(actions, distribution("ca-usd", t, "USD", "100", "15", "85"));
                    publish(quotes, quote(t, "60", "62"));
                }
                case 3 -> {
                    System.out.println("-- a 2-for-1 split, then a quote still in the old units");
                    splitAt = t;
                    publish(actions, split("ca-split", t));
                    publish(quotes, quote(t, "60", "62"));
                }
                case 4 -> {
                    System.out.println("-- a post-split quote, which is eligible");
                    publish(quotes, quote(t, "30", "32"));
                }
                case 5 -> {
                    System.out.println("-- a last fill whose publication fails and is left "
                                       + "outstanding, to be recovered after the restart");
                    outstandingFrom = t;
                    publish(fills, fill("f3", 5L, "30", t));
                }
                default -> { }
            }
        }

        private static Execution fill(String eventId, long qty, String price, long t) {
            return new Execution(ALPHA.key(), t, eventId, INSTRUMENT, "alpha", "book1", "ibkr",
                                 "BUY", qty, new BigDecimal(price), "USD", "v-" + eventId,
                                 null, null, null, null, null, null, null, null, null);
        }

        private static Instrument instrument(long t) {
            return TestInstruments.of(INSTRUMENT, t, "FUT", "USD", BigDecimal.ONE, 0,
                                  2, "NYMEX", null, "Energy", "Crude", "WTI");
        }

        private static Quote quote(long t, String bid, String ask) {
            return new Quote(INSTRUMENT, t, "feed", "USD", new BigDecimal(bid),
                             new BigDecimal(ask), null, null, null);
        }

        private static CorpAction distribution(String eventId, long t, String ccy,
                                               String gross, String withheld, String net) {
            return new CorpAction(ALPHA.key(), t, eventId, "CA-" + eventId, null, INSTRUMENT,
                                  "alpha", "book1", "ibkr", "cash distribution",
                                  1L, 1L, 0L, new BigDecimal(net), ccy, ccy, ccy,
                                  new BigDecimal(gross), new BigDecimal(withheld));
        }

        private static CorpAction split(String eventId, long t) {
            return new CorpAction(ALPHA.key(), t, eventId, "CA-" + eventId, null, INSTRUMENT,
                                  "alpha", "book1", "ibkr", "2-for-1 split",
                                  1L, 2L, 0L, BigDecimal.ZERO, null, null, null, null, null);
        }
    }

    /** Receives published states, recording the routing key the engine delivered them under. */
    private static final class Capturer extends AbstractActor {
        final List<PositionState> received = new CopyOnWriteArrayList<>();
        final List<String> routedKeys = new CopyOnWriteArrayList<>();

        Capturer(String name) { super(name); }

        /** The booking points, without revaluations and scheduled valuation points. */
        List<PositionState> bookings() {
            return received.stream()
                    .filter(st -> !"ID_MARK".equals(st.positionPoint())
                                  && !isValuationPoint(st.positionPoint()))
                    .toList();
        }

        /** The scheduled valuation points, in order. */
        List<PositionState> points() {
            return received.stream().filter(st -> isValuationPoint(st.positionPoint())).toList();
        }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (payload instanceof PositionState st) {
                received.add(st);
                routedKeys.add(st.getDatumKey());
                System.out.printf("    published %4d units as %-7s accounting t=%d, on the bus "
                                  + "at t=%d, valuation %s%n",
                                  st.signedPosition(), st.positionPoint(), st.stateTime(),
                                  st.publicationTime(), st.valuationStatus());
            }
        }
    }
}
