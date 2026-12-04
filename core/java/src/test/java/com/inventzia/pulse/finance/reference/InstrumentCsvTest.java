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

import com.inventzia.pulse.finance.schemas.reference.Instrument;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The universe instrument file: the shared samples load as they are meant to read, and the ways a
 * file is damaged, by hand or by a spreadsheet, are refused with the line and the field.
 */
class InstrumentCsvTest {

    private static final String SAMPLES = "/fixtures/universe/instruments.csv";

    private static String samples() throws Exception {
        try (InputStream in = InstrumentCsvTest.class.getResourceAsStream(SAMPLES)) {
            assertThat(in).as(SAMPLES + " on the test classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Instrument> byId(List<Instrument> list) {
        return list.stream().collect(Collectors.toMap(Instrument::instrumentId, i -> i,
                                                      (a, b) -> a, LinkedHashMap::new));
    }

    // ------------------------------------------------------------------ the samples

    @Test
    void everySampleLoadsWithTheIntendedPointValue() throws Exception {
        Map<String, Instrument> u = byId(InstrumentCsv.parse(samples(), SAMPLES));

        assertThat(u).containsOnlyKeys("AAPL", "4043", "VOD", "SPY", "N225", "CL_202409",
                "OJ_202407", "NKD_202409", "AAPL_20240920_C_200", "LO_20240815_C_80",
                "UST_20340515_4.375", "EURUSD", "BTCUSD");
        assertThat(u.values()).extracting(Instrument::instrumentType).containsOnly(
                "STK", "ETF", "IND", "FUT", "OPT", "BOND", "CASH", "CRYPTO");

        Map<String, String> pointValue = Map.of(
                "AAPL", "1", "VOD", "0.01", "CL_202409", "1000", "OJ_202407", "150",
                "NKD_202409", "5", "AAPL_20240920_C_200", "100", "LO_20240815_C_80", "1000",
                "UST_20340515_4.375", "10", "BTCUSD", "1");
        pointValue.forEach((id, pv) -> assertThat(InstrumentCatalog.pointValue(u.get(id)))
                .as(id).isEqualByComparingTo(pv));
        assertThat(InstrumentCatalog.toSpec(u.get("OJ_202407")).multiplier())
                .as("the kernel applies the point value").isEqualByComparingTo("150");
    }

    @Test
    void theSamplesCarryTheirTermsExactly() throws Exception {
        Map<String, Instrument> u = byId(InstrumentCsv.parse(samples(), SAMPLES));

        Instrument cl = u.get("CL_202409");
        assertThat(cl.asOfTime()).isEqualTo(Instant.parse("2024-01-02T00:00:00Z").toEpochMilli());
        assertThat(cl.rootSymbol()).isEqualTo("CL");
        assertThat(cl.underlyingId()).isNull();
        assertThat(cl.contractMonth()).isEqualTo(202409);
        assertThat(cl.lastTradeDate()).isEqualTo(LocalDate.of(2024, 8, 20));
        assertThat(cl.firstNoticeDate()).isEqualTo(LocalDate.of(2024, 8, 21));
        assertThat(cl.settlementType()).isEqualTo("PHYSICAL");

        Instrument lo = u.get("LO_20240815_C_80");
        assertThat(lo.rootSymbol()).as("the option family").isEqualTo("LO");
        assertThat(lo.underlyingId()).as("an option on a future").isEqualTo("CL_202409");
        assertThat(lo.contractMonth()).isEqualTo(202409);

        Instrument call = u.get("AAPL_20240920_C_200");
        assertThat(call.underlyingId()).as("an option on a stock").isEqualTo("AAPL");
        assertThat(call.strike()).isEqualByComparingTo("200");
        assertThat(call.optionRight()).isEqualTo("C");
        assertThat(call.exerciseStyle()).isEqualTo("AMERICAN");

        assertThat(u.get("NKD_202409").underlyingId()).isEqualTo("N225");
        assertThat(u.get("4043").instrumentId()).as("a numeric id stays text").isEqualTo("4043");
        assertThat(u.get("4043").roundLot()).isEqualTo(100L);
        assertThat(u.get("4043").oddLotAllowed()).isFalse();
        assertThat(u.get("VOD").currency()).as("pence stay GBP").isEqualTo("GBP");

        Instrument ust = u.get("UST_20340515_4.375");
        assertThat(ust.tickSize()).as("1/32, exact").isEqualTo(new BigDecimal("0.0078125"));
        assertThat(ust.couponRate()).isEqualByComparingTo("0.04375");
        assertThat(ust.faceValue()).isEqualByComparingTo("1000");
        assertThat(ust.maturityDate()).isEqualTo(LocalDate.of(2034, 5, 15));

        assertThat(u.get("EURUSD").baseAsset()).isEqualTo("EUR");
        assertThat(u.get("BTCUSD").quantityScale()).isEqualTo(8);
        assertThat(u.get("N225").roundLot()).as("an empty cell is absent").isNull();
    }

    @Test
    void columnsMayComeInAnyOrderAndOptionalOnesMayBeLeftOut() {
        String csv = "quantityScale,priceUnitFactor,contractMultiplier,currency,instrumentType,"
                     + "asOfTime,instrumentId\n"
                     + "0,1,1,USD,STK,2024-01-02T00:00:00Z,MSFT\n";
        Instrument msft = InstrumentCsv.parse(csv, "t").get(0);
        assertThat(msft.instrumentId()).isEqualTo("MSFT");
        assertThat(msft.exchangeId()).isNull();
    }

    @Test
    void quotedCellsMayHoldCommasAndQuotes() {
        String csv = "instrumentId,asOfTime,instrumentType,currency,contractMultiplier,"
                     + "priceUnitFactor,quantityScale,description\r\n"
                     + "BRK,2024-01-02T00:00:00Z,STK,USD,1,1,0,\"Berkshire Hathaway, \"\"B\"\"\"\r\n";
        assertThat(InstrumentCsv.parse(csv, "t").get(0).description())
                .isEqualTo("Berkshire Hathaway, \"B\"");
    }

    // ------------------------------------------------------------------ the header

    private static final String HEAD = "instrumentId,asOfTime,instrumentType,currency,"
            + "contractMultiplier,priceUnitFactor,quantityScale";

    @Test
    void anUnknownOrRepeatedColumnIsRefusedByName() {
        assertThatThrownBy(() -> InstrumentCsv.parse(HEAD + ",Exchange,currency\n", "u.csv"))
                .hasMessageContaining("u.csv has 2 problem(s)")
                .hasMessageContaining("unknown column 'Exchange'")
                .hasMessageContaining("column 'currency' appears twice");
    }

    @Test
    void aMissingRequiredColumnIsRefused() {
        assertThatThrownBy(() -> InstrumentCsv.parse(
                "instrumentId,asOfTime,instrumentType,currency,contractMultiplier,quantityScale\n",
                "u.csv"))
                .hasMessageContaining("required column 'priceUnitFactor' is missing");
    }

    @Test
    void theOldMultiplierColumnIsNotSilentlyAccepted() {
        assertThatThrownBy(() -> InstrumentCsv.parse(
                "instrumentId,asOfTime,instrumentType,currency,multiplier,quantityScale\n", "u.csv"))
                .hasMessageContaining("unknown column 'multiplier'")
                .hasMessageContaining("required column 'contractMultiplier' is missing");
    }

    // ------------------------------------------------------------------ spreadsheet damage

    private static String row(String id, String type, String multiplier, String extraHead,
                              String extraCells) {
        return HEAD + extraHead + "\n" + id + ",2024-01-02T00:00:00Z," + type + ",USD," + multiplier
               + ",1,0" + extraCells + "\n";
    }

    @Test
    void anExponentOrGroupingIsRefusedRatherThanReadAsANumber() {
        assertThatThrownBy(() -> InstrumentCsv.parse(row("X", "STK", "1E3", "", ""), "u.csv"))
                .hasMessageContaining("line 2: contractMultiplier '1E3' is not a plain decimal");
        assertThatThrownBy(() -> InstrumentCsv.parse(row("X", "STK", "\"1,000\"", "", ""), "u.csv"))
                .hasMessageContaining("contractMultiplier '1,000' is not a plain decimal");
    }

    @Test
    void aMonthTurnedIntoADateIsRefused() {
        assertThatThrownBy(() -> InstrumentCsv.parse(row("CL_202409", "FUT", "1000",
                ",rootSymbol,contractMonth,lastTradeDate", ",CL,2024-09,2024-08-20"), "u.csv"))
                .hasMessageContaining("contractMonth '2024-09' is not an integer");
    }

    @Test
    void aDateInAnotherFormatIsRefused() {
        assertThatThrownBy(() -> InstrumentCsv.parse(row("CL_202409", "FUT", "1000",
                ",rootSymbol,contractMonth,lastTradeDate", ",CL,202409,20/08/2024"), "u.csv"))
                .hasMessageContaining("lastTradeDate '20/08/2024'");
    }

    @Test
    void aTimeWithoutAZoneIsRefused() {
        String csv = HEAD + "\nX,2024-01-02 00:00,STK,USD,1,1,0\n";
        assertThatThrownBy(() -> InstrumentCsv.parse(csv, "u.csv"))
                .hasMessageContaining("asOfTime '2024-01-02 00:00'");
    }

    @Test
    void aRaggedRowIsRefused() {
        assertThatThrownBy(() -> InstrumentCsv.parse(HEAD + "\nX,2024-01-02T00:00:00Z,STK\n", "u.csv"))
                .hasMessageContaining("line 2: 3 cells for 7 columns");
    }

    @Test
    void anEmptyRequiredCellIsRefused() {
        assertThatThrownBy(() -> InstrumentCsv.parse(row("X", "STK", "", "", ""), "u.csv"))
                .hasMessageContaining("line 2: contractMultiplier is required");
    }

    // ------------------------------------------------------------------ the rules by type

    @Test
    void aTermOfAnotherTypeMustBeEmpty() {
        assertThatThrownBy(() -> InstrumentCsv.parse(row("X", "STK", "1", ",strike", ",200"), "u.csv"))
                .hasMessageContaining("line 2 (X): strike does not apply to STK and must be empty");
    }

    @Test
    void anOptionMissingItsTermsListsEveryOne() {
        assertThatThrownBy(() -> InstrumentCsv.parse(row("X", "OPT", "100", "", ""), "u.csv"))
                .hasMessageContaining("rootSymbol is required for OPT")
                .hasMessageContaining("underlyingId is required for OPT")
                .hasMessageContaining("lastTradeDate is required for OPT")
                .hasMessageContaining("strike is required for OPT")
                .hasMessageContaining("optionRight is required for OPT")
                .hasMessageContaining("exerciseStyle is required for OPT");
    }

    @Test
    void anIdThatDisagreesWithItsFieldsIsRefused() {
        assertThatThrownBy(() -> InstrumentCsv.parse(row("CL_202412", "FUT", "1000",
                ",rootSymbol,contractMonth,lastTradeDate", ",CL,202409,2024-08-20"), "u.csv"))
                .hasMessageContaining("instrumentId 'CL_202412' does not follow the FUT convention, "
                                      + "which gives 'CL_202409'");
    }

    @Test
    void anOptionIdCarriesItsStrikeWithoutTrailingZeros() {
        String csv = HEAD + ",rootSymbol,underlyingId,lastTradeDate,strike,optionRight,exerciseStyle\n"
                     + "AAPL,2024-01-02T00:00:00Z,STK,USD,1,1,0,,,,,,\n"
                     + "AAPL_20240920_P_187.5,2024-01-02T00:00:00Z,OPT,USD,100,1,0,AAPL,AAPL,"
                     + "2024-09-20,187.50,P,EUROPEAN\n";
        assertThat(InstrumentCsv.parse(csv, "t")).hasSize(2);
    }

    @Test
    void aPairMustNotQuoteItselfInItself() {
        assertThatThrownBy(() -> InstrumentCsv.parse(row("USDUSD", "CASH", "1", ",baseAsset", ",USD"),
                                                     "u.csv"))
                .hasMessageContaining("baseAsset and currency are both USD");
    }

    @Test
    void aMinorUnitCurrencyCodeIsRefusedWithTheFix() {
        String csv = HEAD + "\nVOD,2024-01-02T00:00:00Z,STK,GBp,1,1,0\n";
        assertThatThrownBy(() -> InstrumentCsv.parse(csv, "u.csv"))
                .hasMessageContaining("currency 'GBp' is not an ISO 4217 code in its major unit")
                .hasMessageContaining("priceUnitFactor 0.01");
    }

    @Test
    void anUnknownTypeIsRefused() {
        assertThatThrownBy(() -> InstrumentCsv.parse(row("X", "EQTY", "1", "", ""), "u.csv"))
                .hasMessageContaining("instrumentType 'EQTY' is not one of");
    }

    // ------------------------------------------------------------------ the file as a whole

    @Test
    void anUnderlyingOutsideTheUniverseIsRefused() {
        String csv = HEAD + ",rootSymbol,underlyingId,lastTradeDate,strike,optionRight,exerciseStyle\n"
                     + "MSFT_20240920_C_400,2024-01-02T00:00:00Z,OPT,USD,100,1,0,MSFT,MSFT,"
                     + "2024-09-20,400,C,AMERICAN\n";
        assertThatThrownBy(() -> InstrumentCsv.parse(csv, "u.csv"))
                .hasMessageContaining("underlyingId 'MSFT' is not an instrument in this universe");
    }

    @Test
    void aRepeatedIdIsRefusedNamingTheFirst() {
        String csv = HEAD + "\nX,2024-01-02T00:00:00Z,STK,USD,1,1,0\nX,2024-01-02T00:00:00Z,STK,USD,1,1,0\n";
        assertThatThrownBy(() -> InstrumentCsv.parse(csv, "u.csv"))
                .hasMessageContaining("line 3: instrumentId 'X' already defined on line 2");
    }

    @Test
    void everyProblemInTheFileIsReportedAtOnce() {
        String csv = HEAD + ",strike\n"
                     + "A,2024-01-02T00:00:00Z,STK,USD,1E3,1,0,\n"
                     + "B,2024-01-02T00:00:00Z,STK,USD,1,1,0,5\n"
                     + "C,2024-01-02T00:00:00Z,STK,usd,1,1,0,\n";
        assertThatThrownBy(() -> InstrumentCsv.parse(csv, "u.csv"))
                .hasMessageContaining("u.csv has 3 problem(s)")
                .hasMessageContaining("line 2:").hasMessageContaining("line 3 (B)")
                .hasMessageContaining("line 4 (C)");
    }
}
