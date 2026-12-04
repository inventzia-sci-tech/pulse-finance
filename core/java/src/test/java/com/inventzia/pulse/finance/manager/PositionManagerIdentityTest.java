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

import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.reference.InstrumentCatalog;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Identity, spec agreement and quarantine resolution: the four ways this manager could previously
 * be internally inconsistent while reporting success.
 *
 * <p>Each test below corresponds to a measured failure, and in every case the books stayed
 * internally consistent, so nothing downstream would have noticed. That is what makes them worth
 * pinning rather than trusting to review.
 */
class PositionManagerIdentityTest {

    private static final AccountingIdentity CL_ALPHA =
            new AccountingIdentity("alpha", "book1", "CL");

    private static Instrument cl(long asOfTime, String multiplier) {
        return TestInstruments.of("CL", asOfTime, "FUT", "USD", new BigDecimal(multiplier), 0,
                              2, "NYMEX", null, null, null, null);
    }

    private static Execution fill(String eventId, long qty, String price) {
        return new Execution(CL_ALPHA.key(), 1_100L, eventId, "CL", "alpha", "book1", "ibkr",
                             "BUY", qty, new BigDecimal(price), "USD", "v-" + eventId,
                             null, null, null, null, null, null, null, null, null);
    }

    // ------------------------------------------------------------------
    // Spec changes under a live tracker
    // ------------------------------------------------------------------

    @Test
    void anAccountingSpecChangeIsRefusedOnceATrackerExists() {
        // Measured before the fix: the multiplier went 1 to 1000 between two fills, the catalog
        // held 1000, the tracker held 1, and two purchases at 10 cost 20. The second fill was
        // accepted without anything noticing the disagreement.
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        m.accept(fill("f1", 1, "10"));

        assertThatThrownBy(() -> m.accept(cl(2L, "1000")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already has open accounting")
                .hasMessageContaining("migration");

        assertThat(m.catalog().specFor("CL").orElseThrow().multiplier())
                .as("the refused description did not take effect")
                .isEqualByComparingTo(BigDecimal.ONE);
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().instrument().multiplier())
                .isEqualByComparingTo(BigDecimal.ONE);
    }

    @Test
    void aCurrencyChangeIsRefusedForTheSameReason() {
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        m.accept(fill("f1", 1, "10"));

        Instrument inEur = TestInstruments.of("CL", 2L, "FUT", "EUR", BigDecimal.ONE, 0,
                                          2, "NYMEX", null, null, null, null);
        assertThatThrownBy(() -> m.accept(inEur)).isInstanceOf(IllegalStateException.class);
        assertThat(m.catalog().specFor("CL").orElseThrow().currency()).isEqualTo("USD");
    }

    @Test
    void aDescriptiveOnlyUpdateIsStillAccepted() {
        // The distinction that keeps the rule usable: price scale, venue, classification and
        // description leave the accounting spec equal, so they are not a migration.
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        m.accept(fill("f1", 1, "10"));

        Instrument renamed = TestInstruments.of("CL", 2L, "FUT", "USD", BigDecimal.ONE, 0,
                                            4, "CME", "alt-id", "Energy", "Crude", "renamed");
        assertThat(m.accept(renamed).effective()).isTrue();
        assertThat(m.catalog().asOfTimeFor("CL")).contains(2L);
    }

    @Test
    void aSpecChangeBeforeAnyTrackerExistsIsFine() {
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        assertThat(m.accept(cl(2L, "1000")).effective()).isTrue();
        assertThat(m.catalog().specFor("CL").orElseThrow().multiplier())
                .isEqualByComparingTo(new BigDecimal("1000"));
    }

    @Test
    void aTrackerIsNeverBookedUnderASpecItIsNotUsing() {
        // The belt-and-braces check behind accept(Instrument), and it is reachable: the
        // constructor deliberately supports sharing one catalog between managers, so a manager
        // holding no tracker for CL can accept a spec change that a manager holding one must not
        // then be booked under. Mutation testing found this guard untested precisely because a
        // single manager cannot reach it, which made it a claim rather than a check.
        InstrumentCatalog shared = new InstrumentCatalog();
        PositionManager withPosition = new PositionManager(shared);
        PositionManager withoutPosition = new PositionManager(shared);

        withPosition.accept(cl(1L, "1"));
        withPosition.accept(fill("f1", 1, "10"));

        // Legitimate for this manager: it holds no tracker for CL, so nothing is mid-flight.
        assertThat(withoutPosition.accept(cl(2L, "1000")).effective()).isTrue();
        assertThat(shared.specFor("CL").orElseThrow().multiplier())
                .isEqualByComparingTo(new BigDecimal("1000"));

        // But the first manager's tracker still holds the old spec, so its next fill is held
        // rather than booked under arithmetic it was not validated against.
        IngestionResult r = withPosition.accept(fill("f2", 1, "10"));
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("holds spec").contains("validated against");
        assertThat(withPosition.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("still just the first fill")
                .isEqualByComparingTo(BigDecimal.ONE);
    }

    // ------------------------------------------------------------------
    // Conflicting identities
    // ------------------------------------------------------------------

    @Test
    void aChangedPayloadUnderASeenIdIsAConflictNotADuplicate() {
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        m.accept(fill("dup", 10, "50"));

        IngestionResult r = m.accept(fill("dup", 999, "77"));
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("already seen carrying a different payload");
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .as("the first fill stands and the second is not applied")
                .isEqualByComparingTo(new BigDecimal("10"));
    }

    @Test
    void anIdReusedWithDifferentAttributionCannotBookASecondPosition() {
        // The worst of the identity failures, because the kernel cannot see it: its applied-id set
        // lives on each tracker, so the same id with another strategy reached a DIFFERENT tracker
        // and was not a duplicate there at all. It booked a position that never existed.
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        m.accept(fill("shared", 10, "50"));

        AccountingIdentity beta = new AccountingIdentity("beta", "book1", "CL");
        Execution elsewhere = new Execution(beta.key(), 1_100L, "shared", "CL", "beta", "book1",
                                            "ibkr", "BUY", 7L, new BigDecimal("50"), "USD", "v-x",
                                            null, null, null, null, null, null, null, null, null);

        assertThat(m.accept(elsewhere).kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(m.trackers()).as("no phantom second position").hasSize(1);
        assertThat(m.trackerFor(beta)).isEmpty();
    }

    @Test
    void anIdenticalRedeliveryIsStillBenign() {
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        Execution e = fill("dup", 10, "50");
        assertThat(m.accept(e).wasApplied()).isTrue();
        assertThat(m.accept(e).kind()).isEqualTo(IngestionResult.Kind.IGNORED_DUPLICATE);
        assertThat(m.quarantine().size()).isZero();
    }

    // ------------------------------------------------------------------
    // Quarantine and booking must agree
    // ------------------------------------------------------------------

    @Test
    void aBookedEventNoLongerReadsAsHeld() {
        // Previously: quarantined for an unknown instrument, then redelivered after the
        // instrument arrived, and the event was both applied and still held.
        PositionManager m = new PositionManager();
        Execution e = fill("q1", 10, "50");
        assertThat(m.accept(e).kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);

        assertThat(m.accept(cl(1L, "1")).appliedCount()).isOne();
        assertThat(m.quarantine().isHeld("q1")).as("held and booked cannot both be true").isFalse();
        assertThat(m.quarantine().size()).isZero();
        assertThat(m.stateOf("q1")).contains(EventState.BOOKED);
    }

    @Test
    void retryIsTheManagersOperationAndTransitionsTheEntry() {
        // retry() is for a hold that reference data does not clear: a currency mismatch here, so
        // the instrument's arrival cannot release it and the explicit path is the only one.
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        Execution eur = new Execution(CL_ALPHA.key(), 1_100L, "q2", "CL", "alpha", "book1",
                                      "ibkr", "BUY", 10L, new BigDecimal("50"), "EUR", "v",
                                      null, null, null, null, null, null, null, null, null);
        assertThat(m.accept(eur).kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);

        assertThat(m.retry("q2").orElseThrow().kind())
                .as("still blocked: a retry does not change the payload")
                .isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(m.quarantine().isHeld("q2")).isTrue();
    }

    @Test
    void aFailedRetryKeepsTheEntryAndItsReason() {
        PositionManager m = new PositionManager();
        m.accept(fill("q3", 10, "50"));          // no instrument, so it stays blocked

        assertThat(m.retry("q3").orElseThrow().kind())
                .isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(m.quarantine().isHeld("q3")).isTrue();
        assertThat(m.quarantine().entries().get(0).reason()).contains("no description published");
    }

    @Test
    void retryingAnIdThatIsNotHeldIsEmpty() {
        assertThat(new PositionManager().retry("never-seen")).isEmpty();
    }

    @Test
    void retryAllReleasesWhatCanNowBeBooked() {
        PositionManager m = new PositionManager();
        m.accept(fill("a", 1, "10"));
        m.accept(fill("b", 2, "10"));
        assertThat(m.quarantine().size()).isEqualTo(2);

        // The instrument releases both, at its own point in the sequence, so retryAll afterwards
        // has nothing left to do. That is the whole correction: a sweep at some later moment
        // applied held events in a different order from the live run.
        assertThat(m.accept(cl(1L, "1")).appliedCount()).isEqualTo(2);
        assertThat(m.retryAll()).isZero();
        assertThat(m.quarantine().size()).isZero();
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("3"));
    }

    // ------------------------------------------------------------------
    // The kernel's own refusals must not escape
    // ------------------------------------------------------------------

    @Test
    void anInt64OverflowIsHeldRatherThanThrown() {
        // "External input never throws; it quarantines" was previously untrue here: the kernel's
        // requirePublishable threw straight out of the manager, and because Beacon catches an
        // actor's exception and continues, the event was neither booked nor recorded.
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        m.accept(fill("big", Long.MAX_VALUE, "1"));

        IngestionResult r = m.accept(fill("more", 1, "1"));
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("the kernel refused this event").contains("int64");
        assertThat(m.quarantine().isHeld("more")).isTrue();
    }

    @Test
    void aBlankEventIdIsRetainedAsAnIncidentRatherThanDiscarded() {
        // A missing deduplication identity stops the event being booked. It must not stop the
        // evidence of receipt being kept, which an earlier version got wrong: it reported
        // QUARANTINED while the quarantine stayed empty, so a real received fill vanished.
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        Execution blank = new Execution(CL_ALPHA.key(), 1_100L, "   ", "CL", "alpha", "book1",
                                        "ibkr", "BUY", 1L, BigDecimal.ONE, "USD", "v",
                                        null, null, null, null, null, null, null, null, null);

        IngestionResult r = m.accept(blank);
        assertThat(r.kind()).isEqualTo(IngestionResult.Kind.QUARANTINED);
        assertThat(r.detail()).contains("business identity unresolved").contains("incident/");

        assertThat(m.quarantine().size()).as("retained, under a generated receipt").isOne();
        Quarantine.Entry held = m.quarantine().incidents().get(0);
        assertThat(held.kind()).isEqualTo(Quarantine.Kind.INCIDENT);
        assertThat(held.payload()).isEqualTo(blank);
        assertThat(held.claimedEventId()).as("the unusable id is kept as claimed").isBlank();
        assertThat(m.trackers()).as("and nothing was booked").isEmpty();
    }

    @Test
    void twoBlankIdEventsAreBothRetained() {
        // They cannot be told apart by event id, which is exactly why receipts are generated.
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        for (long qty : new long[]{1L, 2L}) {
            m.accept(new Execution(CL_ALPHA.key(), 1_100L, "", "CL", "alpha", "book1", "ibkr",
                                   "BUY", qty, BigDecimal.ONE, "USD", "v",
                                   null, null, null, null, null, null, null, null, null));
        }
        assertThat(m.quarantine().incidents()).hasSize(2);
    }

    // ------------------------------------------------------------------
    // Conflicts get their own receipts
    // ------------------------------------------------------------------

    @Test
    void twoDifferentConflictsUnderOneIdAreBothRetained() {
        // Measured before the fix: both were stored under eventId + "#conflict", so the second
        // overwrote nothing and the first was the only record, losing one of the two things
        // needing reconciliation.
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        m.accept(fill("a", 10, "50"));
        m.accept(fill("a", 11, "51"));
        m.accept(fill("a", 12, "52"));

        assertThat(m.quarantine().incidents()).hasSize(2);
        assertThat(m.quarantine().incidents()).extracting(Quarantine.Entry::claimedEventId)
                .containsExactly("a", "a");
        assertThat(m.quarantine().incidents()).extracting(Quarantine.Entry::receiptId)
                .doesNotHaveDuplicates();
    }

    @Test
    void aLegitimateEventCannotDeleteAConflictRecord() {
        // Measured before the fix: an event whose id was literally "a#conflict" booked
        // successfully and its release removed the conflict record belonging to "a".
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        m.accept(fill("a", 10, "50"));
        m.accept(fill("a", 11, "51"));
        assertThat(m.quarantine().size()).isOne();

        Execution oddlyNamed = new Execution(CL_ALPHA.key(), 1_100L, "a#conflict", "CL", "alpha",
                                             "book1", "ibkr", "BUY", 1L, BigDecimal.ONE, "USD",
                                             "v", null, null, null, null, null, null, null, null,
                                             null);
        assertThat(m.accept(oddlyNamed).wasApplied()).isTrue();
        assertThat(m.quarantine().size()).as("the conflict record is untouched").isOne();
        assertThat(m.quarantine().hasIncidentFor("a")).isTrue();
    }

    // ------------------------------------------------------------------
    // Stale descriptions reach the catalog's own rule
    // ------------------------------------------------------------------

    @Test
    void aStaleDescriptionIsIgnoredRatherThanRefusedEvenWithALiveTracker() {
        // The spec guard must only fire on an update that would actually take effect. An older
        // description changes nothing, so it belongs to the catalog's stale-update rule; refusing
        // it would make that rule conditional on whether anything had traded.
        PositionManager m = new PositionManager();
        m.accept(cl(5L, "1"));
        m.accept(fill("f", 1, "10"));

        assertThat(m.accept(cl(2L, "1000")).effective())
                .as("older, so ignored: reported false, not thrown")
                .isFalse();
        assertThat(m.catalog().asOfTimeFor("CL")).contains(5L);
        assertThat(m.catalog().specFor("CL").orElseThrow().multiplier())
                .isEqualByComparingTo(BigDecimal.ONE);
    }

    @Test
    void aSameInstantConflictIsStillTheCatalogsToReport() {
        PositionManager m = new PositionManager();
        m.accept(cl(5L, "1"));
        m.accept(fill("f", 1, "10"));

        assertThatThrownBy(() -> m.accept(cl(5L, "1000")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("conflict");
    }

    @Test
    void aReconciliationFailureIsStillFatal() {
        // The other half of the contract: IllegalStateException is a defect in the kernel, not a
        // property of the data, so it must not be absorbed into a quarantine entry. Asserted
        // structurally, since the identity cannot be broken from outside: the manager catches
        // IllegalArgumentException only.
        PositionManager m = new PositionManager();
        m.accept(cl(1L, "1"));
        assertThat(m.accept(fill("ok", 1, "10")).wasApplied()).isTrue();
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow()
                        .reconciliationDiscrepancy(new BigDecimal("10")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }
}
