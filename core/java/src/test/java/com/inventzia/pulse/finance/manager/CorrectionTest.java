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
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.PositionSnapshot;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.marketdata.Quote;
import com.inventzia.pulse.finance.schemas.orderflow.CorpAction;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Corrections by replay with exclusion (D7).
 *
 * <p>Every case is checked against a reference: a manager that never saw the voided event, or saw
 * the corrected one in its place from the start. The comparison is the whole tracker snapshot,
 * cash, quantity, notional, realized PnL, fees, income, withholding and the applied event ids, so
 * "the position is back to 10" cannot pass while the PnL allocation is wrong.
 */
class CorrectionTest {

    private static final AccountingIdentity CL = new AccountingIdentity("alpha", "book1", "CL");

    // ------------------------------------------------------------------
    // Trades
    // ------------------------------------------------------------------

    @Test
    void bustingAFillThatLaterFillsBuiltOnIsAsIfItNeverHappened() {
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100), buy("f2", 5, "60", 1_200),
                                  sell("f3", 8, "70", 1_300), cost("c1", "2", 1_350));

        IngestionResult r = m.accept(voidOf("v1", "f2", Execution.TYPE_ID, null, 1_400));

        assertThat(r.wasApplied()).isTrue();
        assertThat(r.update().positionPoint()).isEqualTo("COR-TRD");
        PositionManager never = books(cl(), buy("f1", 10, "50", 1_100), sell("f3", 8, "70", 1_300),
                                      cost("c1", "2", 1_350));
        assertThat(snap(m)).isEqualTo(snap(never));

        // What the shortcut would have produced instead: an opposite-side trade at the voided
        // price leaves the same quantity and different realized PnL, with consistent books.
        PositionManager shortcut = books(cl(), buy("f1", 10, "50", 1_100),
                                         buy("f2", 5, "60", 1_200), sell("f3", 8, "70", 1_300),
                                         cost("c1", "2", 1_350), sell("x", 5, "60", 1_400));
        assertThat(snap(shortcut).signedPosition()).isEqualByComparingTo(snap(m).signedPosition());
        assertThat(snap(shortcut).grossRealizedPnl())
                .isNotEqualByComparingTo(snap(m).grossRealizedPnl());
    }

    @Test
    void aCorrectedFillTakesThePlaceOfTheOneItCorrects() {
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100), sell("f2", 4, "60", 1_200),
                                  buy("f3", 3, "55", 1_300),
                                  voidOf("v1", "f1", Execution.TYPE_ID, "f1b", 1_400));
        IngestionResult r = m.accept(buy("f1b", 10, "52", 1_500));

        assertThat(r.update().positionPoint()).as("the replacement is the correction").isEqualTo("COR-TRD");
        PositionManager truth = books(cl(), buy("f1b", 10, "52", 1_500), sell("f2", 4, "60", 1_200),
                                      buy("f3", 3, "55", 1_300));
        assertThat(snap(m)).as("as if the corrected fill had been booked in the original's place")
                .isEqualTo(snap(truth));

        // And the place matters: booked where it arrived, the sell would have realized against a
        // different cost basis.
        PositionManager appended = books(cl(), sell("f2", 4, "60", 1_200),
                                         buy("f3", 3, "55", 1_300), buy("f1b", 10, "52", 1_500));
        assertThat(snap(appended).grossRealizedPnl())
                .isNotEqualByComparingTo(snap(truth).grossRealizedPnl());
    }

    @Test
    void aReplacementThatArrivedBeforeItsVoidIsMovedIntoPlace() {
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100), sell("f2", 4, "60", 1_200),
                                  buy("f3", 3, "55", 1_300), buy("f1b", 10, "52", 1_350));
        m.accept(voidOf("v1", "f1", Execution.TYPE_ID, "f1b", 1_400));

        PositionManager truth = books(cl(), buy("f1b", 10, "52", 1_350), sell("f2", 4, "60", 1_200),
                                      buy("f3", 3, "55", 1_300));
        assertThat(snap(m)).isEqualTo(snap(truth));
    }

    // ------------------------------------------------------------------
    // Charges, distributions, splits
    // ------------------------------------------------------------------

    @Test
    void voidingAChargeReversesItsFee() {
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100), cost("c1", "3.75", 1_200));
        IngestionResult r = m.accept(voidOf("v1", "c1", Cost.TYPE_ID, null, 1_300));

        assertThat(r.update().positionPoint()).isEqualTo("COR-CASHFLOW");
        assertThat(snap(m)).isEqualTo(snap(books(cl(), buy("f1", 10, "50", 1_100))));
        assertThat(snap(m).cumulativeFees()).isEqualByComparingTo("0");
    }

    @Test
    void voidingADistributionReversesIncomeAndWithholding() {
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100),
                                  dividend("d1", "100", "15", 1_200), buy("f2", 2, "51", 1_300));
        IngestionResult r = m.accept(voidOf("v1", "d1", CorpAction.TYPE_ID, null, 1_400));

        assertThat(r.update().positionPoint()).isEqualTo("COR-CACT");
        assertThat(snap(m)).isEqualTo(snap(books(cl(), buy("f1", 10, "50", 1_100),
                                                 buy("f2", 2, "51", 1_300))));
        assertThat(snap(m).cumulativeIncome()).isEqualByComparingTo("0");
        assertThat(snap(m).cumulativeWithholding()).isEqualByComparingTo("0");
    }

    @Test
    void voidingASplitThatNeverHappenedKeepsTheMarketsMark() {
        // The quotes follow the market, not the books: if the split never happened, the quotes
        // after it are in the units the restored position is in, so the mark stays.
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100), split("s1", 1, 2, 1_200),
                                  quote("60", "62", 1_300));
        m.accept(voidOf("v1", "s1", CorpAction.TYPE_ID, null, 1_400));

        assertThat(snap(m)).isEqualTo(snap(books(cl(), buy("f1", 10, "50", 1_100))));
        assertThat(m.valuationFloorFor("CL")).as("no split left to set one").isEmpty();
        assertThat(m.markFor("CL")).hasValueSatisfying(
                mark -> assertThat(mark.price()).isEqualByComparingTo("61"));
    }

    @Test
    void aReplacementSplitEffectiveAfterTheMarkWithdrawsIt() {
        // The ratio and the date were wrong. The replacement takes effect after the mark was
        // taken, so that mark is in pre-split units for the new position, and it goes.
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100), split("s1", 1, 2, 1_200),
                                  quote("30", "32", 1_300),
                                  voidOf("v1", "s1", CorpAction.TYPE_ID, "s2", 1_400));
        m.accept(split("s2", 1, 3, 1_500));

        assertThat(snap(m)).isEqualTo(snap(books(cl(), buy("f1", 10, "50", 1_100),
                                                 split("s2", 1, 3, 1_500))));
        assertThat(snap(m).signedPosition()).isEqualByComparingTo("30");
        assertThat(m.valuationFloorFor("CL")).contains(1_500L);
        assertThat(m.markFor("CL")).as("taken before the effective split").isEmpty();
    }

    @Test
    void aReplacementSplitEffectiveEarlierKeepsALaterMarkAndLowersTheFloor() {
        // The split happened at 1200, not 1500. The quote at 1600 was taken after both, so it is
        // in post-split units and stays; the floor follows the split that is in the books.
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100), split("s1", 1, 2, 1_500),
                                  quote("30", "32", 1_600),
                                  voidOf("v1", "s1", CorpAction.TYPE_ID, "s2", 1_700));
        m.accept(split("s2", 1, 2, 1_200));

        assertThat(snap(m).signedPosition()).isEqualByComparingTo("20");
        assertThat(m.valuationFloorFor("CL")).as("the voided split's floor is gone").contains(1_200L);
        assertThat(m.markFor("CL")).hasValueSatisfying(
                mark -> assertThat(mark.price()).isEqualByComparingTo("31"));
    }

    // ------------------------------------------------------------------
    // Targets that were never booked
    // ------------------------------------------------------------------

    @Test
    void aVoidForAHeldEventVoidsItWithoutBookingAnything() {
        PositionManager m = new PositionManager();
        m.accept(buy("f1", 10, "50", 1_100));                       // held: no instrument yet
        IngestionResult r = m.accept(voidOf("v1", "f1", Execution.TYPE_ID, null, 1_200));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.VOIDED);
        assertThat(m.stateOf("f1")).contains(EventState.VOIDED);
        assertThat(m.quarantine().isHeld("f1")).isFalse();
        m.accept(cl());
        assertThat(m.trackerFor(CL)).as("the instrument releases nothing").isEmpty();
    }

    @Test
    void aVoidArrivingBeforeItsTargetCancelsTheTargetOnArrival() {
        PositionManager m = books(cl());
        assertThat(m.accept(voidOf("v1", "f1", Execution.TYPE_ID, null, 1_200)).kind())
                .as("a reconciliation item until the target is seen")
                .isEqualTo(IngestionResult.Kind.QUARANTINED);

        IngestionResult r = m.accept(buy("f1", 10, "50", 1_100));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.VOIDED);
        assertThat(m.trackerFor(CL)).as("never booked").isEmpty();
        assertThat(m.stateOf("f1")).contains(EventState.VOIDED);
        assertThat(m.stateOf("v1")).contains(EventState.PUBLISHED);
        assertThat(m.quarantine().held()).isEmpty();
    }

    // ------------------------------------------------------------------
    // Redelivery, refusals, retention
    // ------------------------------------------------------------------

    @Test
    void aRedeliveredOriginalOrVoidIsADuplicate() {
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100), buy("f2", 5, "60", 1_200),
                                  voidOf("v1", "f2", Execution.TYPE_ID, null, 1_300));
        PositionSnapshot after = snap(m);

        assertThat(m.accept(buy("f2", 5, "60", 1_200)).kind())
                .isEqualTo(IngestionResult.Kind.IGNORED_DUPLICATE);
        assertThat(m.accept(voidOf("v1", "f2", Execution.TYPE_ID, null, 1_300)).kind())
                .isEqualTo(IngestionResult.Kind.IGNORED_DUPLICATE);
        assertThat(snap(m)).isEqualTo(after);
    }

    @Test
    void whatCannotBeVoidedIsHeldAndSaysWhy() {
        PositionManager m = books(cl(), buy("f1", 10, "50", 1_100),
                                  voidOf("v1", "f1", Execution.TYPE_ID, "f1b", 1_200));

        assertThat(m.accept(voidOf("v2", "v1", EventVoid.TYPE_ID, null, 1_300)).detail())
                .contains("Voiding a void is not supported");
        EventVoid elsewhere = new EventVoid("beta|book1|CL", 1_300, "v3", "CL", "beta", "book1",
                                            "ibkr", "f1", Execution.TYPE_ID, null, null, "x");
        assertThat(m.accept(elsewhere).detail()).contains("was booked against alpha|book1|CL");
        assertThat(m.accept(voidOf("v4", "v4", Execution.TYPE_ID, null, 1_300)).detail())
                .contains("with itself");
    }

    @Test
    void aReplayTheKernelRefusesIsHeldAndChangesNothing() {
        // Without f2 the reverse split would leave 1.5 units, which the kernel refuses.
        PositionManager m = books(cl(), buy("f1", 3, "50", 1_100), buy("f2", 1, "50", 1_150),
                                  split("s1", 2, 1, 1_200));
        PositionSnapshot before = snap(m);

        IngestionResult r = m.accept(voidOf("v1", "f2", Execution.TYPE_ID, null, 1_300));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(snap(m)).isEqualTo(before);
        assertThat(m.stateOf("f2")).contains(EventState.BOOKED);
    }

    @Test
    void theOriginalTheVoidAndTheReplacementAreAllRetained(@TempDir Path dir) {
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(dir.resolve("j.jsonl")));
        for (Datum d : new Datum[]{cl(), buy("f1", 10, "50", 1_100),
                                   voidOf("v1", "f1", Execution.TYPE_ID, "f1b", 1_200),
                                   buy("f1b", 10, "52", 1_300)}) {
            offer(m, d);
        }
        Path file = dir.resolve("c.json");
        m.checkpoint().writeTo(file);

        PositionManager restored = PositionManager.restore(ManagerCheckpoint.readFrom(file),
                EventJournal.openReadOnly(dir.resolve("j.jsonl")));
        assertThat(restored.stateOf("f1")).contains(EventState.VOIDED);
        assertThat(restored.ledger().payloadOf("f1")).isPresent();
        assertThat(restored.stateOf("v1")).isPresent();
        assertThat(restored.stateOf("f1b")).contains(EventState.BOOKED);
        assertThat(EventJournal.openReadOnly(dir.resolve("j.jsonl")).readFrom(0))
                .extracting(d -> d.getClass().getSimpleName())
                .contains("Execution", "EventVoid");
        assertThat(snap(restored)).isEqualTo(snap(m));
    }

    @Test
    void historyRestoredFromBeforeVersionFiveIsNotReplayedInAGuessedOrder(@TempDir Path dir)
            throws Exception {
        PositionManager m = new PositionManager();
        m.attachJournal(new EventJournal(dir.resolve("j.jsonl")));
        offer(m, cl());
        offer(m, buy("f1", 10, "50", 1_100));
        offer(m, buy("f2", 5, "60", 1_200));
        Path file = dir.resolve("c.json");
        m.checkpoint().writeTo(file);
        ObjectMapper json = new ObjectMapper();
        ObjectNode root = (ObjectNode) json.readTree(file.toFile());
        root.put("version", 4);
        root.remove("replacementSlots");
        for (JsonNode record : root.get("ledger")) ((ObjectNode) record).remove("bookedSeq");
        Files.writeString(file, json.writeValueAsString(root));

        PositionManager restored = PositionManager.restore(ManagerCheckpoint.readFrom(file),
                EventJournal.openReadOnly(dir.resolve("j.jsonl")));
        restored.attachJournal(new EventJournal(dir.resolve("next.jsonl")));   // as a store does
        IngestionResult r = restored.accept(voidOf("v1", "f2", Execution.TYPE_ID, null, 1_300));

        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("version 5");
        assertThat(restored.stateOf("f2")).contains(EventState.BOOKED);
    }

    // ------------------------------------------------------------------
    // Restarts
    // ------------------------------------------------------------------

    @Test
    void aVoidInTheJournalTailIsReplayedToTheSameState(@TempDir Path dir) {
        Path jp = dir.resolve("j.jsonl");
        PositionManager live = new PositionManager();
        live.attachJournal(new EventJournal(jp));
        offer(live, cl());
        offer(live, buy("f1", 10, "50", 1_100));
        offer(live, buy("f2", 5, "60", 1_200));
        ManagerCheckpoint before = live.checkpoint();       // the void is after this
        offer(live, sell("f3", 8, "70", 1_300));
        offer(live, voidOf("v1", "f2", Execution.TYPE_ID, "f2b", 1_400));
        offer(live, buy("f2b", 5, "58", 1_500));
        live.journal().orElseThrow().close();

        PositionManager restored = PositionManager.restore(before, EventJournal.openReadOnly(jp));

        assertThat(snap(restored)).isEqualTo(snap(live));
        assertThat(restored.stateOf("f2")).contains(EventState.VOIDED);
        assertThat(snap(restored)).isEqualTo(snap(books(cl(), buy("f1", 10, "50", 1_100),
                buy("f2b", 5, "58", 1_500), sell("f3", 8, "70", 1_300))));
    }

    @Test
    void aVoidInALaterRunCorrectsAFillBookedInAnEarlierOne(@TempDir Path root) {
        Path run1 = root.resolve("run-1");
        ManagerStore s1 = ManagerStore.builder("PositionManager", () -> run1).build();
        PositionManager m1 = s1.openManager();
        s1.start();
        offer(m1, cl());
        offer(m1, buy("f1", 10, "50", 1_100));
        offer(m1, buy("f2", 5, "60", 1_200));
        offer(m1, sell("f3", 8, "70", 1_300));
        s1.finish();

        Path run2 = root.resolve("run-2");
        ManagerStore s2 = ManagerStore.builder("PositionManager", () -> run2).resumeFrom(run1).build();
        PositionManager m2 = s2.openManager();
        s2.start();
        assertThat(offer(m2, voidOf("v1", "f2", Execution.TYPE_ID, null, 5_000)).wasApplied())
                .as("the original is in run 1's history, carried by the ledger").isTrue();
        s2.finish();

        PositionManager reference = books(cl(), buy("f1", 10, "50", 1_100),
                                          sell("f3", 8, "70", 1_300));
        assertThat(snap(m2)).isEqualTo(snap(reference));

        Path run3 = root.resolve("run-3");
        ManagerStore s3 = ManagerStore.builder("PositionManager", () -> run3).resumeFrom(run2).build();
        PositionManager m3 = s3.openManager();
        assertThat(snap(m3)).as("and it stays corrected across the next restart")
                .isEqualTo(snap(reference));
        assertThat(m3.stateOf("f2")).contains(EventState.VOIDED);
        assertThat(m3.ledger().payloadOf("f2")).as("the original is retained").isPresent();
    }

    @Test
    void anAwaitedReplacementTakesItsSlotAfterARestart(@TempDir Path root) {
        Path run1 = root.resolve("run-1");
        ManagerStore s1 = ManagerStore.builder("PositionManager", () -> run1).build();
        PositionManager m1 = s1.openManager();
        s1.start();
        offer(m1, cl());
        offer(m1, buy("f1", 10, "50", 1_100));
        offer(m1, sell("f2", 4, "60", 1_200));
        offer(m1, voidOf("v1", "f1", Execution.TYPE_ID, "f1b", 1_300));
        s1.finish();

        Path run2 = root.resolve("run-2");
        ManagerStore s2 = ManagerStore.builder("PositionManager", () -> run2).resumeFrom(run1).build();
        PositionManager m2 = s2.openManager();
        s2.start();
        IngestionResult r = offer(m2, buy("f1b", 10, "52", 5_000));
        s2.finish();

        assertThat(r.update().positionPoint()).isEqualTo("COR-TRD");
        assertThat(snap(m2)).isEqualTo(snap(books(cl(), buy("f1b", 10, "52", 5_000),
                                                  sell("f2", 4, "60", 1_200))));
    }

    // ------------------------------------------------------------------
    // Harness
    // ------------------------------------------------------------------

    private static PositionManager books(Datum... events) {
        PositionManager m = new PositionManager();
        for (Datum d : events) offer(m, d);
        return m;
    }

    private static IngestionResult offer(PositionManager m, Datum d) {
        if (d instanceof Instrument i) { m.accept(i); return null; }
        if (d instanceof Quote q) { m.accept(q); return null; }
        if (d instanceof Execution e) return m.accept(e);
        if (d instanceof Cost c) return m.accept(c);
        if (d instanceof CorpAction a) return m.accept(a);
        if (d instanceof EventVoid v) return m.accept(v);
        throw new IllegalArgumentException(d.getClass().getName());
    }

    private static PositionSnapshot snap(PositionManager m) {
        return m.trackerFor(CL).orElseThrow().snapshot();
    }

    private static Instrument cl() {
        return TestInstruments.of("CL", 1_000L, "FUT", "USD", BigDecimal.ONE, 0,
                              2, "NYMEX", null, "Energy", "Crude", "WTI");
    }

    private static Execution buy(String id, long qty, String price, long t) {
        return trade(id, "BUY", qty, price, t);
    }

    private static Execution sell(String id, long qty, String price, long t) {
        return trade(id, "SELL", qty, price, t);
    }

    private static Execution trade(String id, String side, long qty, String price, long t) {
        return new Execution(CL.key(), t, id, "CL", "alpha", "book1", "ibkr", side, qty,
                             new BigDecimal(price), "USD", "venue-" + id,
                             null, null, null, null, null, null, null, null, null);
    }

    private static Cost cost(String id, String amount, long t) {
        return new Cost(CL.key(), t, id, "CL", "alpha", "book1", "ibkr", new BigDecimal(amount),
                        "USD", "clearing", null, null, null);
    }

    private static CorpAction dividend(String id, String gross, String withheld, long t) {
        BigDecimal net = new BigDecimal(gross).subtract(new BigDecimal(withheld));
        return new CorpAction(CL.key(), t, id, "CA-" + id, null, "CL", "alpha", "book1", "ibkr",
                              "dividend", 1L, 1L, 0L, net, "USD", "USD", "USD",
                              new BigDecimal(gross), new BigDecimal(withheld));
    }

    private static CorpAction split(String id, long pre, long aft, long t) {
        return new CorpAction(CL.key(), t, id, "CA-" + id, null, "CL", "alpha", "book1", "ibkr",
                              aft + "-for-" + pre + " split", pre, aft, 0L, BigDecimal.ZERO,
                              null, null, null, BigDecimal.ZERO, BigDecimal.ZERO);
    }

    private static Quote quote(String bid, String ask, long t) {
        return new Quote("CL", t, "feed", "USD", new BigDecimal(bid), new BigDecimal(ask),
                         null, null, null);
    }

    private static EventVoid voidOf(String id, String target, String targetType,
                                    String replacement, long t) {
        return new EventVoid(CL.key(), t, id, "CL", "alpha", "book1", "ibkr", target, targetType,
                             null, replacement, "correction");
    }
}
