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
import com.inventzia.pulse.beacon.core.examples.RunUtils;
import com.inventzia.pulse.beacon.core.gateway.periodic.HeartBeatGateway;
import com.inventzia.pulse.beacon.core.run.RunLayout;
import com.inventzia.pulse.beacon.core.run.RunRecording;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionSnapshot;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.schemas.Position;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.common.EventOutcome;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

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
 * <h2>Where the journal lives, and why it does not start in the run directory</h2>
 *
 * <p>The checkpoint is written into the run directory, and the journal is copied in beside it once
 * the run is over. The journal cannot simply start there: the manager needs it attached before the
 * first event, the run directory does not exist until the engine initialises and reports its
 * operating mode, and {@code RunLayout.createRun} requires a <em>fresh</em> directory, so
 * pre-creating one to stage a journal in would make the run refuse to start. It therefore begins in
 * a staging directory and is moved in afterwards.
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
 *       com.inventzia.pulse.finance.manager.PositionManagerActorEngineRun [outputRoot]
 * </pre>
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
        // Topics
        // ------------------------------------------------------------------
        Topic<HeartBeat> beats = new Topic<>("beats", HeartBeat.class);
        Topic<Instrument> instruments = new Topic<>("reference.instruments", Instrument.class);
        Topic<Execution> fills = new Topic<>("orderflow.fills", Execution.class);
        Topic<CorpAction> actions = new Topic<>("orderflow.actions", CorpAction.class);
        Topic<Quote> quotes = new Topic<>("marketdata.quotes", Quote.class);
        Topic<Position> positions = new Topic<>("finance.positions", Position.class);
        Topic<PositionState> states = new Topic<>("finance.states", PositionState.class);
        Topic<EventOutcome> outcomes = new Topic<>("finance.outcomes", EventOutcome.class);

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

        // The journal starts in a staging directory: the run directory does not exist yet, and it
        // must be fresh when the engine initialises. It is moved into the run afterwards.
        Path staging = Files.createTempDirectory("position-manager-journal");
        PositionManager manager = new PositionManager();
        EventJournal journal = new EventJournal(staging.resolve("journal.jsonl"));
        manager.attachJournal(journal);
        Narrating positionManager =
                new Narrating("PositionManager", manager, positions, states, outcomes);

        Capturer subscriber = new Capturer("Subscriber");

        // ------------------------------------------------------------------
        // Registrations
        // ------------------------------------------------------------------
        engine.registerPublisher(beater, beats, List.of("B"));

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
                       quotes, List.of(INSTRUMENT)),
                Map.of(positions, List.of(ALPHA.key()),
                       states, List.of(ALPHA.key()),
                       outcomes, List.of("PositionManager")),
                true, ActorFailurePolicy.ESSENTIAL);

        engine.registerActor(subscriber,
                Map.of(positions, List.of(ALPHA.key()), states, List.of(ALPHA.key())), Map.of());

        // ------------------------------------------------------------------
        // The run
        // ------------------------------------------------------------------
        RunInfo info;
        RunLayout.RunPaths paths;
        try (RunRecording run = RunRecording.start(APP, engine, START, END,
                "engine:" + engine.name(), 1 << 16, root)) {

            // Every route, so the recording holds the inputs and the published positions alike.
            // The recorder is the only subscriber *sink* on each; the manager and the subscriber
            // are actors, not sinks, so they do not contend for these routes (Stage A).
            run.recordRoute(engine, instruments, List.of(INSTRUMENT));
            run.recordRoute(engine, fills, List.of(ALPHA.key()));
            run.recordRoute(engine, actions, List.of(ALPHA.key()));
            run.recordRoute(engine, quotes, List.of(INSTRUMENT));
            run.recordRoute(engine, positions, List.of(ALPHA.key()));
            // Both output streams, because only the state carries valuation: a point that
            // invalidated its own mark reports it in exactly one place.
            run.recordRoute(engine, states, List.of(ALPHA.key()));
            // The manager's own lifecycle, for the same reason the engine's is recorded: what it
            // declined to do travels no position, so without this it is in the log alone.
            run.recordRoute(engine, outcomes, List.of("PositionManager"));

            // The run's own lifecycle, in the same stream as its data.
            run.recordStatus(engine, beater);

            // Run-scoped threads, so what these log lands in this run's console.log.
            Thread engineThread = run.scoped(engine, "engine");
            engineThread.start();
            RunUtils.awaitStatus(engine, GatewayStatus.STARTED, 5_000);

            paths = run.paths();
            System.out.println("run output: " + (paths == null ? "(not created)" : paths.dir()));

            banner("the run");
            Thread beaterThread = run.scoped(beater, "Beater");
            beaterThread.start();

            engineThread.join(20_000);
            beaterThread.join(5_000);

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
        restart(manager, positionManager, journal, staging, paths);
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
                           + "     (the distribution's first attempt, then the last fill's two "
                           + "outputs)");
        System.out.println("  points still owed    " + actor.owedCount());
        System.out.println("  booked, unpublished  " + m.bookedButUnpublished().size());
        System.out.println("  unannounced updates  " + m.unannouncedUpdates().size());
        // Three refusals, two outcomes: the distribution's was repaired within its tick, and the
        // last fill's was left outstanding on purpose, for the checkpoint to carry.
        check("every refusal was accounted for", actor.publishFailureCount() == 3);
        check("the distribution's publication was repaired",
              m.stateOf("ca-usd").orElseThrow() == EventState.PUBLISHED);
        check("exactly one point is still owed, which is the one left outstanding",
              actor.owedCount() == 1 && m.bookedButUnpublished().size() == 1);

        banner("the published sequence, as the subscriber saw it");
        System.out.println("  accounting  on the bus  point    units  vwap");
        for (Position p : subscriber.received) {
            System.out.printf("  %-11d %-11d %-8s %4d  %s%n",
                              p.positionTime(), p.publicationTime(), p.positionPoint(),
                              p.signedPosition(), p.positionVwap().toPlainString());
        }
        check("a point released a tick after its fill was published under the later time",
              subscriber.received.stream()
                      .anyMatch(p -> p.publicationTime() > p.positionTime()));
        check("and never before the transition it describes",
              subscriber.received.stream()
                      .allMatch(p -> p.publicationTime() >= p.positionTime()));

        banner("the state stream, which is the only one carrying valuation");
        for (PositionState st : subscriber.states) {
            System.out.printf("  t=%-11d %-8s %4d units  %-9s mark %s%n",
                              st.stateTime(), st.positionPoint(), st.signedPosition(),
                              st.valuationStatus(),
                              st.markPrice() == null ? "none" : st.markPrice().toPlainString());
        }
        PositionState splitPoint = subscriber.states.stream()
                .filter(st -> "CACT".equals(st.positionPoint()) && st.signedPosition() == 34L)
                .findFirst().orElse(null);
        check("the split published a state", splitPoint != null);
        check("and it reports NO valuation, because the split changed the unit its mark was in",
              splitPoint != null && "NO_QUOTE".equals(splitPoint.valuationStatus())
              && splitPoint.markPrice() == null);
        check("the sequence is 10, 17, 17, 34",
              subscriber.received.stream().map(Position::signedPosition).toList()
                      .equals(List.of(10L, 17L, 17L, 34L)));
        check("the points are ID_TRD, ID_TRD, CACT, CACT",
              subscriber.received.stream().map(Position::positionPoint).toList()
                      .equals(List.of("ID_TRD", "ID_TRD", "CACT", "CACT")));
        check("every one routed on the accounting identity",
              subscriber.routedKeys.stream().allMatch(k -> k.equals(ALPHA.key())));
    }

    /** Checkpoint into the run directory, bring the journal in beside it, and restore from both. */
    private static void restart(PositionManager m, Narrating actor, EventJournal journal,
                                Path staging, RunLayout.RunPaths paths) throws IOException {
        banner("the restart");
        Path home = paths == null ? staging : paths.dir();
        Path checkpoint = home.resolve("manager-checkpoint.json");
        PositionSnapshot before = m.trackerFor(ALPHA).orElseThrow().snapshot();

        // The scripted last failure is still owed, so the checkpoint has something to carry.
        var owed = actor.pendingForCheckpoint();
        for (ManagerCheckpoint.PendingPublication o : owed) {
            System.out.println("  owed at checkpoint  " + o.eventId()
                               + "  position=" + o.owesPosition() + " state=" + o.owesState());
        }
        check("a publication was still outstanding when the checkpoint was taken",
              owed.size() == 1);
        check("and the checkpoint records WHICH outputs it owes, not just that it owes",
              owed.size() == 1 && owed.get(0).owesPosition() && owed.get(0).owesState());
        check("and the ledger says so rather than reporting it published",
              !m.bookedButUnpublished().isEmpty());

        m.checkpoint(owed).writeTo(checkpoint);
        journal.close();

        Path journalFile = home.resolve("manager-journal.jsonl");
        Files.copy(staging.resolve("journal.jsonl"), journalFile,
                   StandardCopyOption.REPLACE_EXISTING);

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(checkpoint), new EventJournal(journalFile));
        PositionSnapshot after = restored.trackerFor(ALPHA).orElseThrow().snapshot();

        System.out.println("  checkpoint " + checkpoint.getFileName());
        System.out.println("  journal    " + journalFile.getFileName()
                           + "   (" + Files.readAllLines(journalFile).size() + " lines)");
        System.out.println("  before     " + before);
        System.out.println("  after      " + after);
        System.out.println("  floor      " + restored.valuationFloorFor(INSTRUMENT).orElse(null));
        System.out.println("  mark       "
                           + restored.markFor(INSTRUMENT).map(mk -> mk.price().toPlainString())
                                   .orElse("none"));
        System.out.println("  held       " + restored.quarantine().held().size());
        check("every accumulator survived, not just the quantity", after.equals(before));
        check("the floor survived",
              restored.valuationFloorFor(INSTRUMENT).orElse(-1L) == Scenario.splitAt);
        check("the mark survived", restored.markFor(INSTRUMENT)
                .map(mk -> mk.price().compareTo(new BigDecimal("31")) == 0).orElse(false));
        check("the quarantined action survived", restored.quarantine().held().size() == 1);

        // The outstanding publication comes back, and a second RUNNING ENGINE discharges it over
        // both outputs. Adopting into a capturing actor configured for positions alone was what
        // let the recovery delivery gap go unnoticed here: it could not have shown a state
        // obligation being dropped, because it had no state output to drop one from.
        long recoveryStart = Scenario.outstandingFrom + BEAT_PERIOD;
        long recoveryEnd = recoveryStart + BEAT_PERIOD * 4;
        MultiClientEngine recoveryEngine =
                new MultiClientEngine("RecoveryEngine", recoveryStart, recoveryEnd);
        Topic<HeartBeat> beats = new Topic<>("beats", HeartBeat.class);
        Topic<Position> positions = new Topic<>("finance.positions", Position.class);
        Topic<PositionState> states = new Topic<>("finance.states", PositionState.class);
        HeartBeatGateway beat = new HeartBeatGateway("RecoveryBeat", beats, "B", BEAT_PERIOD,
                                                     recoveryStart + 1_000L,
                                                     recoveryStart, recoveryEnd);
        Recovering recovering = new Recovering("PositionManager", restored, positions, states);
        Capturer after2 = new Capturer("RecoverySubscriber");

        recoveryEngine.registerPublisher(beat, beats, List.of("B"));
        recoveryEngine.registerActor(recovering, Map.of(beats, List.of("B")),
                Map.of(positions, List.of(ALPHA.key()), states, List.of(ALPHA.key())), true,
                ActorFailurePolicy.ESSENTIAL);
        recoveryEngine.registerActor(after2,
                Map.of(positions, List.of(ALPHA.key()), states, List.of(ALPHA.key())), Map.of());

        Thread t2 = new Thread(recoveryEngine, "recovery-engine");
        t2.start();
        try {
            RunUtils.awaitStatus(recoveryEngine, GatewayStatus.STARTED, 5_000);
            new Thread(beat, "RecoveryBeat").start();
            t2.join(20_000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }

        System.out.println("  recovered publications " + recovering.adopted);
        check("the outstanding publication was recovered and sent", recovering.adopted == 1);
        check("over BOTH outputs, which is what it owed",
              after2.received.size() == 1 && after2.states.size() == 1);
        check("the position kept the accounting time of the booking it describes",
              after2.received.size() == 1
              && after2.received.get(0).positionTime() == Scenario.outstandingFrom);
        check("and was offered under this run's clock, not the one that failed",
              after2.received.size() == 1
              && after2.received.get(0).publicationTime() >= recoveryStart);
        check("the state carries the same two times",
              after2.states.size() == 1
              && after2.states.get(0).stateTime() == Scenario.outstandingFrom
              && after2.states.get(0).publicationTime() >= recoveryStart);
        check("and nothing is owed afterwards",
              restored.bookedButUnpublished().isEmpty()
              && restored.unannouncedUpdates().isEmpty()
              && recovering.owedCount() == 0);
    }

    /**
     * A fresh actor over the restored books, which discharges what the previous run left owed.
     *
     * <p>Adopts on its first beat rather than before the engine starts, so the points go out on a
     * running bus under a legal publication time, which is the thing recovery has to be able to
     * do.
     */
    private static final class Recovering extends PositionManagerActor {
        int adopted = -1;

        Recovering(String name, PositionManager m, Topic<Position> positions,
                   Topic<PositionState> states) {
            super(name, m, positions, states);
        }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            super.onEvent(topic, payload);
            if (adopted < 0) {
                adopted = adoptRecoveredPublications();
            }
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
        List<Long> recordedPositions = new ArrayList<>();
        int events = 0;
        int statusEvents = 0;
        int recordedStates = 0;
        String mode = "?";
        for (String line : lines) {
            JsonNode n = JSON.readTree(line);
            switch (n.path("kind").asText()) {
                case "header" -> mode = n.path("operatingMode").asText();
                case "event" -> {
                    events++;
                    String topic = n.path("topic").asText();
                    if (topic.equals("finance.positions")) {
                        recordedPositions.add(n.path("payload").path("signedPosition").asLong());
                    } else if (topic.equals("finance.states")) {
                        recordedStates++;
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
        System.out.println("  recorded positions   " + recordedPositions);
        System.out.println("  recorded states      " + recordedStates);
        System.out.println("  manifest             " + paths.manifest().getFileName()
                           + "  runStatus "
                           + JSON.readTree(paths.manifest().toFile()).path("runStatus").asText());
        System.out.println("  console              " + paths.console().getFileName() + "  "
                           + Files.readAllLines(paths.console()).size() + " lines");
        check("the run replayed in compressed time", mode.equals("COMPRESSED_TIME"));
        check("the recording holds the published positions the subscriber saw",
              recordedPositions.equals(
                      subscriber.received.stream().map(Position::signedPosition).toList()));
        check("and the state stream too",
              recordedStates == subscriber.states.size() && recordedStates > 0);
        check("the recording holds the inputs too", events > recordedPositions.size());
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

        Narrating(String name, PositionManager m, Topic<Position> topic,
                  Topic<PositionState> states, Topic<EventOutcome> outcomes) {
            super(name, m, topic, states, outcomes);
        }

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (!unpublished().isEmpty()
                    && unpublished().get(0).positionTime() == payload.getDatumTime()) {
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
        protected void emit(Position position) {
            refuseIfScripted(position.positionPoint(), position.publicationTime());
            super.emit(position);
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
            return new Instrument(INSTRUMENT, t, "FUT", "USD", BigDecimal.ONE, 0,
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

    /** Receives published positions, recording the routing key the engine delivered them under. */
    private static final class Capturer extends AbstractActor {
        final List<Position> received = new CopyOnWriteArrayList<>();
        final List<String> routedKeys = new CopyOnWriteArrayList<>();

        Capturer(String name) { super(name); }

        final List<PositionState> states = new CopyOnWriteArrayList<>();

        @Override
        public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
            if (payload instanceof Position p) {
                received.add(p);
                routedKeys.add(p.getDatumKey());
                System.out.printf("    published %4d units as %-7s accounting t=%d, on the bus "
                                  + "at t=%d%n",
                                  p.signedPosition(), p.positionPoint(), p.positionTime(),
                                  p.publicationTime());
            } else if (payload instanceof PositionState st) {
                states.add(st);
                System.out.printf("      state   %4d units as %-7s valuation %s%n",
                                  st.signedPosition(), st.positionPoint(), st.valuationStatus());
            }
        }
    }
}
