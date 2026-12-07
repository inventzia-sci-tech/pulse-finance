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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.math.BigDecimal;

/**
 * Upgrades a stored version-1 {@link Instrument} to version 2 as it is read back.
 *
 * <p>The tagged envelope carries a type id but no version, and the codec ignores unknown fields, so
 * a version-1 payload read as version 2 would lose its {@code multiplier} and then be refused for
 * lacking {@code contractMultiplier}: every journal and checkpoint written before version 2 would
 * stop resuming. The mapping is mechanical, not a guess:
 *
 * <ul>
 *   <li>a record written before {@code publicationTime} existed gets it equal to its
 *       {@code asOfTime}, which is what its routing time was;</li>
 *   <li>{@code multiplier} becomes {@code contractMultiplier}, and {@code priceUnitFactor} is 1,
 *       so the point value, the only figure the accounting used, is unchanged;</li>
 *   <li>{@code externalId} is dropped: version 2 holds alternate identifiers in their own records,
 *       and nothing in the accounting ever read it.</li>
 * </ul>
 *
 * <p>Recognised by shape, {@code multiplier} present and {@code contractMultiplier} absent, which
 * no version-2 payload can have. Anything else passes through untouched, as the same text.
 */
public final class InstrumentMigration {

    private static final ObjectMapper TREE = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    private InstrumentMigration() {
    }

    /** A tagged JSON record, upgraded if it is a version-1 instrument, otherwise as given. */
    public static String upgradeTagged(String taggedJson) {
        if (!taggedJson.contains(Instrument.TYPE_ID)
                || (taggedJson.contains("\"publicationTime\"") && !taggedJson.contains("\"multiplier\""))) {
            return taggedJson;                    // the cheap test first: journals are mostly fills
        }
        try {
            JsonNode envelope = TREE.readTree(taggedJson);
            if (!Instrument.TYPE_ID.equals(envelope.path("typeId").asText())
                    || !(envelope.get("payload") instanceof ObjectNode payload)) {
                return taggedJson;
            }
            boolean v1 = payload.has("multiplier") && !payload.has("contractMultiplier");
            boolean unpublished = !payload.has("publicationTime") && payload.has("asOfTime");
            if (!v1 && !unpublished) {
                return taggedJson;
            }
            ObjectNode upgraded = JsonNodeFactory.withExactBigDecimals(true).objectNode();
            payload.fields().forEachRemaining(f -> {
                switch (f.getKey()) {
                    case "multiplier" -> {
                        if (v1) {
                            upgraded.set("contractMultiplier", f.getValue());
                            upgraded.put("priceUnitFactor", BigDecimal.ONE);
                        } else {
                            upgraded.set(f.getKey(), f.getValue());
                        }
                    }
                    case "externalId" -> {
                        if (!v1) upgraded.set(f.getKey(), f.getValue());
                    }
                    case "asOfTime" -> {
                        upgraded.set(f.getKey(), f.getValue());
                        if (unpublished) upgraded.set("publicationTime", f.getValue());
                    }
                    default -> upgraded.set(f.getKey(), f.getValue());
                }
            });
            ((ObjectNode) envelope).set("payload", upgraded);
            return TREE.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            return taggedJson;                    // let the codec report it, with its own message
        }
    }
}
