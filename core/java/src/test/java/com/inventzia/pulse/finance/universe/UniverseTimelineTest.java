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
package com.inventzia.pulse.finance.universe;

import com.inventzia.pulse.beacon.core.config.RunConfig;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;
import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;
import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a universe gateway publishes over a run, and when, from the sample universe. */
class UniverseTimelineTest {

    static Path samples() throws Exception {
        return Path.of(UniverseTimelineTest.class.getResource("/fixtures/universe/instruments.csv").toURI())
                   .getParent();
    }

    static UniverseData sampleData() throws Exception {
        return UniverseData.load(UniverseGatewayConfig.conventional(samples().toString()), null);
    }

    static long t(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    private static final long START = t("2024-03-01T00:00:00Z");
    private static final long END = t("2024-06-30T00:00:00Z");

    private static List<Datum> at(List<Datum> timeline, long time) {
        return timeline.stream().filter(d -> d.getDatumTime() == time).toList();
    }

    private static <D extends Datum> List<D> ofType(List<Datum> records, Class<D> type) {
        return records.stream().filter(type::isInstance).map(type::cast).toList();
    }

    // ------------------------------------------------------------------ the opening image

    @Test
    void everythingInForceAtTheStartIsPublishedAtTheStartWithItsLastChangeKept() throws Exception {
        List<Datum> timeline = UniverseTimeline.of(sampleData(), START, END);
        List<Datum> image = at(timeline, START);

        List<Instrument> instruments = ofType(image, Instrument.class);
        assertThat(instruments).extracting(Instrument::instrumentId).hasSize(12)
                .as("the Treasury is issued later").doesNotContain("UST_20340515_4.375");
        Instrument cl = instruments.stream().filter(i -> i.instrumentId().equals("CL_202409")).findFirst().orElseThrow();
        assertThat(cl.publicationTime()).isEqualTo(START);
        assertThat(cl.asOfTime()).as("when it last changed, kept").isEqualTo(t("2024-01-02T00:00:00Z"));

        assertThat(ofType(image, Universe.class)).extracting(Universe::universeId, Universe::asOfTime)
                .contains(org.assertj.core.groups.Tuple.tuple("US_EQTY", t("2024-01-02T00:00:00Z")),
                          org.assertj.core.groups.Tuple.tuple("SP500", t("2023-11-01T00:00:00Z")),
                          org.assertj.core.groups.Tuple.tuple("TRADED", t("2024-01-02T00:00:00Z")));
        assertThat(ofType(image, UniverseMember.class)).as("every member of every opening snapshot")
                .hasSize(1 + 1 + 1 + 2 + 7);

        assertThat(ofType(image, TradingRestriction.class)).extracting(TradingRestriction::restrictionKey)
                .containsExactlyInAnyOrder("ALL|VOD", "ALL|BTCUSD", "EGERIA|AAPL", "EGERIA|SPY", "EGERIA|4043");
        assertThat(ofType(image, BrokerMapping.class)).as("the CL root as it stood at the start")
                .filteredOn(m -> m.mappingKey().equals("IB|ROOT|CL"))
                .extracting(BrokerMapping::marketDataType).containsExactly("MIDPOINT");
        assertThat(image).allSatisfy(d -> assertThat(d.getDatumTime()).isEqualTo(START));
    }

    @Test
    void supersededHistoryIsNotPublishedAndALiftedRestrictionIsAbsent() throws Exception {
        long afterLift = t("2024-03-01T07:00:00Z");
        List<Datum> timeline = UniverseTimeline.of(sampleData(), afterLift, END);
        List<Datum> image = at(timeline, afterLift);
        assertThat(ofType(image, TradingRestriction.class)).extracting(TradingRestriction::restrictionKey)
                .as("the halt and its lift both precede the start: nothing to say")
                .doesNotContain("ALL|4043");
        assertThat(ofType(timeline, TradingRestriction.class)).extracting(TradingRestriction::restrictionKey)
                .doesNotContain("ALL|4043");
    }

    // ------------------------------------------------------------------ changes during the run

    @Test
    void changesDuringTheRunArePublishedAtTheirOwnTime() throws Exception {
        List<Datum> timeline = UniverseTimeline.of(sampleData(), START, END);

        List<Datum> halt = at(timeline, t("2024-03-01T05:00:00Z"));
        assertThat(ofType(halt, TradingRestriction.class)).extracting(TradingRestriction::longSide)
                .containsExactly("FROZEN");
        assertThat(ofType(at(timeline, t("2024-03-01T06:30:00Z")), TradingRestriction.class))
                .extracting(TradingRestriction::longSide).as("the lift, during the run").containsExactly("OPEN");

        List<Datum> issue = at(timeline, t("2024-05-15T00:00:00Z"));
        assertThat(issue.get(0)).as("the instrument before anything that names it")
                .isInstanceOfSatisfying(Instrument.class, i -> assertThat(i.instrumentId()).isEqualTo("UST_20340515_4.375"));
        assertThat(ofType(issue, InstrumentIdentifier.class)).extracting(InstrumentIdentifier::scheme)
                .containsExactly("BBG_TICKER", "ISIN", "CUSIP");
        assertThat(ofType(issue, Universe.class)).extracting(Universe::memberCount).containsExactly(8);

        assertThat(ofType(at(timeline, t("2024-06-03T00:00:00Z")), Universe.class))
                .extracting(Universe::universeId, Universe::memberCount)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("US_EQTY", 1));
        assertThat(ofType(at(timeline, t("2024-06-03T00:00:00Z")), BrokerMapping.class))
                .extracting(BrokerMapping::marketDataType).containsExactly("TRADES");
    }

    @Test
    void atOneInstantReferencedRecordsComeFirstAndMembersFollowTheirHeader() throws Exception {
        List<Datum> timeline = UniverseTimeline.of(sampleData(), START, END);
        List<Class<?>> order = List.of(Instrument.class, InstrumentIdentifier.class, BrokerMapping.class,
                                       Universe.class, UniverseMember.class, TradingRestriction.class);
        for (long time : timeline.stream().map(Datum::getDatumTime).distinct().toList()) {
            List<Datum> group = at(timeline, time);
            int last = 0;
            for (Datum d : group) {
                int rank = order.indexOf(d.getClass());
                if (rank == order.indexOf(UniverseMember.class)) rank = order.indexOf(Universe.class);
                assertThat(rank).as("order at " + Instant.ofEpochMilli(time)).isGreaterThanOrEqualTo(last);
                last = rank;
            }
            Universe open = null;
            int remaining = 0;
            for (Datum d : group) {
                if (d instanceof Universe u) {
                    assertThat(remaining).isZero();
                    open = u;
                    remaining = u.memberCount();
                } else if (d instanceof UniverseMember m) {
                    assertThat(m.universeId()).isEqualTo(open.universeId());
                    remaining--;
                }
            }
            assertThat(remaining).isZero();
        }
        assertThat(timeline).extracting(Datum::getDatumTime).isSorted();
    }

    @Test
    void nothingAfterTheEndIsPublished() throws Exception {
        List<Datum> timeline = UniverseTimeline.of(sampleData(), START, t("2024-05-31T00:00:00Z"));
        assertThat(timeline).allSatisfy(d -> assertThat(d.getDatumTime()).isLessThanOrEqualTo(t("2024-05-31T00:00:00Z")));
        assertThat(ofType(timeline, Universe.class)).extracting(Universe::universeId)
                .as("the June US_EQTY snapshot is after the end").containsOnlyOnce("US_EQTY");
    }

    // ------------------------------------------------------------------ across files

    @Test
    void aRecordPublishedBeforeTheInstrumentItNamesIsRefusedForThatRunOnly(@TempDir Path dir) throws Exception {
        for (String f : List.of("instruments.csv", "identifiers.csv", "universes.csv", "broker_mappings.csv")) {
            Files.copy(samples().resolve(f), dir.resolve(f));
        }
        Files.writeString(dir.resolve("restrictions.csv"),
                "scope,instrumentId,asOfTime,longSide,shortSide,reason\n"
                + "ALL,UST_20340515_4.375,2024-04-01T00:00:00Z,FROZEN,FROZEN,before issue\n");
        UniverseData data = UniverseData.load(UniverseGatewayConfig.conventional(dir.toString()), null);
        assertThatThrownBy(() -> UniverseTimeline.of(data, START, END))
                .hasMessageContaining("restriction ALL|UST_20340515_4.375 would be published at 2024-04-01T00:00:00Z, "
                                      + "before UST_20340515_4.375 is (2024-05-15T00:00:00Z)");
        assertThat(UniverseTimeline.of(data, t("2024-06-01T00:00:00Z"), END))
                .as("a run starting after both: both in the opening image, the instrument first")
                .isNotEmpty();
    }

    @Test
    void aMembershipOlderThanTheInstrumentsLastChangeIsFine() throws Exception {
        // SP500|AAPL is dated 2023-11-01 and AAPL's description 2024-01-02: asOfTime is when a record
        // last changed, so AAPL existed in 2023. Both go out at the start, the instrument first.
        List<Datum> timeline = UniverseTimeline.of(sampleData(), START, END);
        assertThat(timeline.stream().filter(d -> d instanceof UniverseMember m && m.memberKey().equals("SP500|AAPL")))
                .singleElement().extracting(Datum::getDatumTime).isEqualTo(START);
    }

    // ------------------------------------------------------------------ the gateway and its configuration

    @Test
    void theGatewayExposesEveryTopicAndKeyForSubscription() throws Exception {
        UniverseGateway g = new UniverseGateway("universe", sampleData(), UniverseTopics.defaults(), START, END);
        UniverseTopics topics = g.topics();
        assertThat(g.keys(topics.instruments())).hasSize(13).contains("UST_20340515_4.375");
        assertThat(g.keys(topics.restrictions())).contains("ALL|4043", "EGERIA|AAPL");
        assertThat(g.keys(topics.universeMembers())).contains("TRADED|UST_20340515_4.375", "SP500|AAPL");
        assertThat(g.subscriptions()).containsOnlyKeys(topics.all().toArray(new com.inventzia.pulse.beacon.core.Topic<?>[0]));
        assertThat(g.timeline()).hasSameSizeAs(UniverseTimeline.of(sampleData(), START, END));
    }

    @Test
    void aRelativeDirectoryResolvesAgainstTheConfigurationFile(@TempDir Path dir) throws Exception {
        Path universe = Files.createDirectories(dir.resolve("refdata"));
        for (String f : List.of("instruments.csv", "identifiers.csv", "universes.csv", "restrictions.csv",
                                "broker_mappings.csv")) {
            Files.copy(samples().resolve(f), universe.resolve(f));
        }
        Path yaml = dir.resolve("run.yaml");
        Files.writeString(yaml, """
                components:
                  universe:
                    kind: UniverseGateway
                    directory: refdata
                    instruments: instruments.csv
                    identifiers: identifiers.csv
                    restrictions: restrictions.csv
                """);
        UniverseGateway g = UniverseGateway.fromConfig("universe", RunConfig.load(yaml), "universe", START, END);
        assertThat(g.keys(g.topics().instruments())).hasSize(13);
        assertThat(g.keys(g.topics().universes())).as("universes.csv not named, not published").isEmpty();
        assertThat(g.subscriptions()).doesNotContainKey(g.topics().universes());
        assertThat(g.keys(g.topics().restrictions())).isNotEmpty();
    }

    @Test
    void aConfigurationWithoutTheMasterIsRefused() {
        RunConfig config = RunConfig.parse("""
                components:
                  universe:
                    kind: UniverseGateway
                    directory: x
                    instruments: null
                """);
        assertThatThrownBy(() -> UniverseGatewayConfig.from(config, "universe"))
                .hasStackTraceContaining("the instrument master is required");
    }

    // ------------------------------------------------------------------ the view

    @Test
    void theViewReplayedToATimeAnswersEveryQuestion() throws Exception {
        UniverseView view = new UniverseView();
        for (Datum d : UniverseTimeline.of(sampleData(), START, END)) {
            if (d.getDatumTime() > t("2024-05-15T00:00:00Z")) break;
            assertThat(view.apply(d)).isTrue();
        }
        assertThat(view.instruments()).hasSize(13);
        assertThat(view.instrument("OJ_202407")).get().extracting(i -> i.contractMultiplier().multiply(i.priceUnitFactor()))
                .isEqualTo(new BigDecimal("150.00"));
        assertThat(view.identifiers().instrumentOf("IB_CONID", "345678901")).contains("CL_202409");
        assertThat(view.instrumentsIn("TRADED")).extracting(Instrument::instrumentId)
                .hasSize(8).contains("UST_20340515_4.375");
        assertThat(view.sets().universesOf("AAPL")).containsExactly("NDQ100", "SP500", "US_EQTY");
        assertThat(view.restrictions().permits("EGERIA", "4043", BigDecimal.valueOf(300), BigDecimal.valueOf(-300)).allowed())
                .as("halt lifted, liquidation proceeds").isTrue();
        assertThat(view.brokers().resolve("IB", "CL_202409").routingExchange()).isEqualTo("NYMEX");
        assertThat(view.lastPublicationTime()).contains(t("2024-05-15T00:00:00Z"));
        assertThat(view.apply(new com.inventzia.pulse.data.schemas.platform.HeartBeat("x", 1L)))
                .as("not a universe record").isFalse();
    }

    @Test
    void anOlderInstrumentDoesNotReplaceANewerOne() throws Exception {
        UniverseView view = new UniverseView();
        Instrument cl = sampleData().instruments().stream()
                .filter(i -> i.instrumentId().equals("CL_202409")).findFirst().orElseThrow();
        view.apply(cl);
        Instrument older = new Instrument(cl.instrumentId(), cl.asOfTime() - 1, cl.asOfTime() - 1,
                cl.instrumentType(), cl.currency(), BigDecimal.ONE, cl.priceUnitFactor(), cl.tickSize(),
                cl.quantityScale(), cl.priceScale(), cl.roundLot(), cl.oddLotAllowed(), cl.exchangeId(),
                cl.mainFactor(), cl.subFactor(), cl.region(), cl.rootSymbol(), cl.underlyingId(),
                cl.baseAsset(), cl.contractMonth(), cl.lastTradeDate(), cl.firstNoticeDate(),
                cl.settlementType(), cl.strike(), cl.optionRight(), cl.exerciseStyle(), cl.maturityDate(),
                cl.couponRate(), cl.couponFrequency(), cl.faceValue(), cl.dayCountConvention(), cl.description());
        view.apply(older);
        assertThat(view.instrument("CL_202409")).get().extracting(Instrument::contractMultiplier)
                .isEqualTo(new BigDecimal("1000"));
        assertThat(view.instruments().keySet().stream().collect(Collectors.toList())).containsExactly("CL_202409");
    }

    @Test
    void aClientHoldingPartOfTheUniverseKeepsRecordsAboutInstrumentsItNeverReceived() throws Exception {
        UniverseView view = new UniverseView();
        for (Datum d : UniverseTimeline.of(sampleData(), START, START)) {
            if (d instanceof Instrument i && i.instrumentId().equals("BTCUSD")) continue;
            view.apply(d);
        }
        assertThat(view.instrument("BTCUSD")).isEmpty();
        assertThat(view.identifiers().valueOf("YAHOO", "BTCUSD")).contains("BTC-USD");
        assertThatThrownBy(() -> view.brokers().resolve("IB", "BTCUSD"))
                .as("kept, but not resolvable without the instrument").hasMessageContaining("not in the master");
        assertThat(view.brokers().resolve("IB", "EURUSD").brokerSymbol()).isEqualTo("EUR");
    }
}
