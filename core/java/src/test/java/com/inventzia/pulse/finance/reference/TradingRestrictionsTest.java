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
import com.inventzia.pulse.finance.reference.TradingRestrictions.Decision;
import com.inventzia.pulse.finance.reference.TradingRestrictions.Permission;
import com.inventzia.pulse.finance.reference.TradingRestrictions.SideRule;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.inventzia.pulse.finance.reference.TradingRestrictions.SideState.CLOSE;
import static com.inventzia.pulse.finance.reference.TradingRestrictions.SideState.FROZEN;
import static com.inventzia.pulse.finance.reference.TradingRestrictions.SideState.OPEN;
import static com.inventzia.pulse.finance.reference.TradingRestrictions.SideState.REDUCE_ONLY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The original's tradeability, as side states: the file, the combination, and the order check. */
class TradingRestrictionsTest {

    private static String resource(String name) throws Exception {
        try (InputStream in = TradingRestrictionsTest.class.getResourceAsStream("/fixtures/universe/" + name)) {
            assertThat(in).as(name + " on the test classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Set<String> master() throws Exception {
        return InstrumentCsv.parse(resource("instruments.csv"), "instruments.csv").stream()
                .map(Instrument::instrumentId).collect(Collectors.toSet());
    }

    private static long t(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    private static TradingRestrictions replayUntil(List<TradingRestriction> records, long until) {
        TradingRestrictions book = new TradingRestrictions();
        for (TradingRestriction r : records) {
            if (r.asOfTime() > until) break;
            book.accept(r);
        }
        return book;
    }

    private static BigDecimal q(long n) {
        return BigDecimal.valueOf(n);
    }

    private static final String HEAD = "scope,instrumentId,asOfTime,longSide,shortSide,reason\n";
    private static final Set<String> IDS = Set.of("AAPL", "VOD", "4043");

    // ------------------------------------------------------------------ the order check

    @Test
    void reduceOnlyAllowsSellingALongButNotBuyingMore() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("ALL", "AAPL", 1L, REDUCE_ONLY, REDUCE_ONLY, null));

        assertThat(book.permits("S", "AAPL", q(100), q(-60)).allowed()).isTrue();
        assertThat(book.permits("S", "AAPL", q(100), q(10)))
                .isEqualTo(new Decision(false, "the long side of AAPL may not increase (it is reduce-only)"));
        assertThat(book.permits("S", "AAPL", q(100), q(-160)))
                .as("selling through zero opens a short, which the short side forbids")
                .isEqualTo(new Decision(false, "the short side of AAPL may not increase (it is reduce-only)"));
        assertThat(book.permits("S", "AAPL", q(-50), q(20)).allowed()).as("buying back a short").isTrue();
        assertThat(book.permits("S", "AAPL", q(0), q(0)).allowed()).isTrue();
    }

    @Test
    void noNewShortsStillAllowsFlippingFromAShortToALong() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("ALL", "VOD", 1L, OPEN, REDUCE_ONLY, "HTB"));
        assertThat(book.permits("S", "VOD", q(0), q(-1)).allowed()).as("the original's canShort false").isFalse();
        assertThat(book.permits("S", "VOD", q(100), q(-100)).allowed()).as("down to flat").isTrue();
        assertThat(book.permits("S", "VOD", q(-30), q(80)).allowed()).as("short reduced, long opened").isTrue();
    }

    @Test
    void frozenRefusesEitherDirection() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("S", "AAPL", 1L, FROZEN, FROZEN, null));
        assertThat(book.permits("S", "AAPL", q(100), q(-1)))
                .isEqualTo(new Decision(false, "the long side of AAPL is frozen"));
        assertThat(book.permits("S", "AAPL", q(100), q(1)).allowed()).isFalse();
        assertThat(book.permits("OTHER", "AAPL", q(100), q(1)).allowed())
                .as("a strategy's record binds only that strategy").isTrue();
    }

    @Test
    void closeOwesTheFlatteningOrderAndRefusesIncreases() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("S", "AAPL", 1L, CLOSE, CLOSE, "LIQUIDATE"));
        assertThat(book.requiredToClose("S", "AAPL", q(100))).contains(q(-100));
        assertThat(book.requiredToClose("S", "AAPL", q(-40))).contains(q(40));
        assertThat(book.requiredToClose("S", "AAPL", q(0))).isEmpty();
        assertThat(book.permits("S", "AAPL", q(100), q(-100)).allowed()).isTrue();
        assertThat(book.permits("S", "AAPL", q(100), q(5)))
                .isEqualTo(new Decision(false, "the long side of AAPL may not increase (it must be closed)"));
    }

    @Test
    void aCloseOnOneSideOnlyOwesNothingForTheOtherSide() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("ALL", "AAPL", 1L, CLOSE, OPEN, null));
        assertThat(book.requiredToClose("S", "AAPL", q(-40))).isEmpty();
        assertThat(book.requiredToClose("S", "AAPL", q(40))).contains(q(-40));
    }

    @Test
    void quantitiesAreExactDecimals() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("ALL", "AAPL", 1L, OPEN, REDUCE_ONLY, null));
        assertThat(book.permits("S", "AAPL", new BigDecimal("0.015"), new BigDecimal("-0.015")).allowed()).isTrue();
        assertThat(book.permits("S", "AAPL", new BigDecimal("0.015"), new BigDecimal("-0.01500001")).allowed())
                .isFalse();
    }

    // ------------------------------------------------------------------ the combination

    @Test
    void aHaltAndALiquidationTogetherOweTheCloseButRefuseToTradeIt() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("ALL", "4043", 1L, FROZEN, FROZEN, "HALT"));
        book.accept(TradingRestrictions.of("EGERIA", "4043", 1L, CLOSE, CLOSE, "LIQUIDATE"));

        assertThat(book.effective("EGERIA", "4043").longSide())
                .as("neither fact lost").isEqualTo(new SideRule(Permission.NONE, true));
        assertThat(book.requiredToClose("EGERIA", "4043", q(300))).contains(q(-300));
        assertThat(book.permits("EGERIA", "4043", q(300), q(-300)))
                .isEqualTo(new Decision(false, "the long side of 4043 is frozen, though it must be "
                                               + "closed once trading resumes"));
        assertThat(book.effective("OTHER", "4043").longSide())
                .as("other strategies are halted, not liquidating").isEqualTo(new SideRule(Permission.NONE, false));
    }

    @Test
    void aFirmWideCloseSurvivesAStrategysFreeze() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("ALL", "4043", 1L, CLOSE, CLOSE, "delisting"));
        book.accept(TradingRestrictions.of("EGERIA", "4043", 1L, FROZEN, FROZEN, "strategy paused"));
        assertThat(book.effective("EGERIA", "4043").shortSide())
                .as("the order of combination loses neither fact").isEqualTo(new SideRule(Permission.NONE, true));
        assertThat(book.requiredToClose("EGERIA", "4043", q(-50))).contains(q(50));
    }

    @Test
    void theTighterPermissionWinsPerSide() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("ALL", "AAPL", 1L, OPEN, REDUCE_ONLY, null));
        book.accept(TradingRestrictions.of("S", "AAPL", 1L, REDUCE_ONLY, OPEN, null));
        assertThat(book.effective("S", "AAPL").longSide().permission()).isEqualTo(Permission.REDUCE);
        assertThat(book.effective("S", "AAPL").shortSide().permission()).isEqualTo(Permission.REDUCE);
        assertThat(book.effective("S", "VOD").isUnrestricted()).as("no record means open").isTrue();
    }

    @Test
    void aLaterRecordReplacesAndOpenLifts() {
        TradingRestrictions book = new TradingRestrictions();
        book.accept(TradingRestrictions.of("ALL", "AAPL", 1L, FROZEN, FROZEN, "HALT"));
        book.accept(TradingRestrictions.of("ALL", "AAPL", 2L, OPEN, OPEN, "lifted"));
        assertThat(book.effective("S", "AAPL").isUnrestricted()).isTrue();
        assertThatThrownBy(() -> book.accept(TradingRestrictions.of("ALL", "AAPL", 1L, FROZEN, FROZEN, null)))
                .hasMessageContaining("is older than the one in force");
    }

    @Test
    void aBadRecordIsRefused() {
        TradingRestrictions book = new TradingRestrictions();
        assertThatThrownBy(() -> book.accept(new TradingRestriction("ALL|SPY", 1L, 1L, "ALL", "AAPL", "OPEN",
                                                                    "SHORT_ONLY", null)))
                .hasMessageContaining("restrictionKey 'ALL|SPY' does not match its fields, which give 'ALL|AAPL'")
                .hasMessageContaining("shortSide 'SHORT_ONLY' is not OPEN, REDUCE_ONLY, FROZEN or CLOSE");
    }

    // ------------------------------------------------------------------ the samples

    @Test
    void theSamplesReplayToTheRightStateAtEachTime() throws Exception {
        List<TradingRestriction> records = RestrictionCsv.parse(resource("restrictions.csv"),
                                                                "restrictions.csv", master());
        assertThat(records).hasSize(7);
        assertThat(records).extracting(TradingRestriction::asOfTime).isSorted();

        TradingRestrictions jan = replayUntil(records, t("2024-01-02T00:00:00Z"));
        assertThat(jan.permits("EGERIA", "VOD", q(0), q(-10)).allowed()).isFalse();
        assertThat(jan.requiredToClose("EGERIA", "AAPL", q(100))).contains(q(-100));
        assertThat(jan.permits("EGERIA", "SPY", q(0), q(10)).allowed()).isFalse();
        assertThat(jan.permits("OTHER", "SPY", q(0), q(10)).allowed()).isTrue();

        TradingRestrictions halted = replayUntil(records, t("2024-03-01T05:00:00Z"));
        assertThat(halted.requiredToClose("EGERIA", "4043", q(300))).contains(q(-300));
        assertThat(halted.permits("EGERIA", "4043", q(300), q(-300)).allowed()).isFalse();

        TradingRestrictions lifted = replayUntil(records, t("2024-03-01T06:30:00Z"));
        assertThat(lifted.permits("EGERIA", "4043", q(300), q(-300)).allowed())
                .as("the halt lifted, the liquidation proceeds").isTrue();
        assertThat(lifted.permits("OTHER", "4043", q(0), q(100)).allowed()).isTrue();

        DatumCodec codec = DatumCodec.instance();
        assertThat(codec.fromTaggedJson(codec.toTaggedJson(records.get(0)))).isEqualTo(records.get(0));
        assertThat(TradingRestriction.DATUM_KEY_FIELD).isEqualTo("restrictionKey");
    }

    // ------------------------------------------------------------------ the file

    @Test
    void theColumnsAreFixed() {
        assertThatThrownBy(() -> RestrictionCsv.parse("scope,instrumentId,asOfTime,longCanBuy\n", "r.csv", IDS))
                .hasMessageContaining("the columns must be scope,instrumentId,asOfTime,longSide,shortSide,reason");
    }

    @Test
    void everyProblemIsReportedWithItsLine() {
        String csv = HEAD + "ALL,MSFT,2024-01-02T00:00:00Z,OPEN,FROZEN,\n"
                     + "ALL,AAPL,2024-01-02,OPEN,FROZEN,\n"
                     + "ALL,VOD,2024-01-02T00:00:00Z,MUST_SELL,FROZEN,\n";
        assertThatThrownBy(() -> RestrictionCsv.parse(csv, "r.csv", IDS))
                .hasMessageContaining("r.csv has 3 problem(s)")
                .hasMessageContaining("line 2: instrument 'MSFT' is not in the master")
                .hasMessageContaining("line 3: asOfTime '2024-01-02'")
                .hasMessageContaining("line 4: longSide 'MUST_SELL' is not OPEN, REDUCE_ONLY, FROZEN or CLOSE");
    }

    @Test
    void twoRowsForOneKeyAtOneTimeAreRefused() {
        String csv = HEAD + "ALL,AAPL,2024-01-02T00:00:00Z,OPEN,FROZEN,\nALL,AAPL,2024-01-02T00:00:00Z,FROZEN,FROZEN,\n";
        assertThatThrownBy(() -> RestrictionCsv.parse(csv, "r.csv", IDS))
                .hasMessageContaining("line 3: ALL|AAPL at 2024-01-02T00:00:00Z is already given on line 2");
    }

    @Test
    void aLiftWithNothingToLiftIsRefused() {
        String csv = HEAD + "ALL,AAPL,2024-01-02T00:00:00Z,OPEN,OPEN,\n";
        assertThatThrownBy(() -> RestrictionCsv.parse(csv, "r.csv", IDS))
                .hasMessageContaining("ALL|AAPL at 2024-01-02T00:00:00Z: OPEN on both sides lifts nothing");
        String lifted = HEAD + "ALL,AAPL,2024-01-03T00:00:00Z,OPEN,OPEN,lift\nALL,AAPL,2024-01-02T00:00:00Z,FROZEN,FROZEN,halt\n";
        assertThat(RestrictionCsv.parse(lifted, "r.csv", IDS)).as("rows in any order; judged by time")
                .extracting(TradingRestriction::longSide).containsExactly("FROZEN", "OPEN");
    }
}
