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
import com.inventzia.pulse.finance.schemas.orderflow.Cost;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A charge against the account, arriving as its own event.
 *
 * <p>The schema's description makes two claims that only a test can keep true: that a {@code Cost}
 * maps to exactly one kernel entry point, and that the kernel refuses a non-positive charge today
 * so a rebate is representable but not yet bookable. Both are pinned here, so the schema cannot
 * drift into promising something {@link PositionTracker} throws on.
 */
class CostTest {

    private static final AccountingIdentity ID =
            new AccountingIdentity("alpha", "book1", "CL");

    private static Cost sample(String amount) {
        return new Cost(
                ID.key(), 1_283_630_500_000L, "ibkr:2026-10-22:FEE:f-1",
                "CL", "alpha", "book1", "ibkr",
                new BigDecimal(amount), "USD", "exchange clearing fee",
                "CHG-55", "abc123", "ord-7");
    }

    @Test
    void theRegistryResolvesCostFromTheClasspathAlone() {
        assertThat(DatumTypeRegistry.defaultRegistry().classFor(Cost.TYPE_ID))
                .isEqualTo(Cost.class);
        assertThat(Cost.TYPE_ID)
                .isEqualTo("com.inventzia.pulse.finance.schemas.orderflow.Cost")
                .startsWith("com.inventzia.pulse.finance.");
    }

    @Test
    void itRoutesAndTimesLikeAnExecution() {
        // The common block is the same block: a charge and a fill attribute to one position, so
        // they must key identically or they would reach different trackers.
        Cost c = sample("2.3456");
        assertThat(Cost.DATUM_KEY_FIELD).isEqualTo("accountingKey");
        assertThat(Cost.DATUM_TIME_FIELD).isEqualTo("eventTime");
        assertThat(c.getDatumKey()).isEqualTo("alpha|book1|CL");
        assertThat(c.accountingKey())
                .isEqualTo(new AccountingIdentity(
                        c.strategyId(), c.portfolioId(), c.instrumentId()).key());
    }

    @Test
    void exactDecimalsAndOptionalReferencesSurviveARoundTrip() {
        DatumCodec codec = DatumCodec.instance();
        Datum back = codec.fromTaggedJson(codec.toTaggedJson(sample("2.345600000001")));

        assertThat(back).isInstanceOf(Cost.class);
        Cost r = (Cost) back;
        assertThat(r.amount()).isEqualByComparingTo(new BigDecimal("2.345600000001"));
        assertThat(r.amount().scale()).isEqualTo(12);
        assertThat(r).isEqualTo(sample("2.345600000001"));
    }

    @Test
    void theOptionalReferencesMayAllBeAbsent() {
        // A source that bills in aggregate gives no per-charge id and no fill reference. The
        // charge still attributes to the position through accountingKey alone, by design.
        Cost aggregate = new Cost(
                ID.key(), 1L, "ev-1", "CL", "alpha", "book1", "ibkr",
                new BigDecimal("10"), "USD", "monthly custody", null, null, null);

        DatumCodec codec = DatumCodec.instance();
        Cost r = (Cost) codec.fromTaggedJson(codec.toTaggedJson(aggregate));
        assertThat(r.venueChargeId()).isNull();
        assertThat(r.venueExecutionId()).isNull();
        assertThat(r.clientOrderId()).isNull();
        assertThat(r).isEqualTo(aggregate);
    }

    @Test
    void aPositiveCostBooksThroughTheCurrencyCheckedEntryPoint() {
        // The one entry point the schema names. Booking reduces cash and accumulates the fees
        // term, and the five-term identity still holds, which assertReconciled checks internally.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("CL", "USD"));
        t.applyTrade(Side.BUY, new BigDecimal("10"), new BigDecimal("50"), "fill-1");
        BigDecimal cashBefore = t.cash();

        Cost c = sample("2.50");
        assertThat(t.applyFeeInCurrency(c.amount(), c.currency(), c.eventId())).isTrue();

        assertThat(t.cash()).isEqualByComparingTo(cashBefore.subtract(new BigDecimal("2.50")));
        assertThat(t.cumulativeFees()).isEqualByComparingTo(new BigDecimal("2.50"));
        assertThat(t.reconciliationDiscrepancy(new BigDecimal("50")))
                .isEqualByComparingTo(BigDecimal.ZERO);

        // Replay of the same charge is deduplicated, which is why the event id is mandatory.
        assertThat(t.applyFeeInCurrency(c.amount(), c.currency(), c.eventId())).isFalse();
        assertThat(t.cumulativeFees()).isEqualByComparingTo(new BigDecimal("2.50"));
    }

    @Test
    void aRebateOrZeroChargeIsRepresentableButNotBookableToday() {
        // Exactly what the schema description claims, pinned so it cannot quietly become false.
        // applyFee validates with requirePositive, so both are refused; an adapter must surface
        // them for reconciliation rather than book them.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("CL", "USD"));

        Cost rebate = sample("-1.25");
        assertThat(rebate.amount().signum()).as("the wire type carries it").isNegative();
        assertThatThrownBy(() ->
                t.applyFeeInCurrency(rebate.amount(), rebate.currency(), rebate.eventId()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fee");

        Cost zero = sample("0");
        assertThatThrownBy(() ->
                t.applyFeeInCurrency(zero.amount(), zero.currency(), zero.eventId()))
                .isInstanceOf(IllegalArgumentException.class);

        // A refused charge must not have consumed its event id, or a corrected retry would be
        // swallowed as a duplicate.
        assertThat(t.hasApplied(rebate.eventId())).isFalse();
    }

    @Test
    void aChargeInTheWrongCurrencyIsRefused() {
        // Why the schema names applyFeeInCurrency rather than the bare applyFee: the latter
        // would accept a mis-denominated charge silently.
        PositionTracker t = PositionTracker.startingFlat(InstrumentSpec.cash("CL", "USD"));
        Cost eur = new Cost(
                ID.key(), 1L, "ev-eur", "CL", "alpha", "book1", "ibkr",
                new BigDecimal("5"), "EUR", "fee in the wrong currency", null, null, null);

        assertThatThrownBy(() -> t.applyFeeInCurrency(eur.amount(), eur.currency(), eur.eventId()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(t.hasApplied("ev-eur")).isFalse();
    }
}
