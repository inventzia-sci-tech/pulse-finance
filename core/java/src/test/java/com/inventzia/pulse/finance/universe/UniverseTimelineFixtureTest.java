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

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.datum.DatumCodec;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.inventzia.pulse.finance.universe.UniverseTimelineTest.t;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins what the Java universe gateway publishes over the sample run, as tagged JSON, so the Python
 * universe client is tested on exactly the stream it would receive: the same records, in the same
 * order, with the same publication times.
 *
 * <p>The fixture lives with the other universe samples, shared by both languages. Regenerate it
 * after an intended change with {@code -Dpulse.regenFixtures=true}; otherwise any difference fails
 * here, before the Python side is tested against a stale stream.
 */
class UniverseTimelineFixtureTest {

    static final String FIXTURE = "timeline_2024-03-01_2024-06-30.jsonl";

    private static Path fixture() {
        return Path.of(System.getProperty("user.dir")).resolve("../../tests/fixtures/universe")
                   .resolve(FIXTURE).normalize();
    }

    @Test
    void theSharedTimelineFixtureIsWhatTheGatewayPublishes() throws Exception {
        List<Datum> timeline = UniverseTimeline.of(UniverseTimelineTest.sampleData(),
                t("2024-03-01T00:00:00Z"), t("2024-06-30T00:00:00Z"));
        DatumCodec codec = DatumCodec.instance();
        List<String> lines = new ArrayList<>();
        for (Datum d : timeline) lines.add(codec.toTaggedJson(d));
        String expected = String.join("\n", lines) + "\n";

        Path file = fixture();
        if (Boolean.getBoolean("pulse.regenFixtures")) {
            Files.writeString(file, expected, StandardCharsets.UTF_8);
        }
        assertThat(file).as("regenerate with -Dpulse.regenFixtures=true").exists();
        assertThat(Files.readString(file, StandardCharsets.UTF_8))
                .as(FIXTURE + " is stale; regenerate with -Dpulse.regenFixtures=true").isEqualTo(expected);
    }
}
