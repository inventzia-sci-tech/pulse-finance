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
package com.inventzia.pulse.finance.schemas;

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.datum.DatumCodec;
import com.inventzia.pulse.data.datum.DatumTypeRegistry;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.InstrumentSpec;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.position.Side;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One void type for every booked event, and the reason it is not yet applicable.
 *
 * <p>Two claims in the schema's description need a test rather than prose. That the type really is
 * type-agnostic, which is the whole justification for there being one of it instead of three. And
 * that the kernel cannot carry out a void today, which is asserted here by showing what the
 * obvious shortcut actually produces: an opposite-side trade does not undo a fill, it books a new
 * one, and the resulting state differs from never having applied the fill at all.
 */
class EventVoidTest {

    private static final AccountingIdentity ID = new AccountingIdentity("alpha", "book1", "CL");

    private static EventVoid voidOf(String voidedEventId, String voidedTypeId,
                                    String replacedBy) {
        return new EventVoid(
                ID.key(), 1_283_630_900_000L, "ibkr:2026-10-24:VOID:v-1",
                "CL", "alpha", "book1", "ibkr",
                voidedEventId, voidedTypeId, "EXEC-REF-1", replacedBy, "busted by exchange");
    }

    @Test
    void theRegistryResolvesItFromTheClasspathAlone() {
        assertThat(DatumTypeRegistry.defaultRegistry().classFor(EventVoid.TYPE_ID))
                .isEqualTo(EventVoid.class);
        assertThat(EventVoid.TYPE_ID)
                .as("common/, not orderflow/: it serves all three families")
                .isEqualTo("com.inventzia.pulse.finance.schemas.common.EventVoid")
                .startsWith("com.inventzia.pulse.finance.");
    }

    @Test
    void itRoutesToTheSameTrackerAsTheEventItInvalidates() {
        // Same common block, so the void and the voided event share a routing key. If they did
        // not, a void could reach a different tracker than the fill it is meant to cancel.
        EventVoid v = voidOf("ev-1", Execution.TYPE_ID, null);
        assertThat(EventVoid.DATUM_KEY_FIELD).isEqualTo("accountingKey");
        assertThat(EventVoid.DATUM_TIME_FIELD).isEqualTo("eventTime");
        assertThat(v.getDatumKey()).isEqualTo("alpha|book1|CL");
        assertThat(v.accountingKey())
                .isEqualTo(new AccountingIdentity(
                        v.strategyId(), v.portfolioId(), v.instrumentId()).key());
    }

    @Test
    void oneTypeVoidsAFillACostOrACorporateAction() {
        // The justification for a single type: voidedTypeId is just a field, so nothing about the
        // void is specialised to what it voids. Three separate types would differ in nothing else.
        for (String typeId : new String[]{Execution.TYPE_ID, Cost.TYPE_ID,
                                          "com.inventzia.pulse.finance.schemas.orderflow.CorpAction"}) {
            EventVoid v = voidOf("ev-" + typeId.hashCode(), typeId, null);
            DatumCodec codec = DatumCodec.instance();
            EventVoid r = (EventVoid) codec.fromTaggedJson(codec.toTaggedJson(v));
            assertThat(r.voidedTypeId()).isEqualTo(typeId);
            assertThat(r).isEqualTo(v);
        }
    }

    @Test
    void theVoidsOwnIdIsNotTheIdItVoids() {
        // A void reusing the voided event's id would be ignored as an already-applied duplicate,
        // which is the one mistake that would make the whole mechanism silently inert.
        EventVoid v = voidOf("ev-original", Execution.TYPE_ID, null);
        assertThat(v.eventId()).isNotEqualTo(v.voidedEventId());
    }

    @Test
    void aCorrectionNamesItsReplacementAndABustDoesNot() {
        // The field that makes a half-applied correction detectable instead of looking like an
        // ordinary bust.
        assertThat(voidOf("ev-1", Execution.TYPE_ID, "ev-1-corrected").replacedByEventId())
                .isEqualTo("ev-1-corrected");
        assertThat(voidOf("ev-1", Execution.TYPE_ID, null).replacedByEventId())
                .as("an outright bust has nothing taking its place")
                .isNull();
    }

    @Test
    void theOptionalFieldsMayAllBeAbsent() {
        // A source billing in aggregate gave the voided charge no reference, so a void of it
        // cannot supply one either: Cost.venueChargeId is optional for the same reason.
        EventVoid bare = new EventVoid(
                ID.key(), 1L, "v-2", "CL", "alpha", "book1", "ibkr",
                "ev-9", Cost.TYPE_ID, null, null, null);

        DatumCodec codec = DatumCodec.instance();
        EventVoid r = (EventVoid) codec.fromTaggedJson(codec.toTaggedJson(bare));
        assertThat(r.voidedSourceReference()).isNull();
        assertThat(r.replacedByEventId()).isNull();
        assertThat(r.reason()).isNull();
        assertThat(r).isEqualTo(bare);
    }

    @Test
    void anOppositeSideTradeIsNotAVoid() {
        // Why this datum is defined but not yet applicable, shown rather than asserted.
        //
        // Two fills, then the first is busted. The naive repair is to book its opposite. But by
        // then the second fill has changed the exposure, so the opposite trade closes against a
        // cost basis that did not exist when the first fill was applied: it manufactures realized
        // PnL and leaves a different notional. Only replay without the voided event reproduces
        // the state that should have existed.
        InstrumentSpec cl = InstrumentSpec.cash("CL", "USD");

        PositionTracker repaired = PositionTracker.startingFlat(cl);
        repaired.applyTrade(Side.BUY, new BigDecimal("10"), new BigDecimal("50"), "fill-A");
        repaired.applyTrade(Side.BUY, new BigDecimal("10"), new BigDecimal("60"), "fill-B");
        repaired.applyTrade(Side.SELL, new BigDecimal("10"), new BigDecimal("50"), "undo-A");

        PositionTracker asIfNeverApplied = PositionTracker.startingFlat(cl);
        asIfNeverApplied.applyTrade(Side.BUY, new BigDecimal("10"), new BigDecimal("60"), "fill-B");

        assertThat(repaired.signedPosition())
                .as("the position happens to agree, which is what makes this tempting")
                .isEqualByComparingTo(asIfNeverApplied.signedPosition());

        assertThat(repaired.grossRealizedPnl())
                .as("but PnL was invented: -50 against the 0 of a fill that never happened")
                .isEqualByComparingTo(new BigDecimal("-50"));
        assertThat(asIfNeverApplied.grossRealizedPnl()).isEqualByComparingTo(BigDecimal.ZERO);

        assertThat(repaired.signedNotional())
                .as("and the cost basis is wrong: 550 against 600")
                .isEqualByComparingTo(new BigDecimal("550"));
        assertThat(asIfNeverApplied.signedNotional()).isEqualByComparingTo(new BigDecimal("600"));

        // Both sets of books are internally consistent, which is exactly why this cannot be left
        // to be noticed later: the reconciliation identity holds in both cases.
        assertThat(repaired.reconciliationDiscrepancy(new BigDecimal("55")))
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(asIfNeverApplied.reconciliationDiscrepancy(new BigDecimal("55")))
                .isEqualByComparingTo(BigDecimal.ZERO);
    }
}
