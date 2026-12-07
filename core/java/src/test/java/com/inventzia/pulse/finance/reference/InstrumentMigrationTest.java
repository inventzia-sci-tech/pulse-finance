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
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.manager.EventJournal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A version-1 instrument stored before version 2 reads back with the same point value. */
class InstrumentMigrationTest {

    /** Exactly what version 1 wrote for CL: the tagged envelope and its twelve fields. */
    static final String V1_CL = "{\"typeId\":\"" + Instrument.TYPE_ID + "\",\"payload\":{"
            + "\"instrumentId\":\"CL\",\"asOfTime\":1000,\"instrumentType\":\"FUT\","
            + "\"currency\":\"USD\",\"multiplier\":\"1000.50\",\"quantityScale\":0,\"priceScale\":2,"
            + "\"exchangeId\":\"NYMEX\",\"externalId\":\"CLU4\",\"mainFactor\":\"Energy\","
            + "\"subFactor\":\"Crude\",\"description\":\"WTI\"}}";

    @Test
    void withoutTheUpgradeAVersionOnePayloadWouldNotDecode() {
        assertThatThrownBy(() -> DatumCodec.instance().fromTaggedJson(V1_CL))
                .as("it lacks the fields version 2 requires").isInstanceOf(RuntimeException.class);
    }

    @Test
    void theMultiplierBecomesTheContractMultiplierExactly() {
        Instrument i = (Instrument) DatumCodec.instance()
                .fromTaggedJson(InstrumentMigration.upgradeTagged(V1_CL));
        assertThat(i.contractMultiplier()).isEqualTo(new java.math.BigDecimal("1000.50"));
        assertThat(i.priceUnitFactor()).isEqualByComparingTo("1");
        assertThat(i.publicationTime()).as("its routing time was its asOfTime").isEqualTo(1000L);
        assertThat(InstrumentCatalog.pointValue(i)).isEqualByComparingTo("1000.5");
        assertThat(i.exchangeId()).isEqualTo("NYMEX");
        assertThat(i.mainFactor()).isEqualTo("Energy");
        assertThat(i.description()).isEqualTo("WTI");
    }

    @Test
    void aVersionTwoPayloadAndOtherRecordsPassThroughAsTheSameText() {
        DatumCodec codec = DatumCodec.instance();
        String v2 = codec.toTaggedJson(TestInstruments.of("CL", 1L, "FUT", "USD",
                new java.math.BigDecimal("1000"), 0, 2, "NYMEX", null, null, null, "multiplier"));
        assertThat(InstrumentMigration.upgradeTagged(v2)).isSameAs(v2);
        String other = "{\"typeId\":\"x\",\"payload\":{\"multiplier\":3}}";
        assertThat(InstrumentMigration.upgradeTagged(other)).isSameAs(other);
    }

    @Test
    void aJournalHoldingAVersionOneInstrumentStillOpensAndReplays(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("journal.jsonl");
        new EventJournal(file).close();                          // a real header
        Files.writeString(file, V1_CL + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        try (EventJournal reopened = new EventJournal(file)) {   // the open-time tail check
            assertThat(reopened.readFrom(0)).singleElement()
                    .isInstanceOfSatisfying(Instrument.class, i ->
                            assertThat(InstrumentCatalog.pointValue(i)).isEqualByComparingTo("1000.5"));
        }
    }
}
