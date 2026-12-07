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
import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The identifier file and the per-scheme map: the original's pseudonym maps, read from a wide file
 * and kept bijective.
 */
class IdentifierCsvTest {

    private static String resource(String name) throws Exception {
        try (InputStream in = IdentifierCsvTest.class.getResourceAsStream("/fixtures/universe/" + name)) {
            assertThat(in).as(name + " on the test classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Set<String> universe() throws Exception {
        return InstrumentCsv.parse(resource("instruments.csv"), "instruments.csv").stream()
                .map(Instrument::instrumentId).collect(Collectors.toSet());
    }

    private static IdentifierMap samples() throws Exception {
        return IdentifierMap.of(IdentifierCsv.parse(resource("identifiers.csv"), "identifiers.csv",
                                                    universe()));
    }

    private static final Set<String> CL_AAPL = Set.of("CL_202409", "AAPL");
    private static final String HEAD = "instrumentId,asOfTime,";

    // ------------------------------------------------------------------ the samples

    @Test
    void theSamplesCoverEveryInstrumentAndTranslateBothWays() throws Exception {
        IdentifierMap m = samples();

        assertThat(m.schemes()).containsExactly("BBG_TICKER", "CUSIP", "EXCHANGE", "IB_CONID",
                "IB_LOCAL_SYMBOL", "ISIN", "KIBOT", "RIC", "SEDOL", "YAHOO");
        assertThat(m.missing("BBG_TICKER", universe())).as("every sample has a Bloomberg ticker")
                .isEmpty();

        // a future, sent and received under different names per destination
        assertThat(m.valueOf("EXCHANGE", "CL_202409")).contains("CLU4");
        assertThat(m.valueOf("KIBOT", "CL_202409")).contains("CLU24");
        assertThat(m.valueOf("BBG_TICKER", "CL_202409")).contains("CLU4 Comdty");
        assertThat(m.instrumentOf("IB_CONID", "345678901")).contains("CL_202409");
        assertThat(m.instrumentOf("YAHOO", "CLU24.NYM")).contains("CL_202409");

        // a stock
        assertThat(m.valueOf("ISIN", "AAPL")).contains("US0378331005");
        assertThat(m.instrumentOf("RIC", "AAPL.O")).contains("AAPL");
        assertThat(m.instrumentOf("IB_CONID", "265598")).contains("AAPL");

        // names that only some instruments have
        assertThat(m.valueOf("ISIN", "CL_202409")).as("a future has no ISIN").isEmpty();
        assertThat(m.valueOf("SEDOL", "VOD")).contains("BH4HKS3");
        assertThat(m.valueOf("EXCHANGE", "AAPL_20240920_C_200"))
                .as("an OCC symbol keeps its inner spaces").contains("AAPL  240920C00200000");
        assertThat(m.valueOf("EXCHANGE", "4043")).as("a numeric code stays text").contains("4043");
    }

    @Test
    void eachCellIsOneRecordKeyedByInstrumentAndScheme() throws Exception {
        List<InstrumentIdentifier> records = IdentifierCsv.parse(resource("identifiers.csv"),
                                                                 "identifiers.csv", universe());
        assertThat(records).filteredOn(r -> r.instrumentId().equals("CL_202409"))
                .extracting(InstrumentIdentifier::identifierKey)
                .containsExactly("CL_202409|EXCHANGE", "CL_202409|IB_CONID",
                        "CL_202409|IB_LOCAL_SYMBOL", "CL_202409|KIBOT", "CL_202409|YAHOO",
                        "CL_202409|BBG_TICKER", "CL_202409|RIC");
        assertThat(records).extracting(InstrumentIdentifier::identifierKey).doesNotHaveDuplicates();

        DatumCodec codec = DatumCodec.instance();
        InstrumentIdentifier first = records.get(0);
        assertThat(codec.fromTaggedJson(codec.toTaggedJson(first))).isEqualTo(first);
        assertThat(InstrumentIdentifier.DATUM_KEY_FIELD).isEqualTo("identifierKey");
        assertThat(InstrumentIdentifier.DATUM_TIME_FIELD).isEqualTo("publicationTime");
    }

    @Test
    void anAdapterFindsAGapAtStartupNotAtTheFirstOrder() throws Exception {
        IdentifierMap m = samples();
        assertThat(m.missing("KIBOT", universe())).contains("4043", "UST_20340515_4.375");
        assertThatThrownBy(() -> m.requireComplete("ISIN", universe()))
                .hasMessageContaining("have no ISIN identifier")
                .hasMessageContaining("CL_202409");
        m.requireComplete("IB_CONID", Set.of("AAPL", "CL_202409", "SPY"));
    }

    // ------------------------------------------------------------------ the file

    @Test
    void theFirstTwoColumnsAreFixed() {
        assertThatThrownBy(() -> IdentifierCsv.parse("asOfTime,instrumentId,ISIN\n", "i.csv", CL_AAPL))
                .hasMessageContaining("first two columns must be instrumentId,asOfTime");
        assertThatThrownBy(() -> IdentifierCsv.parse(HEAD.substring(0, HEAD.length() - 1) + "\n",
                                                     "i.csv", CL_AAPL))
                .hasMessageContaining("no scheme columns");
        assertThatThrownBy(() -> IdentifierCsv.parse(HEAD + "KIBOT,KIBOT\n", "i.csv", CL_AAPL))
                .hasMessageContaining("scheme column 'KIBOT' appears twice");
    }

    @Test
    void aBadSchemeNameIsRefused() {
        assertThatThrownBy(() -> IdentifierCsv.parse(HEAD + "SymbolIB\nAAPL,2024-01-02T00:00:00Z,AAPL\n",
                                                     "i.csv", CL_AAPL))
                .hasMessageContaining("scheme 'SymbolIB' is not upper-case letters");
    }

    @Test
    void anInstrumentOutsideTheUniverseIsRefused() {
        assertThatThrownBy(() -> IdentifierCsv.parse(HEAD + "KIBOT\nMSFT,2024-01-02T00:00:00Z,MSFT\n",
                                                     "i.csv", CL_AAPL))
                .hasMessageContaining("line 2: instrument 'MSFT' is not in the universe");
    }

    @Test
    void anInstrumentOnTwoRowsIsRefused() {
        String csv = HEAD + "KIBOT,YAHOO\nAAPL,2024-01-02T00:00:00Z,AAPL,\n"
                     + "AAPL,2024-01-02T00:00:00Z,,AAPL\n";
        assertThatThrownBy(() -> IdentifierCsv.parse(csv, "i.csv", CL_AAPL))
                .hasMessageContaining("line 3: instrument 'AAPL' already has a row on line 2");
    }

    @Test
    void aValueTwoInstrumentsShareIsRefusedBecauseTheMapWouldNotBeBijective() {
        // the case the original's Universe let through: IB's symbol CL names every CL month
        String csv = HEAD + "IB_SYMBOL\nCL_202409,2024-01-02T00:00:00Z,CL\n"
                     + "CL_202412,2024-01-02T00:00:00Z,CL\n";
        assertThatThrownBy(() -> IdentifierCsv.parse(csv, "i.csv", Set.of("CL_202409", "CL_202412")))
                .hasMessageContaining("line 3 (CL_202412): IB_SYMBOL 'CL' already names CL_202409 "
                                      + "on line 2; within a scheme a value names one instrument");
    }

    @Test
    void theSameValueInDifferentSchemesIsFine() {
        String csv = HEAD + "EXCHANGE,KIBOT,YAHOO\nAAPL,2024-01-02T00:00:00Z,AAPL,AAPL,AAPL\n";
        assertThat(IdentifierCsv.parse(csv, "i.csv", CL_AAPL)).hasSize(3);
    }

    @Test
    void aMalformedStandardCodeIsRefused() {
        String csv = HEAD + "ISIN,CUSIP,SEDOL,IB_CONID,FIGI\n"
                     + "AAPL,2024-01-02T00:00:00Z,US0378331006,037833101,BH4HKS4,26559x,BBG000B9XRY\n";
        assertThatThrownBy(() -> IdentifierCsv.parse(csv, "i.csv", CL_AAPL))
                .hasMessageContaining("i.csv has 5 problem(s)")
                .hasMessageContaining("ISIN 'US0378331006' has a wrong check digit")
                .hasMessageContaining("CUSIP '037833101' has a wrong check digit")
                .hasMessageContaining("SEDOL 'BH4HKS4' has a wrong check digit")
                .hasMessageContaining("IB_CONID '26559x' is not a number")
                .hasMessageContaining("FIGI 'BBG000B9XRY' is not a FIGI");
    }

    @Test
    void validStandardCodesPass() {
        String csv = HEAD + "ISIN,CUSIP,SEDOL,FIGI\n"
                     + "AAPL,2024-01-02T00:00:00Z,US0378331005,037833100,BH4HKS3,BBG000B9XRY4\n";
        assertThat(IdentifierCsv.parse(csv, "i.csv", CL_AAPL)).hasSize(4);
    }

    @Test
    void aValueWithSurroundingSpacesIsRefused() {
        String csv = HEAD + "KIBOT\nAAPL,2024-01-02T00:00:00Z, AAPL\n";
        assertThatThrownBy(() -> IdentifierCsv.parse(csv, "i.csv", CL_AAPL))
                .hasMessageContaining("KIBOT value ' AAPL' is blank or has surrounding spaces");
    }

    @Test
    void aTimeWithoutAZoneIsRefused() {
        assertThatThrownBy(() -> IdentifierCsv.parse(HEAD + "KIBOT\nAAPL,2024-01-02,AAPL\n",
                                                     "i.csv", CL_AAPL))
                .hasMessageContaining("asOfTime '2024-01-02' is not an ISO 8601 instant");
    }

    // ------------------------------------------------------------------ the map

    @Test
    void aLaterRecordReplacesTheValueAndFreesTheOldOne() {
        IdentifierMap m = new IdentifierMap();
        m.accept(IdentifierRules.of("CL_202409", 1L, "IB_CONID", "111"));
        m.accept(IdentifierRules.of("CL_202409", 2L, "IB_CONID", "222"));
        assertThat(m.valueOf("IB_CONID", "CL_202409")).contains("222");
        assertThat(m.instrumentOf("IB_CONID", "111")).as("the old value no longer resolves").isEmpty();
        m.accept(IdentifierRules.of("CL_202412", 3L, "IB_CONID", "111"));
        assertThat(m.instrumentOf("IB_CONID", "111")).contains("CL_202412");
    }

    @Test
    void theMapRefusesAValueAlreadyNamingAnotherInstrument() {
        IdentifierMap m = new IdentifierMap();
        m.accept(IdentifierRules.of("CL_202409", 1L, "IB_LOCAL_SYMBOL", "CLU4"));
        assertThatThrownBy(() -> m.accept(IdentifierRules.of("CL_202412", 2L, "IB_LOCAL_SYMBOL", "CLU4")))
                .hasMessageContaining("IB_LOCAL_SYMBOL 'CLU4' already names CL_202409");
        assertThat(m.instrumentOf("IB_LOCAL_SYMBOL", "CLU4")).contains("CL_202409");
    }

    @Test
    void aKeyThatDisagreesWithItsFieldsIsRefused() {
        InstrumentIdentifier wrong = new InstrumentIdentifier("CL_202409|KIBOT", 1L, 1L, "CL_202409",
                                                              "YAHOO", "CLU24.NYM");
        assertThatThrownBy(() -> new IdentifierMap().accept(wrong))
                .hasMessageContaining("identifierKey 'CL_202409|KIBOT' does not match its fields, "
                                      + "which give 'CL_202409|YAHOO'");
    }
}
