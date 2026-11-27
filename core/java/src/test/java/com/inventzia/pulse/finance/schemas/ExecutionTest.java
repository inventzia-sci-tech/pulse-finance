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
import com.inventzia.pulse.finance.schemas.orderflow.Execution;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The authoritative accounting input for a trade, as a wire type.
 *
 * <p>Three properties are pinned here, each of which would otherwise be a claim in the schema's
 * description with nothing checking it: the registry resolves the type from the classpath alone,
 * exact decimals survive a round trip, and {@code accountingKey} really is the canonical encoding
 * of the triple carried beside it.
 */
class ExecutionTest {

    private static final AccountingIdentity ID =
            new AccountingIdentity("alpha", "book1", "CL");

    private static Execution sample() {
        return new Execution(
                ID.key(), 1_283_630_000_000L, "ibkr:2026-10-21:EXEC:abc123",
                "CL", "alpha", "book1", "ibkr",
                "BUY", 10L, new BigDecimal("68.470000000001"), "USD", "abc123",
                "ord-7", "V-991", "NYMEX", "CME",
                new BigDecimal("2.3456"), "TAKEN", "partial", 40L, 60L);
    }

    @Test
    void theRegistryResolvesExecutionFromTheClasspathAlone() {
        // Nothing registers it: discovery is ServiceLoader over META-INF/services, as it will be
        // from the published JAR. A TYPE_ID outside the provider's namespace fails at startup.
        assertThat(DatumTypeRegistry.defaultRegistry().classFor(Execution.TYPE_ID))
                .isEqualTo(Execution.class);

        assertThat(Execution.TYPE_ID)
                .as("the subpackage is part of the TYPE_ID, and must stay inside the namespace")
                .isEqualTo("com.inventzia.pulse.finance.schemas.orderflow.Execution")
                .startsWith("com.inventzia.pulse.finance.");
    }

    @Test
    void theRoutingKeyAndTimeAreTheIdentityAndTheBusinessTime() {
        Execution e = sample();
        assertThat(Execution.DATUM_KEY_FIELD).isEqualTo("accountingKey");
        assertThat(Execution.DATUM_TIME_FIELD).isEqualTo("eventTime");
        assertThat(e.getDatumKey()).isEqualTo("alpha|book1|CL");
        assertThat(e.getDatumTime()).isEqualTo(1_283_630_000_000L);
    }

    @Test
    void theAccountingKeyIsTheCanonicalEncodingOfItsOwnTriple() {
        // The schema's description promises exactly this, and the key is redundant by
        // construction, so nothing but a check keeps the two consistent. A key that disagreed
        // with its own fields would route a fill to another position's tracker.
        Execution e = sample();
        assertThat(e.accountingKey())
                .isEqualTo(new AccountingIdentity(
                        e.strategyId(), e.portfolioId(), e.instrumentId()).key());

        assertThat(AccountingIdentity.parse(e.accountingKey()))
                .isEqualTo(new AccountingIdentity("alpha", "book1", "CL"));
    }

    @Test
    void exactDecimalsAndEveryCorrelationFieldSurviveATaggedRoundTrip() {
        DatumCodec codec = DatumCodec.instance();
        Datum back = codec.fromTaggedJson(codec.toTaggedJson(sample()));

        assertThat(back).isInstanceOf(Execution.class);
        Execution r = (Execution) back;

        // The whole point of the decimal migration: the old Money lost 2.88 on one clone of
        // 123456789.12, so equality here is compareTo-exact, not approximate.
        assertThat(r.price()).isEqualByComparingTo(new BigDecimal("68.470000000001"));
        assertThat(r.commission()).isEqualByComparingTo(new BigDecimal("2.3456"));
        assertThat(r.price().scale()).as("scale is preserved, not normalised away").isEqualTo(12);

        assertThat(r).isEqualTo(sample());   // every field, including the optional ones
    }

    @Test
    void anAbsentCommissionStaysAbsentRatherThanBecomingZero() {
        // The defect this schema exists to avoid: the old Fill defaulted filCommission to NaN,
        // and a zero would be indistinguishable from a genuinely free fill.
        Execution noFee = new Execution(
                ID.key(), 1L, "ev-1", "CL", "alpha", "book1", "ibkr",
                "SELL", 1L, new BigDecimal("50"), "USD", "x-1",
                null, null, null, null, null, null, null, null, null);

        DatumCodec codec = DatumCodec.instance();
        Execution r = (Execution) codec.fromTaggedJson(codec.toTaggedJson(noFee));

        assertThat(r.commission()).as("absent, not zero").isNull();
        assertThat(r.clientOrderId()).as("an unsolicited fill must still be representable").isNull();
        assertThat(r.cumulativeQuantity()).isNull();
        assertThat(r).isEqualTo(noFee);
    }

    @Test
    void theProviderPublishesBothTypesUnderOneFingerprint() {
        // The cross-language gate: a mismatch between the two languages' type universes is what
        // the fingerprint detects, so adding a type must change it on both sides together.
        assertThat(new FinanceDatumTypeProvider().manifest())
                .isPresent()
                .get(org.assertj.core.api.InstanceOfAssertFactories.STRING)
                .contains("com.inventzia.pulse.finance.schemas.PositionState:1:")
                .contains("com.inventzia.pulse.finance.schemas.orderflow.Execution:1:");
    }
}
