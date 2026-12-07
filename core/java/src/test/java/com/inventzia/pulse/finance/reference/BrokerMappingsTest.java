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
import com.inventzia.pulse.finance.reference.BrokerMappings.Resolved;
import com.inventzia.pulse.finance.reference.BrokerMappings.Source;
import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a broker needs per instrument: root records overridden by instrument records. */
class BrokerMappingsTest {

    private static String resource(String name) throws Exception {
        try (InputStream in = BrokerMappingsTest.class.getResourceAsStream("/fixtures/universe/" + name)) {
            assertThat(in).as(name + " on the test classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<Instrument> master() throws Exception {
        return InstrumentCsv.parse(resource("instruments.csv"), "instruments.csv");
    }

    private static long t(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    private static BrokerMappings replayUntil(List<BrokerMapping> records, long until) throws Exception {
        BrokerMappings book = new BrokerMappings(master());
        for (BrokerMapping m : records) {
            if (m.asOfTime() > until) break;
            book.accept(m);
        }
        return book;
    }

    private static List<BrokerMapping> samples() throws Exception {
        return BrokerMappingCsv.parse(resource("broker_mappings.csv"), "broker_mappings.csv", master());
    }

    private static final String HEAD = "broker,level,subject,asOfTime,brokerSymbol,routingExchange,"
            + "marketDataType,tradingClass,longCutoffDate,shortCutoffDate\n";

    // ------------------------------------------------------------------ resolving

    @Test
    void aFutureTakesItsRootsRoutingAndItsOwnCutoffs() throws Exception {
        Resolved cl = replayUntil(samples(), t("2024-01-02T00:00:00Z")).resolve("IB", "CL_202409");
        assertThat(cl.brokerSymbol()).as("ours, the root, since none is given").isEqualTo("CL");
        assertThat(cl.routingExchange()).isEqualTo("NYMEX");
        assertThat(cl.marketDataType()).isEqualTo("MIDPOINT");
        assertThat(cl.longCutoffDate()).isEqualTo(LocalDate.of(2024, 8, 14));
        assertThat(cl.shortCutoffDate()).isEqualTo(LocalDate.of(2024, 8, 19));
        assertThat(cl.sourceOf()).containsEntry("brokerSymbol", Source.DEFAULT)
                .containsEntry("routingExchange", Source.ROOT)
                .containsEntry("longCutoffDate", Source.INSTRUMENT)
                .doesNotContainKey("tradingClass");
    }

    @Test
    void anInstrumentFieldOverridesItsRootsField() throws Exception {
        BrokerMappings book = new BrokerMappings(master());
        book.accept(record("IB", "ROOT", "CL", 1L, null, "NYMEX", "MIDPOINT", null));
        book.accept(record("IB", "INSTRUMENT", "CL_202409", 1L, null, null, "TRADES", null));
        Resolved cl = book.resolve("IB", "CL_202409");
        assertThat(cl.marketDataType()).isEqualTo("TRADES");
        assertThat(cl.sourceOf()).containsEntry("marketDataType", Source.INSTRUMENT);
        assertThat(cl.routingExchange()).as("the rest still from the root").isEqualTo("NYMEX");
    }

    @Test
    void aStockOptionUsesItsFamilyRecordButTheStockDoesNot() throws Exception {
        BrokerMappings book = replayUntil(samples(), t("2024-01-02T00:00:00Z"));
        Resolved option = book.resolve("IB", "AAPL_20240920_C_200");
        assertThat(option.brokerSymbol()).isEqualTo("AAPL");
        assertThat(option.tradingClass()).isEqualTo("AAPL");
        assertThat(option.marketDataType()).isEqualTo("MIDPOINT");

        Resolved stock = book.resolve("IB", "AAPL");
        assertThat(stock.marketDataType()).as("the stock has no rootSymbol, so its own record only")
                .isEqualTo("TRADES");
        assertThat(stock.tradingClass()).isNull();

        Resolved futureOption = book.resolve("IB", "LO_20240815_C_80");
        assertThat(futureOption.brokerSymbol()).isEqualTo("LO");
        assertThat(futureOption.routingExchange()).isEqualTo("NYMEX");
    }

    @Test
    void theBrokersOwnSymbolReplacesOurs() throws Exception {
        Resolved eur = replayUntil(samples(), t("2024-01-02T00:00:00Z")).resolve("IB", "EURUSD");
        assertThat(eur.brokerSymbol()).isEqualTo("EUR");
        assertThat(eur.sourceOf()).containsEntry("brokerSymbol", Source.INSTRUMENT);
    }

    @Test
    void aLaterRecordReplacesTheEarlierForItsKey() throws Exception {
        List<BrokerMapping> records = samples();
        assertThat(replayUntil(records, t("2024-05-31T00:00:00Z")).resolve("IB", "CL_202409").marketDataType())
                .isEqualTo("MIDPOINT");
        assertThat(replayUntil(records, t("2024-06-03T00:00:00Z")).resolve("IB", "CL_202409").marketDataType())
                .isEqualTo("TRADES");
        BrokerMappings book = replayUntil(records, t("2024-06-03T00:00:00Z"));
        assertThatThrownBy(() -> book.accept(record("IB", "ROOT", "CL", 1L, null, "NYMEX", "MIDPOINT", null)))
                .hasMessageContaining("is older than the one in force");
    }

    @Test
    void anotherBrokerSeesNothingButOurSymbol() throws Exception {
        Resolved other = replayUntil(samples(), t("2024-06-03T00:00:00Z")).resolve("OTHER", "CL_202409");
        assertThat(other.brokerSymbol()).isEqualTo("CL");
        assertThat(other.routingExchange()).isNull();
    }

    @Test
    void theStartupCheckFindsTheUnmappedInstrument() throws Exception {
        BrokerMappings book = replayUntil(samples(), t("2024-06-03T00:00:00Z"));
        List<String> all = master().stream().map(Instrument::instrumentId).collect(Collectors.toList());
        assertThat(book.missing("IB", "routingExchange", all)).containsExactly("UST_20340515_4.375");
        assertThatThrownBy(() -> book.requireComplete("IB", "routingExchange", all))
                .hasMessageContaining("1 instrument(s) have no routingExchange at IB: [UST_20340515_4.375]");
        assertThat(book.missing("IB", "longCutoffDate", List.of("CL_202409", "OJ_202407"))).isEmpty();
    }

    @Test
    void theSamplesRoundTripTheWire() throws Exception {
        DatumCodec codec = DatumCodec.instance();
        for (BrokerMapping m : samples()) {
            assertThat(codec.fromTaggedJson(codec.toTaggedJson(m))).isEqualTo(m);
        }
        assertThat(BrokerMapping.DATUM_KEY_FIELD).isEqualTo("mappingKey");
    }

    // ------------------------------------------------------------------ records

    private static BrokerMapping record(String broker, String level, String subject, long at, String symbol,
                                        String exchange, String data, String tradingClass) {
        return new BrokerMapping(BrokerMappings.key(broker, level, subject), at, at, broker, level, subject,
                                 symbol, exchange, data, tradingClass, null, null);
    }

    @Test
    void aRecordThatSaysNothingOrHasAMismatchedKeyIsRefused() throws Exception {
        BrokerMappings book = new BrokerMappings(master());
        assertThatThrownBy(() -> book.accept(record("IB", "ROOT", "CL", 1L, null, null, null, null)))
                .hasMessageContaining("the record sets no field, so it maps nothing");
        assertThatThrownBy(() -> book.accept(new BrokerMapping("IB|ROOT|OJ", 1L, 1L, "IB", "ROOT", "CL", null,
                                                               "NYMEX", null, null, null, null)))
                .hasMessageContaining("mappingKey 'IB|ROOT|OJ' does not match its fields, which give 'IB|ROOT|CL'");
        assertThatThrownBy(() -> book.accept(record("ib", "LEVEL", "CL", 1L, null, "NYMEX", null, null)))
                .hasMessageContaining("broker 'ib' is not upper-case")
                .hasMessageContaining("level 'LEVEL' is not ROOT or INSTRUMENT");
        assertThatThrownBy(() -> book.accept(record("IB", "ROOT", "ZZ", 1L, null, "NYMEX", null, null)))
                .hasMessageContaining("root 'ZZ' is the rootSymbol of no instrument in the master");
    }

    // ------------------------------------------------------------------ the file

    @Test
    void theColumnsAreFixed() {
        assertThatThrownBy(() -> BrokerMappingCsv.parse("Symbol,Exchange,WhatToShowInIBLive\n", "b.csv", List.of()))
                .hasMessageContaining("the columns must be broker,level,subject,asOfTime");
    }

    @Test
    void aCutoffOnARootOrAfterTheLastTradeDateIsRefused() throws Exception {
        String csv = HEAD
                + "IB,ROOT,CL,2024-01-02T00:00:00Z,,NYMEX,,,2024-08-14,\n"
                + "IB,INSTRUMENT,CL_202409,2024-01-02T00:00:00Z,,,,,2024-08-21,\n"
                + "IB,INSTRUMENT,AAPL,2024-01-02T00:00:00Z,,,,,,2024-08-21\n";
        assertThatThrownBy(() -> BrokerMappingCsv.parse(csv, "b.csv", master()))
                .hasMessageContaining("b.csv has 3 problem(s)")
                .hasMessageContaining("line 2: cutoff dates belong to one contract")
                .hasMessageContaining("line 3: longCutoffDate 2024-08-21 is after CL_202409's last trade date 2024-08-20")
                .hasMessageContaining("line 4: shortCutoffDate for AAPL, which has no lastTradeDate");
    }

    @Test
    void unknownSubjectsBadDatesAndDuplicatesAreRefused() throws Exception {
        String csv = HEAD
                + "IB,INSTRUMENT,MSFT,2024-01-02T00:00:00Z,,SMART,,,,\n"
                + "IB,ROOT,ZZ,2024-01-02T00:00:00Z,,SMART,,,,\n"
                + "IB,INSTRUMENT,CL_202409,2024-01-02T00:00:00Z,,,,,14/08/2024,\n"
                + "IB,INSTRUMENT,AAPL,2024-01-02T00:00:00Z,,SMART,,,,\n"
                + "IB,INSTRUMENT,AAPL,2024-01-02T00:00:00Z,,ISLAND,,,,\n";
        assertThatThrownBy(() -> BrokerMappingCsv.parse(csv, "b.csv", master()))
                .hasMessageContaining("line 2: instrument 'MSFT' is not in the master")
                .hasMessageContaining("line 3: root 'ZZ' is the rootSymbol of no instrument")
                .hasMessageContaining("line 4: longCutoffDate '14/08/2024' is not a YYYY-MM-DD date")
                .hasMessageContaining("line 6: IB|INSTRUMENT|AAPL at 2024-01-02T00:00:00Z is already given on line 5");
    }
}
