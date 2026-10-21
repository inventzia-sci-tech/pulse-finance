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
package com.inventzia.pulse.finance.position;

import java.util.Objects;

/**
 * The accounting identity of one position: {@code (strategyId, portfolioId, instrumentId)} (D4a).
 *
 * <p>One {@link PositionTracker} per identity. The old system keyed its datums by instrument alone
 * and let the topic name carry the strategy ({@code POS-STATE-PUB_<strategyId>}), which was
 * defensible only because a manager served one strategy. Making the triple explicit removes that
 * implicit dependence on naming.
 *
 * <p><b>Why this class exists rather than three loose strings.</b> The triple has to be reduced to
 * a single string in two places that must agree: an event's routing key, since Beacon routes
 * one-to-one per {@code (topic, key)} and marks exactly one field as the key, and a checkpoint's
 * entry key. Two independent encodings would be a silent divergence, so there is one here and
 * callers use it.
 *
 * <p><b>Pure, like the rest of this package.</b> Three strings and no engine, so the encoding can
 * be tested without a running engine and used from both an adapter and a checkpoint writer.
 */
public record AccountingIdentity(String strategyId, String portfolioId, String instrumentId) {

    /**
     * The component separator in {@link #key()}.
     *
     * <p>A readable delimiter rather than a length prefix, because keys appear in logs, in topic
     * subscriptions and in quarantine records, where {@code "alpha|book1|CL"} can be read and
     * {@code "5:alpha|5:book1|2:CL"} cannot. The cost is that components may not contain it, which
     * is enforced below rather than assumed.
     */
    public static final String SEPARATOR = "|";

    public AccountingIdentity {
        strategyId = requireComponent(strategyId, "strategyId");
        portfolioId = requireComponent(portfolioId, "portfolioId");
        instrumentId = requireComponent(instrumentId, "instrumentId");
    }

    /**
     * The canonical single-string encoding, for use as a routing key or a checkpoint entry key.
     *
     * <p>Collision-free because no component may contain {@link #SEPARATOR}: without that rule
     * {@code ("a|b", "c", "X")} and {@code ("a", "b|c", "X")} would encode identically, and two
     * different positions would share one tracker and one routing slot.
     */
    public String key() {
        return strategyId + SEPARATOR + portfolioId + SEPARATOR + instrumentId;
    }

    /**
     * The inverse of {@link #key()}.
     *
     * <p>Exact, for the same reason: with the separator excluded from components, a key splits
     * into exactly three parts and {@code parse(id.key()).equals(id)} holds for every identity
     * this class admits.
     *
     * @throws IllegalArgumentException if {@code key} is not three separated components
     */
    public static AccountingIdentity parse(String key) {
        Objects.requireNonNull(key, "key");
        String[] parts = key.split("\\" + SEPARATOR, -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException(
                    "an accounting key must have exactly three '" + SEPARATOR + "'-separated "
                    + "components (strategyId, portfolioId, instrumentId), got " + parts.length
                    + ": " + key);
        }
        return new AccountingIdentity(parts[0], parts[1], parts[2]);
    }

    private static String requireComponent(String v, String what) {
        Objects.requireNonNull(v, what);
        if (v.isBlank()) {
            throw new IllegalArgumentException(what + " must not be blank");
        }
        if (v.contains(SEPARATOR)) {
            throw new IllegalArgumentException(
                    what + " must not contain '" + SEPARATOR + "', which separates the components "
                    + "of an accounting key and would make two different identities encode "
                    + "identically: " + v);
        }
        return v;
    }
}
