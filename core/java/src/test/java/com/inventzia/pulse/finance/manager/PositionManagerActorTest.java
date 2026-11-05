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
import com.inventzia.pulse.data.schemas.platform.HeartBeat;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.schemas.Position;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dispatch and publication: the two things the manager cannot do for itself.
 *
 * <p>Nothing here re-tests a booking decision, because those belong to {@link PositionManagerTest}
 * and are provable without an engine. What is tested here is that each payload type reaches the
 * right {@code accept}, that an applied booking publishes a {@link Position} carrying the
 * tracker's state under the schema's own conversion contract, and that a payload nobody handles is
 * reported rather than swallowed.
 *
 * <p>Publication is observed through the {@code emit} seam rather than a running engine:
 * {@code AbstractActor.publish} is final and throws until an engine registers the actor, and the
 * behaviour under test is the projection from tracker to datum, not the bus.
 */
class PositionManagerActorTest {

    private static final AccountingIdentity CL_ALPHA =
            new AccountingIdentity("alpha", "book1", "CL");
    private static final Topic<Position> POSITIONS = new Topic<>("positions", Position.class);

    /** Captures what would have been published, and what was not applied. */
    private static final class Capturing extends PositionManagerActor {
        final List<Position> published = new ArrayList<>();
        final List<IngestionResult> notApplied = new ArrayList<>();

        Capturing(PositionManager m, Topic<Position> topic) { super("positions", m, topic); }

        @Override protected void emit(Position p) { published.add(p); }
        @Override protected void onNotApplied(IngestionResult r, Datum payload) {
            notApplied.add(r);
        }
    }

    private static Instrument clInstrument() {
        return new Instrument("CL", 1_000L, "FUT", "USD", new BigDecimal("1000"), 0,
                              2, "NYMEX", null, "Energy", "Crude", "WTI Crude Futures");
    }

    private static Execution fill(String eventId, String side, long qty, String price) {
        return new Execution(
                CL_ALPHA.key(), 1_100L, eventId, "CL", "alpha", "book1", "ibkr",
                side, qty, new BigDecimal(price), "USD", "venue-" + eventId,
                null, null, null, null, null, null, null, null, null);
    }

    private static Capturing readyActor() {
        Capturing a = new Capturing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        return a;
    }

    @Test
    void aFillIsBookedAndPublishedAsATradePositionPoint() {
        Capturing a = readyActor();
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));

        assertThat(a.appliedCount()).isOne();
        assertThat(a.published).hasSize(1);

        Position p = a.published.get(0);
        assertThat(p.instrumentId()).isEqualTo("CL");
        assertThat(p.signedPosition()).isEqualTo(10L);
        assertThat(p.positionVwap()).isEqualByComparingTo(new BigDecimal("50"));
        assertThat(p.positionPoint()).as("the original's code for a trade-driven point")
                .isEqualTo("ID_TRD");
        assertThat(p.positionTime()).as("the event's own time, not a clock reading")
                .isEqualTo(1_100L);
    }

    @Test
    void aChargeIsBookedAndPublishedAsACashFlowPositionPoint() {
        Capturing a = readyActor();
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.published.clear();

        Cost c = new Cost(CL_ALPHA.key(), 1_200L, "fee-1", "CL", "alpha", "book1", "ibkr",
                          new BigDecimal("3.75"), "USD", "exchange clearing fee", null, null, null);
        a.onEvent(new Topic<>("costs", Cost.class), c);

        assertThat(a.published).hasSize(1);
        Position p = a.published.get(0);
        assertThat(p.positionPoint()).isEqualTo("CASHFLOW");
        assertThat(p.signedPosition()).as("a charge moves cash, not the position").isEqualTo(10L);
        assertThat(a.manager().trackerFor(CL_ALPHA).orElseThrow().cumulativeFees())
                .isEqualByComparingTo(new BigDecimal("3.75"));
    }

    @Test
    void aFlatPositionPublishesZeroVwapAsTheSchemaRequires() {
        // The conversion contract stated on Position's own fields: the kernel reports an absent
        // VWAP for a flat position because no average price exists, and this datum publishes 0,
        // as the original did. A reader tells "flat" from "acquired at zero" by signedPosition.
        Capturing a = readyActor();
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-2", "SELL", 10, "55"));

        Position flat = a.published.get(a.published.size() - 1);
        assertThat(flat.signedPosition()).isZero();
        assertThat(flat.positionVwap()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void withoutATopicItBooksAndPublishesNothing() {
        PositionManager m = new PositionManager();
        PositionManagerActor a = new PositionManagerActor("positions", m);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));

        assertThat(a.appliedCount()).isOne();
        assertThat(m.trackerFor(CL_ALPHA).orElseThrow().signedPosition())
                .isEqualByComparingTo(new BigDecimal("10"));
        // publish() would have thrown, since nothing registered this actor with an engine. That it
        // does not is the point: publication is optional, not merely tolerated.
    }

    @Test
    void aQuarantinedEventPublishesNothingAndIsReported() {
        Capturing a = new Capturing(new PositionManager(), POSITIONS);   // no instrument published
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));

        assertThat(a.quarantinedCount()).isOne();
        assertThat(a.appliedCount()).isZero();
        assertThat(a.published).as("nothing was booked, so there is no position to announce")
                .isEmpty();
        assertThat(a.notApplied).hasSize(1);
        assertThat(a.notApplied.get(0).detail()).contains("no description published");
    }

    @Test
    void aVoidIsReportedAndNeverPublishesAPosition() {
        Capturing a = readyActor();
        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-1", "BUY", 10, "50"));
        a.published.clear();

        EventVoid v = new EventVoid(CL_ALPHA.key(), 1_300L, "void-1", "CL", "alpha", "book1",
                                    "ibkr", "ev-1", Execution.TYPE_ID, null, null, "busted");
        a.onEvent(new Topic<>("voids", EventVoid.class), v);

        assertThat(a.quarantinedCount()).isOne();
        assertThat(a.published).isEmpty();
        assertThat(a.manager().quarantine().isHeld("void-1")).isTrue();
    }

    @Test
    void aRedeliveredFillIsCountedAsADuplicateAndNotRepublished() {
        // Republishing an unchanged position would make a duplicate indistinguishable from a real
        // position point for any consumer counting them.
        Capturing a = readyActor();
        Execution e = fill("ev-1", "BUY", 10, "50");
        a.onEvent(new Topic<>("fills", Execution.class), e);
        a.onEvent(new Topic<>("fills", Execution.class), e);

        assertThat(a.appliedCount()).isOne();
        assertThat(a.duplicateCount()).isOne();
        assertThat(a.published).hasSize(1);
        assertThat(a.notApplied).hasSize(1);
        assertThat(a.notApplied.get(0).kind())
                .isEqualTo(IngestionResult.Kind.IGNORED_DUPLICATE);
    }

    @Test
    void referenceDataIsAcceptedAndPublishesNoPosition() {
        Capturing a = new Capturing(new PositionManager(), POSITIONS);
        a.onEvent(new Topic<>("instruments", Instrument.class), clInstrument());

        assertThat(a.manager().catalog().specFor("CL")).isPresent();
        assertThat(a.published).as("an instrument is not a position point").isEmpty();
        assertThat(a.appliedCount()).as("reference data is not a booking").isZero();
    }

    @Test
    void aPayloadNobodyHandlesIsCountedRatherThanIgnored() {
        // A subscription with no handler otherwise looks exactly like a feed that went quiet.
        Capturing a = readyActor();
        a.onEvent(new Topic<>("heartbeat", HeartBeat.class), new HeartBeat("hb", 1L));

        assertThat(a.unhandledCount()).isOne();
        assertThat(a.appliedCount()).isZero();
        assertThat(a.published).isEmpty();
    }

    @Test
    void twoStrategiesBookSeparatelyThroughOneActor() {
        Capturing a = readyActor();
        AccountingIdentity beta = new AccountingIdentity("beta", "book1", "CL");

        a.onEvent(new Topic<>("fills", Execution.class), fill("ev-a", "BUY", 10, "50"));
        a.onEvent(new Topic<>("fills", Execution.class), new Execution(
                beta.key(), 1_100L, "ev-b", "CL", "beta", "book1", "ibkr",
                "SELL", 4L, new BigDecimal("50"), "USD", "v-b",
                null, null, null, null, null, null, null, null, null));

        assertThat(a.manager().trackers()).hasSize(2);
        // Both publications carry instrumentId "CL" as their routing key, which is the limitation
        // recorded on the class: Position predates the accountingKey decision, so on one topic
        // these two would contend for the same (topic, key) routing slot.
        assertThat(a.published).extracting(Position::instrumentId).containsExactly("CL", "CL");
        assertThat(a.published).extracting(Position::signedPosition).containsExactly(10L, -4L);
    }
}
