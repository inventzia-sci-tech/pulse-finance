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

import com.inventzia.pulse.data.datum.DatumTypeRegistry;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The finance provider must be found by the registry without anyone registering it.
 *
 * <p>This is the Java half of the datum-ownership decision made good: pulse-finance owns its
 * schemas, and a consuming application gets them from the classpath alone. Nothing here calls
 * {@code DatumTypeRegistry.of(...)} - discovery goes through {@code ServiceLoader} reading
 * {@code META-INF/services}, exactly as it will from the published JAR.
 *
 * <p>Previously untested, which left the central claim of that decision unverified: the schema
 * generated and the provider compiled, but nothing proved the registry would accept them. The
 * namespace rule is the part most likely to break silently - a {@code TYPE_ID} outside the
 * provider's own namespace is rejected at startup, so getting it wrong fails every consumer.
 */
class FinanceDatumTypeProviderTest {

    @Test
    void theRegistryDiscoversFinanceTypesFromTheClasspathAlone() {
        DatumTypeRegistry registry = DatumTypeRegistry.defaultRegistry();

        assertThat(registry.classFor(PositionState.TYPE_ID))
                .as("PositionState must be resolvable by its TYPE_ID with no manual registration")
                .isEqualTo(PositionState.class);

        assertThat(registry.providers())
                .extracting(DatumTypeRegistry.ProviderInfo::providerId)
                .as("the finance provider must appear beside core's")
                .contains("com.inventzia.pulse.finance", "com.inventzia.pulse.data");
    }

    @Test
    void aFinanceDatumReportsItsOwnTypeIdThroughTheRegistry() {
        // The reverse lookup: this is what stops a producer emitting an envelope whose typeId
        // no runtime can decode.
        PositionState p = state(1_283_630_000_000L, 1_283_630_000_000L);

        assertThat(DatumTypeRegistry.defaultRegistry().typeIdOf(p))
                .isEqualTo("com.inventzia.pulse.finance.schemas.PositionState");
    }

    @Test
    void everyFinanceTypeIdSitsUnderTheProvidersNamespace() {
        // DatumTypeRegistry enforces this and fails the whole registry if violated, so asserting
        // it here turns a startup failure for every consumer into one failing test here.
        FinanceDatumTypeProvider provider = new FinanceDatumTypeProvider();
        String prefix = provider.providerId() + ".";

        assertThat(provider.bindings()).isNotEmpty();
        assertThat(provider.bindings())
                .allSatisfy(b -> assertThat(b.typeId()).startsWith(prefix));
        assertThat(provider.spiVersion()).isEqualTo(DatumTypeRegistry.SPI_VERSION);
    }

    @Test
    void theProviderReportsFinancesOwnVersionNotPulseDatas() {
        // The generator falls back to reading pulse-data's pyproject.toml when
        // --package-version is omitted, which would make finance silently claim pulse-data's
        // version. regen.sh passes it explicitly; this is what proves it took effect.
        assertThat(new FinanceDatumTypeProvider().packageVersion())
                .as("must match pulse-finance's own pyproject.toml version")
                .isEqualTo("0.1.0.dev0");
    }

    @Test
    void theRoutingFieldsAreTheOnesTheSchemaDeclared() {
        // The key is the accounting identity, not the instrument. It was instrumentId until the
        // actor work showed that Beacon's one-to-one (topic, key) routing then admits a single
        // publisher per instrument, so two strategies holding CL would contend for one slot and
        // publish indistinguishable payloads.
        assertThat(PositionState.DATUM_KEY_FIELD).isEqualTo("accountingKey");
        // The routing time is the PUBLICATION time, not the accounting time. The bus refuses an
        // event stamped before the current simulation time, so routing on the accounting time of
        // a transition that happened earlier made a delayed point unsendable.
        assertThat(PositionState.DATUM_TIME_FIELD).isEqualTo("publicationTime");

        PositionState p = state(42L, 99L);
        assertThat(p.getDatumKey()).isEqualTo("alpha|book1|CL");
        assertThat(p.getDatumTime()).as("routes on when it was published").isEqualTo(99L);
        assertThat(p.stateTime()).as("and still says when the position held").isEqualTo(42L);
        assertThat(p.positionVwap())
                .as("decimal, not double: the whole point of the port")
                .isEqualByComparingTo(new BigDecimal("68.47"));
    }

    /** A booked, unvalued state of 100 units, at the two times given. */
    private static PositionState state(long stateTime, long publicationTime) {
        BigDecimal zero = BigDecimal.ZERO;
        return new PositionState("alpha|book1|CL", stateTime, publicationTime, "alpha", "book1",
                "CL", "USD", "ID_TRD", 100L, new BigDecimal("6847"), new BigDecimal("68.47"),
                new BigDecimal("-6847"), zero, zero, zero, zero, zero, "NO_QUOTE",
                null, null, null, null, null, null, null);
    }
}
