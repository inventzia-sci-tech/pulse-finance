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
        return new Instrument("CL", asOf, "FUT", "USD", new BigDecimal("1000"), 0,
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

        restored.accept(cl(1_000L));
        assertThat(restored.retryAll()).isOne();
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
        ManagerCheckpoint rewound = new ManagerCheckpoint(
                c.version(), c.journalId(), 0L, c.accounting(), c.ledger(), c.incidents(),
                c.instruments(), c.marks(), c.pending());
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
                "2-for-1 split", 1L, 2L, 0L, BigDecimal.ZERO));
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("20"));

        // A boundary deliberately before the split, as a crash between appending and
        // checkpointing would leave it: replay re-offers the action.
        ManagerCheckpoint c = m.checkpoint();
        Path file = dir.resolve("manager.json");
        new ManagerCheckpoint(c.version(), c.journalId(), 0L, c.accounting(), c.ledger(),
                              c.incidents(), c.instruments(), c.marks(), c.pending())
                .writeTo(file);

        PositionManager restored = PositionManager.restore(
                ManagerCheckpoint.readFrom(file), new EventJournal(dir.resolve("split.jsonl")));

        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("20, not 40: the split was recognised, not re-applied")
                .isEqualByComparingTo(new BigDecimal("20"));
        assertThat(restored.trackerFor(CL_ALPHA).orElseThrow().snapshot())
                .isEqualTo(m.trackerFor(CL_ALPHA).orElseThrow().snapshot());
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
        m.accept(cl(1_000L));
        m.accept(fill(CL_ALPHA, "ev-1", "BUY", 10, "50", 1_100L));

        assertThat(j.durablePosition())
                .as("appending buffers; the cost of forcing is paid per boundary, not per record")
                .isLessThan(j.position());

        ManagerCheckpoint c = m.checkpoint();

        assertThat(j.durablePosition())
                .as("checkpoint() forced before it captured")
                .isEqualTo(j.position());
        assertThat(c.journalPosition()).isEqualTo(j.durablePosition());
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
                              c.incidents(), c.instruments(), c.marks(), c.pending())
                .writeTo(file);

        assertThatThrownBy(() -> ManagerCheckpoint.readFrom(file))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version 99");
    }
}
