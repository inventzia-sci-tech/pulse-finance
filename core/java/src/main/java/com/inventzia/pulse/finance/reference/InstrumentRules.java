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
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * What an {@link Instrument} must say, by type: the rules a universe file is checked against on load.
 *
 * <p>Each type requires its own terms and refuses the terms of other types, so a futures column
 * filled on a stock row is a mistake reported, not data silently carried. The instrument id must
 * follow its type's convention, and agree with the fields it is built from:
 *
 * <ul>
 *   <li>{@code FUT}: {@code <rootSymbol>_<contractMonth>}, as {@code CL_202409};</li>
 *   <li>{@code OPT}: {@code <rootSymbol>_<lastTradeDate YYYYMMDD>_<C|P>_<strike>}, as
 *       {@code AAPL_20240920_C_200};</li>
 *   <li>{@code CASH} and {@code CRYPTO}: base then quote, as {@code EURUSD}, {@code BTCUSD};</li>
 *   <li>{@code STK}, {@code ETF}, {@code IND}, {@code BOND}: the symbol of choice.</li>
 * </ul>
 *
 * <p>Applied where a universe is loaded rather than inside the position manager, whose own checks
 * are the ones the arithmetic needs (a positive point value, an ISO currency, a supported quantity
 * scale). Cross-instrument rules, such as an {@code underlyingId} naming an instrument in the
 * universe, belong to the loader, which sees the whole set.
 */
public final class InstrumentRules {

    /** The instrument types. */
    public static final Set<String> TYPES =
            Set.of("STK", "ETF", "FUT", "OPT", "IND", "CASH", "BOND", "CRYPTO");

    private static final Map<String, Function<Instrument, Object>> TYPED = new LinkedHashMap<>();
    static {
        TYPED.put("rootSymbol", Instrument::rootSymbol);
        TYPED.put("underlyingId", Instrument::underlyingId);
        TYPED.put("baseAsset", Instrument::baseAsset);
        TYPED.put("contractMonth", Instrument::contractMonth);
        TYPED.put("lastTradeDate", Instrument::lastTradeDate);
        TYPED.put("firstNoticeDate", Instrument::firstNoticeDate);
        TYPED.put("settlementType", Instrument::settlementType);
        TYPED.put("strike", Instrument::strike);
        TYPED.put("optionRight", Instrument::optionRight);
        TYPED.put("exerciseStyle", Instrument::exerciseStyle);
        TYPED.put("maturityDate", Instrument::maturityDate);
        TYPED.put("couponRate", Instrument::couponRate);
        TYPED.put("couponFrequency", Instrument::couponFrequency);
        TYPED.put("faceValue", Instrument::faceValue);
    }

    /** Per type: the terms it requires, and the terms it may carry beyond those. */
    private record Terms(Set<String> required, Set<String> optional) {}

    private static final Map<String, Terms> TERMS = Map.of(
            "STK", new Terms(Set.of(), Set.of()),
            "ETF", new Terms(Set.of(), Set.of()),
            "IND", new Terms(Set.of(), Set.of()),
            "FUT", new Terms(Set.of("rootSymbol", "contractMonth", "lastTradeDate"),
                             Set.of("underlyingId", "firstNoticeDate", "settlementType")),
            "OPT", new Terms(Set.of("rootSymbol", "underlyingId", "lastTradeDate", "strike",
                                    "optionRight", "exerciseStyle"),
                             Set.of("contractMonth", "settlementType")),
            "CASH", new Terms(Set.of("baseAsset"), Set.of()),
            "CRYPTO", new Terms(Set.of("baseAsset"), Set.of()),
            "BOND", new Terms(Set.of("maturityDate", "couponRate", "couponFrequency", "faceValue"),
                              Set.of()));

    private static final Pattern ISO_4217 = Pattern.compile("[A-Z]{3}");
    private static final DateTimeFormatter YYYYMMDD = DateTimeFormatter.BASIC_ISO_DATE;

    private InstrumentRules() {
    }

    /**
     * Every rule this instrument breaks, each naming the field; empty when it is valid.
     *
     * <p>All of them, not the first, so a universe file can be fixed in one pass.
     */
    public static List<String> violations(Instrument i) {
        Objects.requireNonNull(i, "instrument");
        List<String> v = new ArrayList<>();
        if (blank(i.instrumentId())) v.add("instrumentId is blank");
        String type = i.instrumentType();
        if (!TYPES.contains(type)) {
            v.add("instrumentType '" + type + "' is not one of " + new java.util.TreeSet<>(TYPES));
            return v;
        }
        if (i.currency() == null || !ISO_4217.matcher(i.currency()).matches()) {
            v.add("currency '" + i.currency() + "' is not an ISO 4217 code in its major unit; a "
                  + "price in cents or pence keeps USD or GBP and sets priceUnitFactor 0.01");
        }
        positive(v, "contractMultiplier", i.contractMultiplier());
        positive(v, "priceUnitFactor", i.priceUnitFactor());
        if (i.tickSize() != null) positive(v, "tickSize", i.tickSize());
        if (i.quantityScale() < 0) v.add("quantityScale " + i.quantityScale() + " is negative");
        if (i.priceScale() != null && i.priceScale() < 0) {
            v.add("priceScale " + i.priceScale() + " is negative");
        }
        if (i.roundLot() != null && i.roundLot() <= 0) v.add("roundLot " + i.roundLot() + " is not positive");

        Terms terms = TERMS.get(type);
        for (Map.Entry<String, Function<Instrument, Object>> e : TYPED.entrySet()) {
            boolean present = e.getValue().apply(i) != null && !blankString(e.getValue().apply(i));
            if (terms.required().contains(e.getKey()) && !present) {
                v.add(e.getKey() + " is required for " + type);
            } else if (present && !terms.required().contains(e.getKey())
                       && !terms.optional().contains(e.getKey())) {
                v.add(e.getKey() + " does not apply to " + type + " and must be empty");
            }
        }
        if (i.settlementType() != null && !Set.of("CASH", "PHYSICAL").contains(i.settlementType())) {
            v.add("settlementType '" + i.settlementType() + "' is not CASH or PHYSICAL");
        }
        if (i.optionRight() != null && !Set.of("C", "P").contains(i.optionRight())) {
            v.add("optionRight '" + i.optionRight() + "' is not C or P");
        }
        if (i.exerciseStyle() != null && !Set.of("AMERICAN", "EUROPEAN").contains(i.exerciseStyle())) {
            v.add("exerciseStyle '" + i.exerciseStyle() + "' is not AMERICAN or EUROPEAN");
        }
        if (i.contractMonth() != null) {
            int month = i.contractMonth() % 100;
            if (i.contractMonth() < 190001 || i.contractMonth() > 299912 || month < 1 || month > 12) {
                v.add("contractMonth " + i.contractMonth() + " is not a YYYYMM month");
            }
        }
        if (i.strike() != null) positive(v, "strike", i.strike());
        if (i.faceValue() != null) positive(v, "faceValue", i.faceValue());
        if (i.couponRate() != null && i.couponRate().signum() < 0) {
            v.add("couponRate " + i.couponRate().toPlainString() + " is negative");
        }
        if (i.couponFrequency() != null && i.couponFrequency() < 0) {
            v.add("couponFrequency " + i.couponFrequency() + " is negative");
        }
        if (i.baseAsset() != null && i.baseAsset().equals(i.currency())) {
            v.add("baseAsset and currency are both " + i.currency());
        }
        String expected = expectedId(i);
        if (expected != null && !expected.equals(i.instrumentId())) {
            v.add("instrumentId '" + i.instrumentId() + "' does not follow the " + type
                  + " convention, which gives '" + expected + "' from its fields");
        }
        return v;
    }

    /** Refuse an instrument that breaks any rule, listing every violation. */
    public static Instrument require(Instrument i) {
        List<String> v = violations(i);
        if (!v.isEmpty()) {
            throw new IllegalArgumentException("instrument '" + i.instrumentId() + "': "
                                               + String.join("; ", v));
        }
        return i;
    }

    /** The id the type's convention builds from the fields, or null where the id is free. */
    static String expectedId(Instrument i) {
        switch (i.instrumentType()) {
            case "FUT":
                return i.rootSymbol() == null || i.contractMonth() == null ? null
                        : i.rootSymbol() + "_" + i.contractMonth();
            case "OPT":
                if (i.rootSymbol() == null || i.lastTradeDate() == null || i.optionRight() == null
                        || i.strike() == null) {
                    return null;
                }
                return i.rootSymbol() + "_" + i.lastTradeDate().format(YYYYMMDD) + "_"
                       + i.optionRight() + "_" + i.strike().stripTrailingZeros().toPlainString();
            case "CASH":
            case "CRYPTO":
                return i.baseAsset() == null ? null : i.baseAsset() + i.currency();
            default:
                return null;
        }
    }

    private static void positive(List<String> v, String field, BigDecimal value) {
        if (value == null || value.signum() <= 0) {
            v.add(field + " " + (value == null ? "is missing" : value.toPlainString()
                                 + " is not positive"));
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static boolean blankString(Object o) {
        return o instanceof String s && s.isBlank();
    }
}
