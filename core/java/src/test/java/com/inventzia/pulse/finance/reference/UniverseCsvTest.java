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

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.datum.DatumCodec;
import com.inventzia.pulse.finance.schemas.reference.Instrument;
import com.inventzia.pulse.finance.schemas.reference.Universe;
import com.inventzia.pulse.finance.schemas.reference.UniverseMember;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Universes as named, dated, complete sets: the file, and the sets a consumer holds. */
class UniverseCsvTest {

    private static String resource(String name) throws Exception {
        try (InputStream in = UniverseCsvTest.class.getResourceAsStream("/fixtures/universe/" + name)) {
            assertThat(in).as(name + " on the test classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Set<String> master() throws Exception {
        return InstrumentCsv.parse(resource("instruments.csv"), "instruments.csv").stream()
                .map(Instrument::instrumentId).collect(Collectors.toSet());
    }

    private static UniverseCsv.Contents samples() throws Exception {
        return UniverseCsv.parse(resource("universes.csv"), "universes.csv", master());
    }

    private static long t(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    /** Feed records in publication order, stopping once the clock passes {@code until}. */
    private static UniverseSets replayUntil(UniverseCsv.Contents c, long until) {
        UniverseSets sets = new UniverseSets();
        for (Datum d : c.publicationOrder()) {
            if (d instanceof Universe u) {
                if (u.asOfTime() > until) break;
                sets.accept(u);
            } else {
                sets.accept((UniverseMember) d);
            }
        }
        return sets;
    }

    private static final String HEAD = "universeId,asOfTime,instrumentId\n";
    private static final Set<String> AAPL_CL = Set.of("AAPL", "CL_202409");

    // ------------------------------------------------------------------ the samples

    @Test
    void theSamplesDeriveOneHeaderPerSnapshotWithItsCount() throws Exception {
        UniverseCsv.Contents c = samples();
        assertThat(c.universes()).extracting(Universe::universeId, Universe::memberCount).containsExactlyInAnyOrder(
                org.assertj.core.groups.Tuple.tuple("SP500", 1), org.assertj.core.groups.Tuple.tuple("NDQ100", 1),
                org.assertj.core.groups.Tuple.tuple("FTSE100", 1), org.assertj.core.groups.Tuple.tuple("US_EQTY", 2),
                org.assertj.core.groups.Tuple.tuple("US_EQTY", 1), org.assertj.core.groups.Tuple.tuple("TRADED", 7),
                org.assertj.core.groups.Tuple.tuple("TRADED", 8));
        assertThat(c.members()).hasSize(21);
        assertThat(c.universes()).filteredOn(u -> u.universeId().equals("SP500"))
                .extracting(Universe::description).containsExactly("S&P 500 constituents (sample subset)");
        assertThat(c.members()).extracting(UniverseMember::memberKey).contains("SP500|AAPL", "TRADED|UST_20340515_4.375");
    }

    @Test
    void publicationOrderIsByTimeWithEachHeaderBeforeItsMembers() throws Exception {
        List<Datum> order = samples().publicationOrder();
        long last = Long.MIN_VALUE;
        Universe open = null;
        int remaining = 0;
        for (Datum d : order) {
            if (d instanceof Universe u) {
                assertThat(remaining).as("the previous snapshot's members all came first").isZero();
                assertThat(u.asOfTime()).isGreaterThanOrEqualTo(last);
                last = u.asOfTime();
                open = u;
                remaining = u.memberCount();
            } else {
                UniverseMember m = (UniverseMember) d;
                assertThat(open).isNotNull();
                assertThat(m.universeId()).isEqualTo(open.universeId());
                assertThat(m.asOfTime()).isEqualTo(open.asOfTime());
                remaining--;
            }
        }
        assertThat(remaining).isZero();
    }

    @Test
    void membershipIsPointInTimeAndALaterSnapshotReplacesTheEarlier() throws Exception {
        UniverseCsv.Contents c = samples();

        UniverseSets jan = replayUntil(c, t("2024-01-02T00:00:00Z"));
        assertThat(jan.members("US_EQTY")).containsExactlyInAnyOrder("AAPL", "SPY");
        assertThat(jan.members("TRADED")).hasSize(7).doesNotContain("UST_20340515_4.375");
        assertThat(jan.universesOf("AAPL")).as("the original's Index..Index_4, unbounded")
                .containsExactly("NDQ100", "SP500", "US_EQTY");

        UniverseSets may = replayUntil(c, t("2024-05-15T00:00:00Z"));
        assertThat(may.members("TRADED")).as("the Treasury joins on its issue date")
                .hasSize(8).contains("UST_20340515_4.375");

        UniverseSets june = replayUntil(c, t("2024-06-03T00:00:00Z"));
        assertThat(june.members("US_EQTY")).as("absent from the new snapshot means left")
                .containsExactly("AAPL");
        assertThat(june.contains("US_EQTY", "SPY")).isFalse();
        assertThat(june.inForce("US_EQTY")).get().extracting(Universe::asOfTime)
                .isEqualTo(t("2024-06-03T00:00:00Z"));
        assertThat(june.universesOf("SPY")).isEmpty();
    }

    @Test
    void bothRecordsRoundTripTheWire() throws Exception {
        DatumCodec codec = DatumCodec.instance();
        UniverseCsv.Contents c = samples();
        assertThat(codec.fromTaggedJson(codec.toTaggedJson(c.universes().get(0)))).isEqualTo(c.universes().get(0));
        assertThat(codec.fromTaggedJson(codec.toTaggedJson(c.members().get(0)))).isEqualTo(c.members().get(0));
        assertThat(Universe.DATUM_KEY_FIELD).isEqualTo("universeId");
        assertThat(UniverseMember.DATUM_KEY_FIELD).isEqualTo("memberKey");
    }

    // ------------------------------------------------------------------ the file

    @Test
    void theColumnsAreFixed() {
        assertThatThrownBy(() -> UniverseCsv.parse("universeId,instrumentId,asOfTime\n", "u.csv", AAPL_CL))
                .hasMessageContaining("columns must be universeId,asOfTime,instrumentId");
        assertThatThrownBy(() -> UniverseCsv.parse("universeId,asOfTime,instrumentId,Index_2\n", "u.csv", AAPL_CL))
                .hasMessageContaining("optionally description");
    }

    @Test
    void anInstrumentOutsideTheMasterIsRefused() {
        assertThatThrownBy(() -> UniverseCsv.parse(HEAD + "SP500,2023-11-01T00:00:00Z,MSFT\n", "u.csv", AAPL_CL))
                .hasMessageContaining("line 2: instrument 'MSFT' is not in the master");
    }

    @Test
    void theOldIndexNamesAreRefusedWithTheRule() {
        assertThatThrownBy(() -> UniverseCsv.parse(HEAD + "S&P500,2023-11-01T00:00:00Z,AAPL\n", "u.csv", AAPL_CL))
                .hasMessageContaining("universeId 'S&P500' is not upper-case letters");
    }

    @Test
    void anInstrumentTwiceInOneSnapshotIsRefusedButInTwoSnapshotsIsFine() {
        String twice = HEAD + "SP500,2023-11-01T00:00:00Z,AAPL\nSP500,2023-11-01T00:00:00Z,AAPL\n";
        assertThatThrownBy(() -> UniverseCsv.parse(twice, "u.csv", AAPL_CL))
                .hasMessageContaining("line 3: AAPL is already in SP500 at 2023-11-01T00:00:00Z on line 2");
        String two = HEAD + "SP500,2023-11-01T00:00:00Z,AAPL\nSP500,2024-01-02T00:00:00Z,AAPL\n";
        assertThat(UniverseCsv.parse(two, "u.csv", AAPL_CL).universes()).hasSize(2);
    }

    @Test
    void rowsOfASnapshotNeedNotBeAdjacent() {
        String csv = HEAD + "A,2024-01-02T00:00:00Z,AAPL\nB,2024-01-02T00:00:00Z,AAPL\n"
                     + "A,2024-01-02T00:00:00Z,CL_202409\n";
        assertThat(UniverseCsv.parse(csv, "u.csv", AAPL_CL).universes())
                .filteredOn(u -> u.universeId().equals("A")).extracting(Universe::memberCount).containsExactly(2);
    }

    @Test
    void disagreeingDescriptionsOfOneSnapshotAreRefused() {
        String csv = "universeId,asOfTime,instrumentId,description\n"
                     + "A,2024-01-02T00:00:00Z,AAPL,one\nA,2024-01-02T00:00:00Z,CL_202409,two\n";
        assertThatThrownBy(() -> UniverseCsv.parse(csv, "u.csv", AAPL_CL))
                .hasMessageContaining("line 3: description of A at 2024-01-02T00:00:00Z disagrees with line 2");
    }

    @Test
    void aTimeWithoutAZoneIsRefused() {
        assertThatThrownBy(() -> UniverseCsv.parse(HEAD + "A,2024-01-02,AAPL\n", "u.csv", AAPL_CL))
                .hasMessageContaining("asOfTime '2024-01-02' is not an ISO 8601 instant");
    }

    // ------------------------------------------------------------------ the sets

    @Test
    void aSnapshotIsNotVisibleUntilItsLastMemberArrives() {
        UniverseSets s = new UniverseSets();
        s.accept(new Universe("A", 1L, 1L, 2, null));
        s.accept(UniverseCsv.member("A", 1L, "AAPL"));
        assertThat(s.members("A")).as("half-delivered").isEmpty();
        s.accept(UniverseCsv.member("A", 1L, "CL_202409"));
        assertThat(s.members("A")).containsExactlyInAnyOrder("AAPL", "CL_202409");

        s.accept(new Universe("A", 2L, 2L, 1, null));
        s.accept(UniverseCsv.member("A", 2L, "AAPL"));
        assertThat(s.members("A")).containsExactly("AAPL");
    }

    @Test
    void whileTheNextSnapshotAssemblesTheOldOneStaysInForce() {
        UniverseSets s = new UniverseSets();
        s.accept(new Universe("A", 1L, 1L, 1, null));
        s.accept(UniverseCsv.member("A", 1L, "AAPL"));
        s.accept(new Universe("A", 2L, 2L, 2, null));
        s.accept(UniverseCsv.member("A", 2L, "CL_202409"));
        assertThat(s.members("A")).containsExactly("AAPL");
    }

    @Test
    void outOfOrderOrSurplusRecordsAreRefused() {
        UniverseSets s = new UniverseSets();
        assertThatThrownBy(() -> s.accept(UniverseCsv.member("A", 1L, "AAPL")))
                .hasMessageContaining("belongs to no announced snapshot of A");

        s.accept(new Universe("A", 5L, 5L, 1, null));
        assertThatThrownBy(() -> s.accept(UniverseCsv.member("A", 4L, "AAPL")))
                .as("a member of another snapshot").hasMessageContaining("no announced snapshot");
        assertThatThrownBy(() -> s.accept(new Universe("A", 6L, 6L, 1, null)))
                .hasMessageContaining("still incomplete (0 of 1 members)");
        s.accept(UniverseCsv.member("A", 5L, "AAPL"));
        assertThatThrownBy(() -> s.accept(UniverseCsv.member("A", 5L, "CL_202409")))
                .as("beyond the count").hasMessageContaining("no announced snapshot");
        assertThatThrownBy(() -> s.accept(new Universe("A", 5L, 5L, 1, null)))
                .hasMessageContaining("is not newer than the one in force");
        assertThatThrownBy(() -> s.accept(new Universe("B", 1L, 1L, 0, null)))
                .hasMessageContaining("a snapshot has at least one");
    }

    @Test
    void aDuplicateMemberOrAMismatchedKeyIsRefused() {
        UniverseSets s = new UniverseSets();
        s.accept(new Universe("A", 1L, 1L, 2, null));
        s.accept(UniverseCsv.member("A", 1L, "AAPL"));
        assertThatThrownBy(() -> s.accept(UniverseCsv.member("A", 1L, "AAPL")))
                .hasMessageContaining("member A|AAPL arrived twice");
        assertThatThrownBy(() -> s.accept(new UniverseMember("A|SPY", 1L, 1L, "A", "CL_202409")))
                .hasMessageContaining("memberKey 'A|SPY' does not match its fields, which give 'A|CL_202409'");
    }
}
