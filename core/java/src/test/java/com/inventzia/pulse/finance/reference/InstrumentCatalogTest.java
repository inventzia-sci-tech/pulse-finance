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
package com.inventzia.pulse.finance.reference;

import com.inventzia.pulse.data.datum.DatumCodec;
import com.inventzia.pulse.data.datum.DatumTypeRegistry;
import com.inventzia.pulse.finance.position.InstrumentSpec;
import com.inventzia.pulse.finance.reference.TestInstruments;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Where an InstrumentSpec comes from, and what happens when the reference data is wrong.
 *
 * <p>The projection is the interesting part, because it is the seam between a rich distributed
 * description and the four values the kernel enforces. Two properties matter most: a malformed
 * instrument is refused when it is published rather than when some later fill needs it, and a
 * stale description cannot silently displace a newer one.
 */
class InstrumentCatalogTest {

    private static Instrument cl(long asOfTime, String multiplier) {
        return TestInstruments.of("CL", asOfTime, "FUT", "USD", new BigDecimal(multiplier), 0,
                              2, "NYMEX", "CL1 Comdty", "Energy", "Crude", "WTI Crude Futures");
    }

    @Test
    void theProjectionKeepsOnlyWhatTheArithmeticNeeds() {
        InstrumentSpec spec = InstrumentCatalog.toSpec(cl(1_000L, "1000"));

        assertThat(spec).isEqualTo(
                new InstrumentSpec("CL", new BigDecimal("1000"), "USD", 0));
        assertThat(spec.multiplier()).isEqualByComparingTo(new BigDecimal("1000"));
        // Everything else on the datum is for the portfolio layer, order placement or a human,
        // and the kernel is deliberately not given access to it: InstrumentSpec has no field for
        // a classification, a venue or a price scale to put them in.
        assertThat(InstrumentSpec.class.getRecordComponents()).hasSize(4);
    }

    @Test
    void aPublishedInstrumentBecomesTheEffectiveSpec() {
        InstrumentCatalog catalog = new InstrumentCatalog();
        assertThat(catalog.specFor("CL")).isEmpty();
        assertThat(catalog.accept(cl(1_000L, "1000"))).isTrue();

        assertThat(catalog.specFor("CL")).contains(
                new InstrumentSpec("CL", new BigDecimal("1000"), "USD", 0));
        assertThat(catalog.asOfTimeFor("CL")).contains(1_000L);
        assertThat(catalog.size()).isEqualTo(1);
    }

    @Test
    void anUnknownInstrumentIsAbsentRatherThanAnError() {
        // Absence is the quarantine signal, not a defect: a fill can legitimately arrive before
        // its instrument has been published.
        InstrumentCatalog catalog = new InstrumentCatalog();
        assertThat(catalog.specFor("NOPE")).isEmpty();

        // But a caller that has already established the instrument must be known gets a failure
        // that says why it matters.
        assertThatThrownBy(() -> catalog.requireSpec("NOPE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("NOPE")
                .hasMessageContaining("quarantine");
    }

    @Test
    void aCorrectionWithALaterAsOfTimeTakesEffect() {
        InstrumentCatalog catalog = new InstrumentCatalog();
        catalog.accept(cl(1_000L, "1000"));

        assertThat(catalog.accept(cl(2_000L, "500"))).isTrue();
        assertThat(catalog.specFor("CL").orElseThrow().multiplier())
                .isEqualByComparingTo(new BigDecimal("500"));
        assertThat(catalog.asOfTimeFor("CL")).contains(2_000L);
    }

    @Test
    void aStaleDescriptionCannotDisplaceANewerOne() {
        // The failure this prevents: reference data arriving out of order, with an older
        // multiplier silently overwriting a correction and re-pricing everything booked since.
        InstrumentCatalog catalog = new InstrumentCatalog();
        catalog.accept(cl(2_000L, "500"));

        assertThat(catalog.accept(cl(1_000L, "1000")))
                .as("reported, not applied")
                .isFalse();
        assertThat(catalog.specFor("CL").orElseThrow().multiplier())
                .isEqualByComparingTo(new BigDecimal("500"));
        assertThat(catalog.asOfTimeFor("CL")).contains(2_000L);
    }

    @Test
    void anExactRedeliveryIsReportedAndChangesNothing() {
        InstrumentCatalog catalog = new InstrumentCatalog();
        catalog.accept(cl(1_000L, "1000"));
        assertThat(catalog.accept(cl(1_000L, "1000"))).isFalse();
        assertThat(catalog.size()).isEqualTo(1);
    }

    @Test
    void twoDifferentDescriptionsAtOneInstantAreAConflict() {
        // Indistinguishable from a redelivery by asOfTime alone, and unresolvable here: the same
        // situation as a changed payload under an already-seen event id.
        InstrumentCatalog catalog = new InstrumentCatalog();
        catalog.accept(cl(1_000L, "1000"));

        assertThatThrownBy(() -> catalog.accept(cl(1_000L, "500")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("conflict")
                .hasMessageContaining("CL");
    }

    @Test
    void malformedReferenceDataIsRefusedOnArrivalNamingTheInstrument() {
        // The property that matters operationally: this fails when the instrument is published,
        // not later as an unexplained failure to book some unrelated fill. Every rule belongs to
        // InstrumentSpec; the catalog only adds which instrument was at fault.
        InstrumentCatalog catalog = new InstrumentCatalog();

        assertThatThrownBy(() -> catalog.accept(cl(1L, "0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CL")
                .hasMessageContaining("multiplier must be strictly positive");

        assertThatThrownBy(() -> catalog.accept(
                TestInstruments.of("CL", 1L, "FUT", "DOLLARS", BigDecimal.ONE, 0,
                               null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ISO 4217");

        assertThatThrownBy(() -> catalog.accept(
                TestInstruments.of("CL", 1L, "FUT", "USD", BigDecimal.ONE, 2,
                               null, null, null, null, null, null)))
                .as("a fractional quantity scale exceeds what PositionState.signedPosition can carry")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("int64");

        assertThat(catalog.specFor("CL")).as("nothing was accepted").isEmpty();
    }

    @Test
    void theDatumItselfIsDiscoverableAndRoundTrips() {
        assertThat(DatumTypeRegistry.defaultRegistry().classFor(Instrument.TYPE_ID))
                .isEqualTo(Instrument.class);
        assertThat(Instrument.DATUM_KEY_FIELD)
                .as("reference data keys on the instrument, not on an accounting identity")
                .isEqualTo("instrumentId");
        assertThat(Instrument.DATUM_TIME_FIELD).as("routed by when it was published; asOfTime is when it last changed").isEqualTo("publicationTime");

        DatumCodec codec = DatumCodec.instance();
        Instrument original = cl(1_000L, "1000.5");
        Instrument back = (Instrument) codec.fromTaggedJson(codec.toTaggedJson(original));
        assertThat(back.contractMultiplier()).isEqualByComparingTo(new BigDecimal("1000.5"));
        assertThat(back).isEqualTo(original);
    }

    @Test
    void theSameDescriptionPublishedAgainLaterIsARedeliveryNotAConflict() {
        // A resumed run's universe gateway publishes every instrument again, dated to its own start.
        InstrumentCatalog catalog = new InstrumentCatalog();
        Instrument first = cl(1_000L, "1000");
        assertThat(catalog.accept(first)).isTrue();
        Instrument republished = InstrumentCatalog.withPublicationTime(first, 9_000L);
        assertThat(catalog.accept(republished)).as("redelivery").isFalse();
        assertThat(catalog.specFor("CL")).get().extracting(InstrumentSpec::multiplier)
                .isEqualTo(new BigDecimal("1000"));

        Instrument changed = InstrumentCatalog.withPublicationTime(cl(1_000L, "500"), 9_000L);
        assertThatThrownBy(() -> catalog.accept(changed))
                .as("different terms under the same asOfTime are still a conflict")
                .hasMessageContaining("both claim asOfTime 1000");
    }
}
