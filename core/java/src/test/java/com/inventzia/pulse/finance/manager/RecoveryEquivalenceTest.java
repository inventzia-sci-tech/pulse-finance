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

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionSnapshot;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Crash and restart must reach the state uninterrupted processing would have reached.
 *
 * <p>This is the claim the whole recovery design exists to support, and the one that has to be
 * proved before anything relies on live recovery. The shape of every test is the same: run a
 * sequence straight through, run the same sequence with a checkpoint and a restore in the middle,
 * and require the two final states to be <em>identical</em>, not merely close.
 *
 * <p>Identity here means every field of every tracker, the lifecycle state of every event, the
 * incidents, the marks and the reference data. Comparing only positions or only PnL would miss
 * exactly the defects recovery is prone to: a re-admitted fill, a reset baseline, a lost hold.
 */
class RecoveryEquivalenceTest {

    private static final AccountingIdentity CL_ALPHA =
            new AccountingIdentity("alpha", "book1", "CL");
    private static final AccountingIdentity CL_BETA =
            new AccountingIdentity("beta", "book1", "CL");

    private static Instrument cl(long asOf) {
        return TestInstruments.of("CL", asOf, "FUT", "USD", new BigDecimal("1000"), 0,
                              2, "NYMEX", null, "Energy", "Crude", "WTI");
    }

    private static Execution fill(AccountingIdentity id, String eventId, String side, long qty,
                                  String price, long time) {
        return new Execution(id.key(), time, eventId, id.instrumentId(), id.strategyId(),
                             id.portfolioId(), "ibkr", side, qty, new BigDecimal(price), "USD",
                             "v-" + eventId, null, null, null, null, null, null, null, null, null);
    }

    private static Cost charge(String eventId, String amount, long time) {
        return new Cost(CL_ALPHA.key(), time, eventId, "CL", "alpha", "book1", "ibkr",
                        new BigDecimal(amount), "USD", "clearing", null, null, null);
    }

    private static Quote quote(String bid, String ask, long time) {
        return new Quote("CL", time, "feed", "USD", new BigDecimal(bid), new BigDecimal(ask),
                         null, null, "NYMEX");
    }

    /** A representative mixture: reference data, fills on two strategies, a charge, a mark. */
    private static List<Datum> sequence() {
        List<Datum> events = new ArrayList<>();
        events.add(cl(1_000L));
        events.add(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        events.add(fill(CL_BETA, "ev-2", "SELL", 4, "51", 1_150L));
        events.add(charge("fee-1", "25.50", 1_200L));
        events.add(fill(CL_ALPHA, "ev-3", "SELL", 4, "55", 1_250L));
        events.add(quote("60", "62", 1_300L));
        events.add(fill(CL_ALPHA, "ev-4", "BUY", 2, "58", 1_350L));
        return events;
    }

    private static void offer(PositionManager m, Datum d) {
        if (d instanceof Instrument i) m.accept(i);
        else if (d instanceof Execution e) m.accept(e);
        else if (d instanceof Cost c) m.accept(c);
        else if (d instanceof Quote q) m.accept(q);
        else throw new AssertionError("unhandled " + d.getClass());
    }

    /** Everything that must match, as one comparable value. */
    private record Observed(Map<String, PositionSnapshot> accounting,
                            List<String> ledger,
                            List<String> incidents,
                            Map<String, Mark> marks,
                            List<String> instrumentIds) {
        static Observed of(PositionManager m) {
            Map<String, PositionSnapshot> acc = new java.util.TreeMap<>();
            m.trackers().forEach((id, t) -> acc.put(id.key(), t.snapshot()));
            List<String> led = new ArrayList<>();
            for (EventLedger.Entry e : m.ledger().entries()) {
                led.add(e.eventId() + "=" + e.state() + "/" + e.detail());
            }
            List<String> inc = new ArrayList<>();
            for (Quarantine.Entry e : m.quarantine().incidents()) {
                inc.add(e.claimedEventId() + "=" + e.reason());
            }
            List<String> instruments = new ArrayList<>(
                    m.trackers().keySet().stream().map(AccountingIdentity::instrumentId)
                            .distinct().sorted().toList());
            Map<String, Mark> marks = new java.util.TreeMap<>();
            for (String i : List.of("CL")) m.markFor(i).ifPresent(mk -> marks.put(i, mk));
            return new Observed(acc, led, inc, marks, instruments);
        }
    }

    private static PositionManager freshWithJournal(Path dir, String name) {
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(dir.resolve(name)));
        return m;
    }

    // ------------------------------------------------------------------
    // The equivalence claim
    // ------------------------------------------------------------------

    @Test
    void restartingMidSequenceReachesTheSameStateAsRunningStraightThrough(@TempDir Path dir) {
        List<Datum> events = sequence();

        // Uninterrupted.
        PositionManager straight = freshWithJournal(dir, "straight.jsonl");
        events.forEach(d -> offer(straight, d));
        Observed expected = Observed.of(straight);

        // Interrupted after four events, checkpointed, restored, and replayed.
        EventJournal journal = new EventJournal(dir.resolve("crash.jsonl"));
        PositionManager before = new PositionManager();
        before.attachJournal(journal);
        events.subList(0, 4).forEach(d -> offer(before, d));

        ManagerCheckpoint checkpoint = before.checkpoint();
        Path file = dir.resolve("manager.json");
        checkpoint.writeTo(file);

        // The crash: everything in memory is gone. Only the file and the journal survive, and the
        // remaining events are appended to the journal as the feed delivers them.
        events.subList(4, events.size()).forEach(d -> offer(before, d));

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("crash.jsonl")));

        assertThat(Observed.of(restored))
                .as("every tracker field, every event state, every mark, identical")
                .isEqualTo(expected);
    }

    @Test
    void aReleaseHappensAtTheSamePointLiveAndReplayed(@TempDir Path dir) {
        // The measured divergence, as a regression. A held buy, the instrument arriving, a sell
        // and another buy: live gave realised PnL of +50 and a restore gave -50, with identical
        // final quantities. The actor released on instrument arrival while a restore released
        // only after the whole journal had replayed, so the sell met a position in one ordering
        // and an empty tracker in the other.
        //
        // Quantities agreeing is what made it dangerous: anything comparing only positions would
        // have called the two runs equivalent.
        Path jp = dir.resolve("order.jsonl");
        PositionManager live = new PositionManager();
        live.attachJournal(new EventJournal(jp));

        live.accept(fill(CL_ALPHA, "b1", "BUY", 100, "10", 1_100L));      // held: no instrument
        live.accept(cl(1_000L));                                          // releases b1
        live.accept(fill(CL_ALPHA, "s1", "SELL", 100, "10.5", 1_200L));
        live.accept(fill(CL_ALPHA, "b2", "BUY", 100, "11", 1_300L));

        PositionSnapshot expected = live.trackerFor(CL_ALPHA).orElseThrow().snapshot();
        // 100 units sold 0.50 above cost, at CL's multiplier of 1000. The sign is what matters:
        // the sell met the released buy, so the profit is positive.
        assertThat(expected.grossRealizedPnl()).isEqualByComparingTo(new BigDecimal("50000"));

        // Replay the whole journal from nothing.
        EventJournal reader = new EventJournal(jp);
        PositionManager seed = new PositionManager();
        seed.attachJournal(reader);
        ManagerCheckpoint atZero = new ManagerCheckpoint(
                ManagerCheckpoint.CURRENT_VERSION, reader.journalId(), 0L,
                java.util.Map.of(), List.of(), List.of(), List.of(), java.util.Map.of(),
                java.util.Map.of(), List.of(), null, null);
        PositionManager restored = PositionManager.restore(atZero, new EventJournal(jp));

        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().snapshot())
                .as("identical, not merely the same quantity")
                .isEqualTo(expected);
        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().grossRealizedPnl())
                .as("positive, as live: the release happened at the instrument's position both "
                    + "times. Before the fix the restored run reported a loss of the same size")
                .isEqualByComparingTo(new BigDecimal("50000"));
    }

    @Test
    void anOperatorRetryIsReproducedBecauseEveryOfferIsJournalled(@TempDir Path dir) {
        // A retry is an offer, so it is journalled, so replay reaches it at the same point. When
        // the append was skipped for an event already known, an operator retry's application
        // moment existed nowhere in the journal and replay could not reproduce it.
        Path jp = dir.resolve("retry.jsonl");
        PositionManager live = new PositionManager();
        live.attachJournal(new EventJournal(jp));

        // Held for a currency mismatch, which reference data does not clear.
        Execution eur = new Execution(CL_ALPHA.key(), 1_100L, "q1", "CL", "alpha", "book1",
                                      "ibkr", "BUY", 10L, new BigDecimal("50"), "EUR", "v",
                                      null, null, null, null, null, null, null, null, null);
        live.accept(cl(1_000L));
        live.accept(eur);
        live.accept(fill(CL_ALPHA, "b1", "BUY", 5, "10", 1_200L));
        live.retry("q1");                                   // still blocked, but journalled
        PositionSnapshot expected = live.trackerFor(CL_ALPHA).orElseThrow().snapshot();

        EventJournal reader = new EventJournal(jp);
        ManagerCheckpoint atZero = new ManagerCheckpoint(
                ManagerCheckpoint.CURRENT_VERSION, reader.journalId(), 0L,
                java.util.Map.of(), List.of(), List.of(), List.of(), java.util.Map.of(),
                java.util.Map.of(), List.of(), null, null);
        PositionManager restored = PositionManager.restore(atZero, new EventJournal(jp));

        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().snapshot()).isEqualTo(expected);
        assertThat(restored.stateOf("q1")).contains(EventState.HELD);
    }

    @Test
    void incidentsCreatedAfterACheckpointSurviveTheRestart(@TempDir Path dir) {
        // Blank ids returned before the append, and conflicting payloads skipped it because their
        // business id already existed: two incidents live became zero restored.
        Path jp = dir.resolve("inc.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "x1", "BUY", 10, "50", 1_100L));

        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);

        m.accept(fill(CL_ALPHA, "x1", "BUY", 99, "77", 1_100L));         // conflict
        m.accept(new Execution(CL_ALPHA.key(), 1_100L, "   ", "CL", "alpha", "book1", "ibkr",
                               "BUY", 1L, BigDecimal.ONE, "USD", "v",
                               null, null, null, null, null, null, null, null, null));  // blank id
        assertThat(m.quarantine().incidents()).hasSize(2);

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));

        assertThat(restored.quarantine().incidents())
                .as("both, where neither survived before")
                .hasSize(2);
        assertThat(restored.quarantine().hasIncidentFor("x1")).isTrue();
    }

    @Test
    void aBookingOwedAtTheCheckpointIsStillOwedAfterARestart(@TempDir Path dir) {
        // Nothing published it, so it is an unannounced update, and that alone is the obligation:
        // with one published view, "built and failed to send" and "never offered" are the same.
        Path jp = dir.resolve("pend.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));

        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));

        assertThat(restored.unannouncedUpdates()).extracting(PositionUpdate::eventId)
                .containsExactly("ev-1");
        assertThat(restored.stateOf("ev-1")).contains(EventState.BOOKED);
    }

    @Test
    void aVersionThreeEntryThatOwedTheStateIsStillOwed(@TempDir Path dir) throws Exception {
        PositionManager restored = restoreLegacy(dir, 3,
                "{ \"eventId\" : \"ev-1\", \"owesPosition\" : true, \"owesState\" : true }");

        assertThat(restored.unannouncedUpdates()).extracting(PositionUpdate::eventId)
                .containsExactly("ev-1");
        assertThat(restored.stateOf("ev-1")).contains(EventState.BOOKED);
    }

    @Test
    void aVersionThreeEntryThatOwedOnlyThePositionIsCompleted(@TempDir Path dir)
            throws Exception {
        // Its state was delivered and the position view no longer exists, so the event is fully
        // delivered. Left owed, a restore would send the state a second time.
        PositionManager restored = restoreLegacy(dir, 3,
                "{ \"eventId\" : \"ev-1\", \"owesPosition\" : true, \"owesState\" : false }");

        assertThat(restored.unannouncedUpdates()).as("not sent again").isEmpty();
        assertThat(restored.stateOf("ev-1")).contains(EventState.PUBLISHED);
    }

    @Test
    void aVersionOneOrTwoCheckpointWithPendingEntriesIsRefusedNotGuessed(@TempDir Path dir)
            throws Exception {
        // Those versions recorded only that the compact view was owed, never whether the state
        // reached subscribers. Completing the event could lose a point nobody received; keeping it
        // owed could send one twice. Neither is established by the file, so it is refused: a
        // declared compatibility break, since no such file exists outside a test.
        for (int version : new int[]{1, 2}) {
            Path versionDir = Files.createDirectories(dir.resolve("v" + version));
            assertThatThrownBy(() -> restoreLegacy(versionDir, version,
                    "{ \"eventId\" : \"ev-1\", \"position\" : \"{}\" }"))
                    .as("version " + version)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("version " + version)
                    .hasMessageContaining("cannot be established")
                    .hasMessageContaining("compatibility break");
        }
    }

    @Test
    void aVersionTwoCheckpointWithoutPendingEntriesStillReads(@TempDir Path dir) throws Exception {
        // Nothing ambiguous in it: the owed booking is an unannounced update, and stays owed.
        Path jp = dir.resolve("v2.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(file.toFile());
        root.put("version", 2);
        Files.writeString(file, mapper.writeValueAsString(root));

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));

        assertThat(restored.unannouncedUpdates()).extracting(PositionUpdate::eventId)
                .containsExactly("ev-1");
        assertThat(restored.stateOf("ev-1")).contains(EventState.BOOKED);
    }

    @Test
    void aVersionThreeEntryMustStateWhetherItsStateWasOwed(@TempDir Path dir) {
        assertThatThrownBy(() -> restoreLegacy(dir, 3,
                "{ \"eventId\" : \"ev-1\", \"owesPosition\" : true }"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not state owesState");
    }

    @Test
    void aMigrationTouchesOnlyTheEventsItNames(@TempDir Path dir) throws Exception {
        // ev-1 is completed by the legacy entry; ev-2, owed and not named, must stay owed.
        Path jp = dir.resolve("two.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        m.accept(fill(CL_ALPHA, "ev-2", "BUY", 5, "50", 1_200L));
        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        writeLegacy(file, 3,
                "{ \"eventId\" : \"ev-1\", \"owesPosition\" : true, \"owesState\" : false }");

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));

        assertThat(restored.unannouncedUpdates()).extracting(PositionUpdate::eventId)
                .containsExactly("ev-2");
        assertThat(restored.stateOf("ev-1")).contains(EventState.PUBLISHED);
        assertThat(restored.stateOf("ev-2")).contains(EventState.BOOKED);
    }

    /** One owed booking, checkpointed, then rewritten as an older version with one pending entry. */
    private static PositionManager restoreLegacy(Path dir, int version, String pendingEntry)
            throws Exception {
        Path jp = dir.resolve("legacy.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        writeLegacy(file, version, pendingEntry);
        return PositionManager.restore(ManagerCheckpoint.readFrom(file), new EventJournal(jp));
    }

    private static void writeLegacy(Path file, int version, String pendingEntry) throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(file.toFile());
        root.put("version", version);
        root.putArray("pending").add(mapper.readTree(pendingEntry));
        Files.writeString(file, mapper.writeValueAsString(root));
    }

    @Test
    void aBookingReplayPerformedIsOwedToSubscribers(@TempDir Path dir) {
        // Replay books without publishing, and a redelivery of those events is a duplicate that
        // republishes nothing, so without this a restored run is silently ahead of its subscribers.
        Path jp = dir.resolve("owed.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));

        EventJournal reader = new EventJournal(jp);
        ManagerCheckpoint atZero = new ManagerCheckpoint(
                ManagerCheckpoint.CURRENT_VERSION, reader.journalId(), 0L,
                java.util.Map.of(), List.of(), List.of(), List.of(), java.util.Map.of(),
                java.util.Map.of(), List.of(), null, null);
        PositionManager restored = PositionManager.restore(atZero, new EventJournal(jp));

        assertThat(restored.unannouncedUpdates()).extracting(PositionUpdate::eventId)
                .containsExactly("ev-1");
        assertThat(restored.unannouncedUpdates().get(0).positionPoint()).isEqualTo("ID_TRD");
    }

    @Test
    void aHeldEventSurvivesTheRestartAndStillBooksWhenReleased(@TempDir Path dir) {
        // The out-of-order case, across a restart: a fill arrives before its instrument, is held,
        // the manager is checkpointed while it is still held, and the instrument arrives only
        // after the restore. The hold must survive the file and the release must still happen.
        EventJournal journal = new EventJournal(dir.resolve("held.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(journal);
        m.accept(fill(CL_ALPHA, "ev-late", "BUY", 10, "50", 1_100L));
        assertThat(m.stateOf("ev-late")).contains(EventState.HELD);

        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("held.jsonl")));
        assertThat(restored.stateOf("ev-late"))
                .as("the hold survived, with no event id consumed")
                .contains(EventState.HELD);
        assertThat(restored.quarantine().size()).isOne();

        assertThat(restored.accept(cl(1_000L)).appliedCount())
                .as("the instrument releases it, at that point in the sequence")
                .isOne();
        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));
    }

    @Test
    void anAlreadyAppliedEventIsNotCountedTwiceOnReplay(@TempDir Path dir) {
        // The defect recovery is most prone to. The checkpoint is taken AFTER the fill, so replay
        // re-offers it; the kernel's restored applied-event ids are what make it a duplicate.
        EventJournal journal = new EventJournal(dir.resolve("dup.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(journal);
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));

        // A checkpoint whose boundary deliberately predates the fill, as a crash between the
        // journal append and the checkpoint write would leave it.
        ManagerCheckpoint c = m.checkpoint();
        ManagerCheckpoint rewound = c.withJournalPosition(0L);
        Path file = dir.resolve("manager.json");
        rewound.writeTo(file);

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("dup.jsonl")));

        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("10, not 20: the fill was recognised, not re-applied")
                .isEqualByComparingTo(new BigDecimal("10"));
        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().snapshot())
                .isEqualTo(m.trackerFor(CL_ALPHA).orElseThrow().snapshot());
    }

    @Test
    void publishedAndMerelyBookedSurviveSeparately(@TempDir Path dir) {
        // Why the ledger is in the file: without it a restart cannot say which bookings were
        // announced, so nothing knows which subscribers are behind.
        EventJournal journal = new EventJournal(dir.resolve("pub.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(journal);
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        m.accept(fill(CL_ALPHA, "ev-2", "BUY", 1, "50", 1_150L));
        m.markPublished("ev-1");

        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("pub.jsonl")));

        assertThat(restored.stateOf("ev-1")).contains(EventState.PUBLISHED);
        assertThat(restored.stateOf("ev-2")).contains(EventState.BOOKED);
        assertThat(restored.bookedButUnpublished()).extracting(EventLedger.Entry::eventId)
                .as("what a subscriber is missing is still answerable after a restart")
                .containsExactly("ev-2");
    }

    @Test
    void incidentsAndMarksAndProvenanceSurvive(@TempDir Path dir) {
        EventJournal journal = new EventJournal(dir.resolve("state.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(journal);
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 99, "77", 1_100L));   // conflict
        m.accept(quote("60", "62", 1_300L));

        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("state.jsonl")));

        assertThat(restored.quarantine().hasIncidentFor("ev-1"))
                .as("evidence of a conflict is not lost on restart").isTrue();
        assertThat(restored.markFor("CL").orElseThrow().price())
                .isEqualByComparingTo(new BigDecimal("61"));
        assertThat(restored.markFor("CL").orElseThrow().markTime())
                .as("a restored mark is as old as its markTime says").isEqualTo(1_300L);
        assertThat(restored.catalog().specFor("CL").orElseThrow().multiplier())
                .isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(restored.catalog().asOfTimeFor("CL"))
                .as("instrument provenance, not just the projected spec").contains(1_000L);
    }

    @Test
    void aSplitSurvivesARestartAndIsNotAppliedTwice(@TempDir Path dir) {
        // A corporate action is a mutation like any other, so it is journalled, checkpointed and
        // deduplicated the same way. Applying a split twice would double the position silently.
        EventJournal j = new EventJournal(dir.resolve("split.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(j);
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        m.accept(new com.inventzia.pulse.finance.schemas.orderflow.CorpAction(
                CL_ALPHA.key(), 1_200L, "ca-1", "CA-1", null, "CL", "alpha", "book1", "ibkr",
                "2-for-1 split", 1L, 2L, 0L, BigDecimal.ZERO,
                null, null, null, BigDecimal.ZERO, BigDecimal.ZERO));
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("20"));

        // A boundary deliberately before the split, as a crash between appending and
        // checkpointing would leave it: replay re-offers the action.
        ManagerCheckpoint c = m.checkpoint();
        Path file = dir.resolve("manager.json");
        c.withJournalPosition(0L).writeTo(file);

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("split.jsonl")));

        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("20, not 40: the split was recognised, not re-applied")
                .isEqualByComparingTo(new BigDecimal("20"));
        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().snapshot())
                .isEqualTo(m.trackerFor(CL_ALPHA).orElseThrow().snapshot());
    }

    @Test
    void aCashDistributionSurvivesARestartAndIsNotBookedTwice(@TempDir Path dir) {
        // Both accumulators have to come back, and the event has to be recognised on replay: a
        // dividend booked twice would double income and withholding while cash moved twice too,
        // leaving the identity whole and the figures wrong.
        Path jp = dir.resolve("dist.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        m.accept(new com.inventzia.pulse.finance.schemas.orderflow.CorpAction(
                CL_ALPHA.key(), 1_200L, "ca-1", "CA-1", null, "CL", "alpha", "book1", "ibkr",
                "dividend", 1L, 1L, 0L, new BigDecimal("850"),
                "USD", "USD", "USD", new BigDecimal("1000"), new BigDecimal("150")));

        PositionSnapshot expected = m.trackerFor(CL_ALPHA).orElseThrow().snapshot();
        assertThat(expected.cumulativeIncome()).isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(expected.cumulativeWithholding()).isEqualByComparingTo(new BigDecimal("150"));

        // A boundary before the distribution, so replay re-offers it.
        ManagerCheckpoint c = m.checkpoint();
        Path file = dir.resolve("manager.json");
        c.withJournalPosition(0L).writeTo(file);

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));

        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().snapshot())
                .as("identical: income and withholding counted once each")
                .isEqualTo(expected);
        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow()
                        .reconciliationDiscrepancy(new BigDecimal("50")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void bothAccumulatorsRoundTripThroughTheCheckpointFile(@TempDir Path dir) {
        Path jp = dir.resolve("acc.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        m.accept(new com.inventzia.pulse.finance.schemas.orderflow.CorpAction(
                CL_ALPHA.key(), 1_200L, "ca-1", "CA-1", null, "CL", "alpha", "book1", "ibkr",
                "dividend", 1L, 1L, 0L, new BigDecimal("850"),
                "USD", "USD", "USD", new BigDecimal("1000"), new BigDecimal("150")));

        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        ManagerCheckpoint read = ManagerCheckpoint.readFrom(file);

        assertThat(read.version()).isEqualTo(ManagerCheckpoint.CURRENT_VERSION);
        PositionSnapshot snap = read.accounting().get(CL_ALPHA.key());
        assertThat(snap.cumulativeIncome()).isEqualByComparingTo(new BigDecimal("1000"));
        assertThat(snap.cumulativeWithholding()).isEqualByComparingTo(new BigDecimal("150"));
    }

    @Test
    void aVersionOneCheckpointStillReadsWithTheNewTermsAtZero(@TempDir Path dir) throws Exception {
        // Compatibility, and it is safe for a specific reason rather than by convention: terms
        // that did not exist when the file was written could not have been non-zero.
        Path jp = dir.resolve("v1.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);

        // Rewrite as a version-1 file: version 1, and the two accumulators absent entirely.
        String json = Files.readString(file)
                .replace("\"version\" : " + ManagerCheckpoint.CURRENT_VERSION,
                         "\"version\" : 1")
                .replaceAll("\\s*\"cumulativeIncome\" : [^,]+,", "")
                .replaceAll("\\s*\"cumulativeWithholding\" : [^,]+,", "");
        assertThat(json).doesNotContain("cumulativeIncome");
        Files.writeString(file, json);

        ManagerCheckpoint read = ManagerCheckpoint.readFrom(file);
        assertThat(read.version()).isEqualTo(1);
        PositionSnapshot snap = read.accounting().get(CL_ALPHA.key());
        assertThat(snap.cumulativeIncome()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(snap.cumulativeWithholding()).isEqualByComparingTo(BigDecimal.ZERO);

        PositionManager restored = PositionManager.restore(read, new EventJournal(jp));
        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow()
                        .reconciliationDiscrepancy(new BigDecimal("50")))
                .as("and the restored tracker still reconciles")
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aValuationFloorSurvivesARestart(@TempDir Path dir) {
        // Checkpointed for the same reason it exists: a restart must not accept a quote the run
        // before it had ruled out, and the floor outlives the mark it replaced.
        Path jp = dir.resolve("floor.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 100, "50", 1_100L));
        m.accept(new Quote("CL", 1_150L, "feed", "USD", new BigDecimal("50"),
                           new BigDecimal("50"), null, null, null));
        m.accept(new com.inventzia.pulse.finance.schemas.orderflow.CorpAction(
                CL_ALPHA.key(), 1_200L, "ca-1", "CA-1", null, "CL", "alpha", "book1", "ibkr",
                "2-for-1", 1L, 2L, 0L, BigDecimal.ZERO,
                null, null, null, BigDecimal.ZERO, BigDecimal.ZERO));
        assertThat(m.valuationFloorFor("CL")).contains(1_200L);

        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));

        assertThat(restored.valuationFloorFor("CL")).contains(1_200L);
        MarkResult r = restored.accept(new Quote("CL", 1_150L, "feed", "USD",
                                                 new BigDecimal("50"), new BigDecimal("50"),
                                                 null, null, null));
        assertThat(r.kind()).as("the pre-split quote is still ineligible after a restart")
                .isEqualTo(MarkResult.Kind.REJECTED);
        assertThat(restored.markFor("CL")).isEmpty();
    }

    @Test
    void unannouncedUpdatesSurviveARestartWithTheirOwnHistoricalState(@TempDir Path dir) {
        // Two bookings nobody published, checkpointed and restored. Each must still report what
        // it was applied against: reconstructing from the restored tracker gives the final figure
        // twice, which is the defect the capture exists to prevent.
        Path jp = dir.resolve("owed.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        m.accept(fill(CL_ALPHA, "ev-2", "BUY", 7, "50", 1_150L));
        assertThat(m.unannouncedUpdates()).hasSize(2);

        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));

        assertThat(restored.unannouncedUpdates()).hasSize(2);
        assertThat(restored.unannouncedUpdates())
                .extracting(u -> u.snapshot().signedPosition())
                .as("10 then 17, each as it was")
                .containsExactly(new BigDecimal("10"), new BigDecimal("17"));
        assertThat(restored.unannouncedUpdates()).extracting(PositionUpdate::eventId)
                .containsExactly("ev-1", "ev-2");
    }

    @Test
    void aVersionOneCashPayloadHeldInACheckpointStillReadsAsADeclaredBreak(@TempDir Path dir) {
        // The compatibility statement has to hold for payloads embedded in a checkpoint, not only
        // for ones arriving live: the checkpoint retains the payload of every event it keeps, so a
        // version-one cash action can come back through recovery. It must come back refused, under
        // a receipt that still names the break, rather than being readmitted or lost.
        Path jp = dir.resolve("v1cash.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        m.accept(new com.inventzia.pulse.finance.schemas.orderflow.CorpAction(
                CL_ALPHA.key(), 1_200L, "ca-v1", "CA-1", null, "CL", "alpha", "book1", "ibkr",
                "dividend, old format", 1L, 1L, 0L, new BigDecimal("85"),
                null, null, null, null, null));
        assertThat(m.quarantine().isHeld("ca-v1")).isTrue();
        BigDecimal incomeLive = m.trackerFor(CL_ALPHA).orElseThrow().cumulativeIncome();

        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));

        assertThat(restored.quarantine().isHeld("ca-v1"))
                .as("still held, with its payload, after the round trip")
                .isTrue();
        assertThat(restored.quarantine().held()).extracting(Quarantine.Entry::reason)
                .anyMatch(r -> r.contains("version-one corporate-action payload")
                               && r.contains("declared compatibility break"));
        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().cumulativeIncome())
                .as("nothing was booked on either side of the restart")
                .isEqualByComparingTo(incomeLive)
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void anOldFormatCorpActionPayloadReplaysInsteadOfReadingAsCorruption(@TempDir Path dir)
            throws Exception {
        // A journal written before the income and withholding fields existed. Opening it used to
        // fail reporting corruption, which is wrong: the record is complete and decodable once
        // absent amounts mean zero.
        Path jp = dir.resolve("oldfmt.jsonl");
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(jp));
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 100, "50", 1_100L));
        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        m.journal().orElseThrow().close();

        String oldRecord = "{\"typeId\":\"com.inventzia.pulse.finance.schemas.orderflow.CorpAction\","
                + "\"typeVersion\":1,\"payload\":{\"accountingKey\":\"" + CL_ALPHA.key() + "\","
                + "\"eventTime\":1200,\"eventId\":\"ca-old\",\"corporateActionId\":\"CA-1\","
                + "\"instrumentId\":\"CL\",\"strategyId\":\"alpha\",\"portfolioId\":\"book1\","
                + "\"sourceId\":\"ibkr\",\"explanation\":\"2-for-1\",\"sharePreUnit\":1,"
                + "\"shareAftUnit\":2,\"shareAddend\":0,\"cashAddend\":0}}";
        Files.writeString(jp, Files.readString(jp) + oldRecord + "\n");

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));

        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("the old split record replayed")
                .isEqualByComparingTo(new BigDecimal("200"));
        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().cumulativeIncome())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    // ------------------------------------------------------------------
    // The journal's own guarantees
    // ------------------------------------------------------------------

    @Test
    void anOffsetCannotBeReplayedAgainstADifferentJournal(@TempDir Path dir) {
        EventJournal one = new EventJournal(dir.resolve("one.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(one);
        m.accept(cl(1_000L));
        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);

        EventJournal other = new EventJournal(dir.resolve("other.jsonl"));
        assertThatThrownBy(() -> PositionManager.restore(ManagerCheckpoint.readFrom(file), other))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("journal identity mismatch");
    }

    @Test
    void aTornTailIsRepairedSoTheJournalStaysUsable(@TempDir Path dir) throws Exception {
        // Ignoring a torn tail on read was not enough: the bytes stayed, the next append ran on
        // after them, and a partial tail became corruption in the middle. Measured as a
        // successful first recovery followed by a failed second one.
        Path jp = dir.resolve("repair.jsonl");
        EventJournal j = new EventJournal(jp);
        PositionManager m = new PositionManager();
        m.attachJournal(j);
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        Path file = dir.resolve("manager.json");
        m.checkpoint().writeTo(file);
        j.close();

        // The crash: a half-written record with no trailing separator.
        Files.writeString(jp, Files.readString(jp)
                + "{\"typeId\":\"com.inventzia.pulse.finance.schemas.orderfl");

        // First recovery: the torn record is cut away, and the file is left usable.
        PositionManager first = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(jp));
        assertThat(Files.readString(jp))
                .as("repaired on open, not merely skipped on read")
                .doesNotContain("orderfl\"");
        assertThat(Files.readString(jp)).endsWith("\n");

        // And the journal continues: more events, a new checkpoint, a second recovery.
        EventJournal continued = new EventJournal(jp);
        first.attachJournal(continued);
        first.accept(fill(CL_ALPHA, "ev-2", "BUY", 5, "50", 1_200L));
        Path second = dir.resolve("manager2.json");
        first.checkpoint().writeTo(second);

        PositionManager twice = PositionManager.restore(
                ManagerCheckpoint.readFrom(second), new EventJournal(jp));
        assertThat(twice.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("a second recovery succeeds, which it previously did not")
                .isEqualByComparingTo(new BigDecimal("15"));
    }

    @Test
    void aCompleteRecordThatWillNotDecodeIsCorruptionAndRefusesToOpen(@TempDir Path dir)
            throws Exception {
        // The distinction a trailing separator draws. A record that ends with one was fully
        // written, so if it will not decode that is corruption, and appending on top would
        // compound it. Conflating the two would either discard real records or refuse to start
        // over a write that never completed.
        Path jp = dir.resolve("corrupt.jsonl");
        EventJournal j = new EventJournal(jp);
        PositionManager m = new PositionManager();
        m.attachJournal(j);
        m.accept(cl(1_000L));
        j.close();

        Files.writeString(jp, Files.readString(jp) + "{\"not\":\"a datum envelope\"}\n");

        assertThatThrownBy(() -> new EventJournal(jp))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("complete but undecodable");
    }

    @Test
    void aTruncatedFinalRecordIsDiscardedRatherThanFailingTheRestore(@TempDir Path dir)
            throws Exception {
        // A crash can leave a half-written line. That record is an event nobody was told had been
        // accepted, so dropping it is correct; refusing to start would be worse.
        Path jp = dir.resolve("torn.jsonl");
        EventJournal j = new EventJournal(jp);
        PositionManager m = new PositionManager();
        m.attachJournal(j);
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        j.sync();
        j.close();

        String text = Files.readString(jp);
        Files.writeString(jp, text + "{\"typeId\":\"com.inventzia.pulse.finance.schemas.orderfl");

        EventJournal reopened = new EventJournal(jp);
        assertThat(reopened.readFrom(0L))
                .as("the two whole records, and not the torn one")
                .hasSize(2);
    }

    @Test
    void aJournalIsContinuedNotTruncatedOnReopen(@TempDir Path dir) {
        Path jp = dir.resolve("reopen.jsonl");
        EventJournal first = new EventJournal(jp);
        String id = first.journalId();
        PositionManager m = new PositionManager();
        m.attachJournal(first);
        m.accept(cl(1_000L));
        first.close();

        EventJournal second = new EventJournal(jp);
        assertThat(second.journalId()).as("identity survives, so an offset stays meaningful")
                .isEqualTo(id);
        assertThat(second.readFrom(0L)).hasSize(1);
    }

    @Test
    void checkpointingWithoutAJournalIsRefused() {
        assertThatThrownBy(() -> new PositionManager().checkpoint())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("without a journal");
    }

    @Test
    void checkpointingForcesTheReferencedPrefixToDiskBeforeCapturing(@TempDir Path dir) {
        // The ordering contract: sync first, then capture. A checkpoint naming a position beyond
        // the durable one could, after a crash, restore a state referring forward to events the
        // journal no longer holds.
        //
        // An earlier version of this test compared the checkpoint's boundary to the journal's
        // durable position afterwards, which is tautological: both read the same field, so the
        // assertion held whether or not a sync had happened. What actually distinguishes the two
        // is that appending does NOT force, and checkpointing does.
        EventJournal j = new EventJournal(dir.resolve("durable.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(j);
        // A fill with no instrument: held, so nothing is booked and nothing forces the journal.
        // A booked event does force, because its result is announced immediately and an
        // announcement must not outrun durability.
        m.accept(fill(CL_ALPHA, "ev-held", "BUY", 10, "50", 1_100L));

        assertThat(j.durablePosition())
                .as("appending a held event buffers; only a booking crosses the barrier")
                .isLessThan(j.position());

        ManagerCheckpoint c = m.checkpoint();

        assertThat(j.durablePosition())
                .as("checkpoint() forced before it captured")
                .isEqualTo(j.position());
        assertThat(c.journalPosition()).isEqualTo(j.durablePosition());
    }

    @Test
    void aBookedEventIsDurableBeforeItsResultCanBeAnnounced(@TempDir Path dir) {
        // An applied result carries a PositionUpdate and whoever receives it publishes at once,
        // so the journal must already hold the event. Syncing only at checkpoint time protects
        // the checkpoint and nothing announced in between: a host failure could lose an event
        // subscribers had been told about.
        EventJournal j = new EventJournal(dir.resolve("barrier.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(j);
        m.accept(cl(1_000L));

        // Held: nothing booked, so nothing crosses the barrier.
        m.accept(new Execution(CL_BETA.key(), 1_100L, "ev-held", "CL", "beta", "book1", "ibkr",
                               "BUY", 10L, new BigDecimal("50"), "EUR", "v",
                               null, null, null, null, null, null, null, null, null));
        assertThat(j.durablePosition()).isLessThan(j.position());

        // Booked: the result is announceable, so the journal is forced first.
        IngestionResult applied = m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_200L));
        assertThat(applied.wasApplied()).isTrue();
        assertThat(j.durablePosition())
                .as("everything up to and including the booked event is on disk")
                .isEqualTo(j.position());
    }

    @Test
    void anEarlierBoundaryStaysDurableAsTheJournalGrows(@TempDir Path dir) {
        // Whatever a checkpoint referenced remains on disk afterwards, so an old checkpoint stays
        // replayable while the journal continues past it.
        EventJournal j = new EventJournal(dir.resolve("grow.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(j);
        m.accept(cl(1_000L));
        ManagerCheckpoint early = m.checkpoint();

        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));
        m.accept(fill(CL_ALPHA, "ev-2", "BUY", 1, "50", 1_150L));

        assertThat(early.journalPosition()).isLessThanOrEqualTo(j.durablePosition());
        assertThat(j.readFrom(early.journalPosition(), early.journalId()))
                .as("the two later fills, from the earlier boundary")
                .hasSize(2);
    }

    @Test
    void aCheckpointFromAFutureVersionIsRefusedRatherThanMisread(@TempDir Path dir) {
        EventJournal j = new EventJournal(dir.resolve("v.jsonl"));
        PositionManager m = new PositionManager();
        m.attachJournal(j);
        m.accept(cl(1_000L));
        ManagerCheckpoint c = m.checkpoint();

        Path file = dir.resolve("future.json");
        new ManagerCheckpoint(99, c.journalId(), c.journalPosition(), c.accounting(), c.ledger(),
                              c.incidents(), c.instruments(), c.marks(), c.valuationFloors(),
                              c.unannounced(), c.resumedFrom(), c.replacementSlots())
                .writeTo(file);

        assertThatThrownBy(() -> ManagerCheckpoint.readFrom(file))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version 99");
    }
}
