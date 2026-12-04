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
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionSnapshot;
import com.inventzia.pulse.finance.schemas.PositionState;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * One manager's files for one run, and how a later run resumes from them.
 *
 * <p>Driven through the actor's own lifecycle hooks, {@code onStartUp}, {@code onEvent},
 * {@code onShutDown} and {@code onAbort}, which are what an engine calls; the recorded scenario run
 * does the same with a real engine and run recording around it.
 */
class ManagerStoreTest {

    private static final String NAME = "PositionManager";
    private static final AccountingIdentity ALPHA = new AccountingIdentity("alpha", "book1", "CL");
    private static final Topic<PositionState> STATES = new Topic<>("states", PositionState.class);
    private static final Topic<Instrument> INSTRUMENTS = new Topic<>("instruments", Instrument.class);
    private static final Topic<Execution> FILLS = new Topic<>("fills", Execution.class);
    private static final Topic<Quote> QUOTES = new Topic<>("quotes", Quote.class);

    // ------------------------------------------------------------------
    // The layout
    // ------------------------------------------------------------------

    @Test
    void aFreshRunWritesItsFilesUnderTheManagersOwnFolder(@TempDir Path root) throws Exception {
        Path run = root.resolve("run-1");
        Run r = new Run(ManagerStore.builder(NAME, () -> run).build());
        r.start(1_000L);
        r.offer(INSTRUMENTS, instrument(1_000L));
        r.offer(FILLS, fill("f1", 10, 1_100L));
        r.offer(FILLS, fill("f2", 5, 1_200L));
        r.shutDown(1_300L);

        Path dir = run.resolve(NAME);
        assertThat(r.store.folder()).isEqualTo(dir);
        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files.map(f -> f.getFileName().toString()))
                    .containsExactlyInAnyOrder(NAME + "-checkpoint-start.json",
                                               NAME + "-checkpoint.json",
                                               NAME + "-journal.jsonl",
                                               NAME + "-states.csv");
        }

        ManagerCheckpoint start = ManagerCheckpoint.readFrom(r.store.startCheckpointFile());
        assertThat(start.accounting()).as("a fresh run starts empty").isEmpty();
        assertThat(start.resumedFrom()).as("and from nothing").isNull();

        ManagerCheckpoint last = ManagerCheckpoint.readFrom(r.store.checkpointFile());
        assertThat(last.accounting().get(ALPHA.key()))
                .as("the final checkpoint is the books as they ended")
                .isEqualTo(r.manager.trackerFor(ALPHA).orElseThrow().snapshot());

        assertThat(EventJournal.openReadOnly(r.store.journalFile()).readFrom(0))
                .as("the journal holds this run's inputs").hasSize(3);

        List<List<String>> csv = csv(r.store.statesFile());
        assertThat(csv.get(0)).as("the header is the schema's fields, in order")
                .isEqualTo(StateCsv.header());
        assertThat(csv).hasSize(3);
        int signed = StateCsv.header().indexOf("signedPosition");
        assertThat(csv.subList(1, 3)).extracting(row -> row.get(signed))
                .containsExactly("10", "15");
    }

    @Test
    void aRunFolderHoldsOneRun(@TempDir Path root) {
        Path run = root.resolve("run-1");
        Run first = new Run(ManagerStore.builder(NAME, () -> run).build());
        first.start(1_000L);
        first.shutDown(1_100L);

        Run again = new Run(ManagerStore.builder(NAME, () -> run).build());
        assertThatThrownBy(() -> again.start(2_000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("A run folder holds one run");
    }

    // ------------------------------------------------------------------
    // Resuming
    // ------------------------------------------------------------------

    @Test
    void aResumedRunStartsFromItsPredecessorsFinalStateInAFolderOfItsOwn(@TempDir Path root)
            throws Exception {
        Path run1 = root.resolve("run-1");
        Run first = new Run(ManagerStore.builder(NAME, () -> run1).build());
        first.start(1_000L);
        first.offer(INSTRUMENTS, instrument(1_000L));
        first.offer(FILLS, fill("f1", 10, 1_100L));
        first.offer(FILLS, fill("f2", 5, 1_200L));
        first.shutDown(1_300L);
        PositionSnapshot ended = first.manager.trackerFor(ALPHA).orElseThrow().snapshot();
        String before = digest(run1);

        Path run2 = root.resolve("run-2");
        Run second = new Run(ManagerStore.builder(NAME, () -> run2).resumeFrom(run1).build());
        second.start(5_000L);

        ManagerCheckpoint start = ManagerCheckpoint.readFrom(second.store.startCheckpointFile());
        assertThat(start.accounting().get(ALPHA.key()))
                .as("it starts where the previous run ended").isEqualTo(ended);
        assertThat(start.resumedFrom()).as("and says which run that was")
                .isEqualTo(run1.toAbsolutePath().toString());
        assertThat(EventJournal.openReadOnly(second.store.journalFile()).readFrom(0))
                .as("with an empty journal of its own").isEmpty();

        second.offer(FILLS, fill("f3", 5, 5_100L));
        second.shutDown(5_200L);

        assertThat(second.manager.trackerFor(ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("20"));
        assertThat(EventJournal.openReadOnly(second.store.journalFile()).readFrom(0))
                .as("only this run's input").hasSize(1);
        assertThat(digest(run1)).as("the previous run's folder is read, never changed")
                .isEqualTo(before);
    }

    @Test
    void aCrashedRunResumesFromItsLatestCheckpointPlusItsJournalTail(@TempDir Path root) {
        Path run1 = root.resolve("run-1");
        Run first = new Run(ManagerStore.builder(NAME, () -> run1).checkpointEvery(2).build());
        first.start(1_000L);
        first.offer(INSTRUMENTS, instrument(1_000L));
        first.offer(FILLS, fill("f1", 10, 1_100L));
        first.offer(FILLS, fill("f2", 5, 1_200L));      // second booking: checkpoint
        first.offer(FILLS, fill("f3", 3, 1_300L));      // after it: in the journal only
        // No shutDown: the run crashed here.

        ManagerCheckpoint latest = ManagerCheckpoint.readFrom(first.store.checkpointFile());
        assertThat(latest.accounting().get(ALPHA.key()).signedPosition())
                .as("the latest checkpoint is two bookings in").isEqualByComparingTo("15");

        Path run2 = root.resolve("run-2");
        Run second = new Run(ManagerStore.builder(NAME, () -> run2).resumeFrom(run1).build());

        assertThat(second.manager.trackerFor(ALPHA).orElseThrow().signedPosition())
                .as("and the journal tail brings back the third").isEqualByComparingTo("18");
        assertThat(second.manager.trackerFor(ALPHA).orElseThrow().snapshot())
                .isEqualTo(first.manager.trackerFor(ALPHA).orElseThrow().snapshot());
    }

    @Test
    void everyInstrumentsMarkIsRecoveredWhetherCheckpointedOrOnlyJournalled(@TempDir Path root) {
        // Four instruments, and a crash placed so the latest checkpoint holds one mark of the
        // three that exist: the rest, and a newer mark superseding the checkpointed one, are in
        // the journal tail only. A fourth instrument is held but never quoted, so it must come
        // back unvalued rather than at zero. Recovery is the books AND the valuation as the
        // manager knew them, per instrument, not a common mark time across instruments.
        List<String> ids = List.of("CL", "NG", "GC", "HO");
        Path run1 = root.resolve("run-1");
        Run first = new Run(ManagerStore.builder(NAME, () -> run1).checkpointEvery(3).build());
        first.start(1_000L);
        for (String id : ids) first.offer(INSTRUMENTS, instrument(id, 1_000L));
        first.offer(FILLS, fill(on("HO"), "h1", 1, 1_050L));            // booking 1
        first.offer(FILLS, fill(on("CL"), "c1", 10, 1_100L));           // booking 2
        first.offer(QUOTES, quote("CL", 1_150L, "60", "62"));           // CL marked 61
        first.offer(FILLS, fill(on("NG"), "n1", 5, 1_200L));            // booking 3: checkpoint
        first.offer(QUOTES, quote("NG", 1_250L, "3", "4"));             // journal tail from here
        first.offer(QUOTES, quote("CL", 1_300L, "70", "72"));           // supersedes CL's 61
        first.offer(FILLS, fill(on("GC"), "g1", 2, 1_350L));            // booking 4
        first.offer(QUOTES, quote("GC", 1_400L, "1999", "2001"));
        // Crash: no shutdown.

        ManagerCheckpoint latest = ManagerCheckpoint.readFrom(first.store.checkpointFile());
        assertThat(latest.marks()).as("the checkpoint knew one mark").containsOnlyKeys("CL");
        assertThat(latest.marks().get("CL").markTime()).isEqualTo(1_150L);

        Run second = new Run(ManagerStore.builder(NAME, () -> root.resolve("run-2"))
                .resumeFrom(run1).build());

        for (String id : ids) {
            assertThat(second.manager.markFor(id)).as("the mark of " + id)
                    .isEqualTo(first.manager.markFor(id));
            AccountingIdentity holding = on(id);
            assertThat(second.manager.trackerFor(holding).orElseThrow().snapshot())
                    .as("the books of " + id).isEqualTo(first.manager.trackerFor(holding)
                            .orElseThrow().snapshot());
            assertThat(second.manager.positionStateFor(holding, "ID_MARK", 2_000L, 2_000L))
                    .as("and the valuation of " + id + ", unrealized PnL included")
                    .isEqualTo(first.manager.positionStateFor(holding, "ID_MARK", 2_000L, 2_000L));
        }
        assertThat(second.manager.markFor("CL").orElseThrow().markTime())
                .as("the newer, journalled mark, not the checkpointed one").isEqualTo(1_300L);
        assertThat(second.manager.positionStateFor(on("HO"), "ID_MARK", 2_000L, 2_000L)
                        .orElseThrow().valuationStatus())
                .as("never quoted: unvalued, not valued at zero").isEqualTo("NO_QUOTE");
    }

    @Test
    void aTornLastRecordInThePreviousRunIsSkippedAndLeftAsItWas(@TempDir Path root)
            throws Exception {
        Path run1 = root.resolve("run-1");
        Run first = new Run(ManagerStore.builder(NAME, () -> run1).build());
        first.start(1_000L);
        first.offer(INSTRUMENTS, instrument(1_000L));
        first.offer(FILLS, fill("f1", 10, 1_100L));
        // Crashed mid-write: a record with no separator.
        Files.writeString(first.store.journalFile(), "{\"typeId\":\"com.inv",
                          StandardOpenOption.APPEND);
        String before = digest(run1);

        Path run2 = root.resolve("run-2");
        Run second = new Run(ManagerStore.builder(NAME, () -> run2).resumeFrom(run1).build());

        assertThat(second.manager.trackerFor(ALPHA).orElseThrow().signedPosition())
                .as("every complete record replayed").isEqualByComparingTo("10");
        assertThat(digest(run1)).as("and the torn one not cut away: that folder is not ours")
                .isEqualTo(before);
    }

    @Test
    void resumingNeedsAManagerOfTheSameName(@TempDir Path root) {
        Path run1 = root.resolve("run-1");
        Run first = new Run(ManagerStore.builder(NAME, () -> run1).build());
        first.start(1_000L);
        first.shutDown(1_100L);

        ManagerStore other = ManagerStore.builder("OtherManager", () -> root.resolve("run-2"))
                .resumeFrom(run1).build();
        assertThatThrownBy(other::openManager)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OtherManager");
    }

    @Test
    void anOwedPublicationIsDeliveredOnceByTheResumedRun(@TempDir Path root) throws Exception {
        Path run1 = root.resolve("run-1");
        Run first = new Run(ManagerStore.builder(NAME, () -> run1).build());
        first.actor.failing = true;
        first.start(1_000L);
        first.offer(INSTRUMENTS, instrument(1_000L));
        first.offer(FILLS, fill("f1", 10, 1_100L));
        first.shutDown(1_200L);
        assertThat(csv(first.store.statesFile())).as("nothing reached the bus").hasSize(1);

        Path run2 = root.resolve("run-2");
        Run second = new Run(ManagerStore.builder(NAME, () -> run2).resumeFrom(run1).build());
        second.start(5_000L);
        second.offer(FILLS, fill("f2", 5, 5_100L));
        second.shutDown(5_200L);

        assertThat(second.actor.states).extracting(PositionState::signedPosition)
                .as("the owed point first, under this run's clock, then this run's own")
                .containsExactly(10L, 15L);
        assertThat(second.actor.states.get(0).stateTime()).isEqualTo(1_100L);
        assertThat(second.actor.states.get(0).publicationTime()).isGreaterThanOrEqualTo(5_000L);
        assertThat(second.manager.stateOf("f1")).contains(EventState.PUBLISHED);
        assertThat(csv(second.store.statesFile())).hasSize(3);
    }

    // ------------------------------------------------------------------
    // Durability, and the abort path
    // ------------------------------------------------------------------

    @Test
    void perEventDurabilityForcesEveryBookingToDisk(@TempDir Path root) {
        Run r = new Run(ManagerStore.builder(NAME, () -> root.resolve("run")).build());
        r.start(1_000L);
        r.offer(INSTRUMENTS, instrument(1_000L));
        r.offer(FILLS, fill("f1", 10, 1_100L));

        EventJournal j = r.manager.journal().orElseThrow();
        assertThat(j.durablePosition()).isEqualTo(j.position());
    }

    @Test
    void checkpointDurabilityForcesOnlyAtACheckpoint(@TempDir Path root) {
        Run r = new Run(ManagerStore.builder(NAME, () -> root.resolve("run"))
                .durability(ManagerStore.Durability.AT_CHECKPOINT).build());
        r.start(1_000L);
        r.offer(INSTRUMENTS, instrument(1_000L));
        r.offer(FILLS, fill("f1", 10, 1_100L));

        EventJournal j = r.manager.journal().orElseThrow();
        assertThat(j.durablePosition()).as("booked and announced, not yet forced")
                .isLessThan(j.position());

        r.store.checkpoint();
        assertThat(j.durablePosition()).as("a checkpoint forces it").isEqualTo(j.position());
    }

    @Test
    void anAbortStillWritesTheFinalCheckpoint(@TempDir Path root) {
        Run r = new Run(ManagerStore.builder(NAME, () -> root.resolve("run")).build());
        r.start(1_000L);
        r.offer(INSTRUMENTS, instrument(1_000L));
        r.offer(FILLS, fill("f1", 10, 1_100L));
        r.actor.onAbort();

        assertThat(ManagerCheckpoint.readFrom(r.store.checkpointFile()).accounting()
                        .get(ALPHA.key()).signedPosition())
                .isEqualByComparingTo("10");
    }

    @Test
    void anActorRefusesAStoreThatPersistsADifferentManager(@TempDir Path root) {
        ManagerStore store = ManagerStore.builder(NAME, () -> root).build();
        store.openManager();
        PositionManagerActor actor = new PositionManagerActor(NAME, new PositionManager(), STATES);

        assertThatThrownBy(() -> actor.attachStore(store))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------
    // The CSV
    // ------------------------------------------------------------------

    @Test
    void theCsvIsExactAndSaysAbsentAsEmpty(@TempDir Path root) throws Exception {
        Run r = new Run(ManagerStore.builder(NAME, () -> root.resolve("run")).build());
        r.start(1_000L);
        r.offer(INSTRUMENTS, instrument(1_000L));
        r.offer(FILLS, fill("f1", 3, 1_100L, "33.33"));
        r.shutDown(1_200L);

        List<String> header = StateCsv.header();
        List<String> row = csv(r.store.statesFile()).get(1);
        assertThat(row).hasSameSizeAs(header);
        assertThat(row.get(header.indexOf("markPrice"))).as("no quote yet: absent, not zero")
                .isEmpty();
        assertThat(row.get(header.indexOf("valuationStatus"))).isEqualTo("NO_QUOTE");
        assertThat(new BigDecimal(row.get(header.indexOf("cash"))))
                .as("as published, through no double").isEqualByComparingTo("-99.99");
        assertThat(row.get(header.indexOf("cash"))).doesNotContain("E");
        assertThat(row.get(header.indexOf("accountingKey"))).isEqualTo(ALPHA.key());
    }

    @Test
    void aCellIsQuotedOnlyWhenItMustBe() {
        assertThat(StateCsv.quote("ID_TRD")).isEqualTo("ID_TRD");
        assertThat(StateCsv.quote("a,b")).isEqualTo("\"a,b\"");
        assertThat(StateCsv.quote("say \"hi\"")).isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(StateCsv.quote("two\nlines")).isEqualTo("\"two\nlines\"");
        assertThat(StateCsv.format(null)).isEmpty();
        assertThat(StateCsv.format(new BigDecimal("1E+3"))).isEqualTo("1000");
    }

    // ------------------------------------------------------------------
    // Harness
    // ------------------------------------------------------------------

    /** A store, the manager it opened, and an actor over both, driven as an engine would. */
    private static final class Run {
        final ManagerStore store;
        final PositionManager manager;
        final Capturing actor;

        Run(ManagerStore store) {
            this.store = store;
            this.manager = store.openManager();
            this.actor = new Capturing(manager);
            actor.attachStore(store);
        }

        void start(long at)                            { actor.onStartUp(at); }
        <P extends Datum> void offer(Topic<P> t, P p)  { actor.onEvent(t, p); }
        void shutDown(long at)                         { actor.onShutDown(at); }
    }

    private static final class Capturing extends PositionManagerActor {
        final List<PositionState> states = new ArrayList<>();
        boolean failing;

        Capturing(PositionManager m) { super(NAME, m, STATES); }

        @Override protected void emitState(PositionState s) {
            if (failing) throw new IllegalStateException("state output unavailable");
            states.add(s);
        }
    }

    private static List<List<String>> csv(Path file) throws Exception {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        List<List<String>> rows = new ArrayList<>();
        for (String line : text.split("\r\n")) {
            if (!line.isEmpty()) rows.add(Arrays.asList(line.split(",", -1)));
        }
        return rows;
    }

    /** Every byte of every file under {@code dir}, as one digest. */
    private static String digest(Path dir) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path f : files.filter(Files::isRegularFile).sorted().toList()) {
                md.update(dir.relativize(f).toString().getBytes(StandardCharsets.UTF_8));
                md.update(Files.readAllBytes(f));
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static Instrument instrument(long at) {
        return instrument("CL", at);
    }

    private static Instrument instrument(String id, long at) {
        return TestInstruments.of(id, at, "FUT", "USD", BigDecimal.ONE, 0,
                              2, "NYMEX", null, "Energy", "Crude", "WTI");
    }

    private static AccountingIdentity on(String instrumentId) {
        return new AccountingIdentity("alpha", "book1", instrumentId);
    }

    private static Execution fill(AccountingIdentity id, String eventId, long qty, long at) {
        return new Execution(id.key(), at, eventId, id.instrumentId(), "alpha", "book1", "ibkr",
                             "BUY", qty, new BigDecimal("50"), "USD", "venue-" + eventId,
                             null, null, null, null, null, null, null, null, null);
    }

    private static Quote quote(String id, long at, String bid, String ask) {
        return new Quote(id, at, "feed", "USD", new BigDecimal(bid), new BigDecimal(ask),
                         null, null, null);
    }

    private static Execution fill(String eventId, long qty, long at) {
        return fill(eventId, qty, at, "50");
    }

    private static Execution fill(String eventId, long qty, long at, String price) {
        return new Execution(ALPHA.key(), at, eventId, "CL", "alpha", "book1", "ibkr",
                             "BUY", qty, new BigDecimal(price), "USD", "venue-" + eventId,
                             null, null, null, null, null, null, null, null, null);
    }
}
