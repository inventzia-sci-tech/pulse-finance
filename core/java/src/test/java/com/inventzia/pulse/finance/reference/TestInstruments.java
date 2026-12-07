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

import java.math.BigDecimal;

/** Test instruments in the version-1 argument order the accounting tests were written against. */
public final class TestInstruments {

    private TestInstruments() {
    }

    /**
     * A version-2 {@link Instrument} from version-1 arguments: {@code multiplier} is the contract
     * multiplier with a price unit factor of 1, and {@code externalId} is ignored. The futures and
     * option terms are left empty: the accounting needs none of them.
     */
    public static Instrument of(String instrumentId, long asOfTime, String instrumentType,
                                String currency, BigDecimal multiplier, int quantityScale,
                                Integer priceScale, String exchangeId, String externalId,
                                String mainFactor, String subFactor, String description) {
        return new Instrument(instrumentId, asOfTime, asOfTime, instrumentType, currency, multiplier,
                              BigDecimal.ONE, null, quantityScale, priceScale, null, null,
                              exchangeId, mainFactor, subFactor, null, null, null, null, null,
                              null, null, null, null, null, null, null, null, null, null, null,
                              description);
    }
}
