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

import com.inventzia.pulse.finance.schemas.reference.InstrumentIdentifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * What one {@link InstrumentIdentifier} must say on its own: a well-formed key, scheme and value,
 * and for the standard schemes a value of the right format with a valid check digit.
 *
 * <p>Uniqueness across the universe, and the instrument existing, are the loader's to check, since
 * they need the whole set.
 */
public final class IdentifierRules {

    /** The separator between instrumentId and scheme in the routing key. */
    public static final String KEY_SEPARATOR = "|";

    private static final Pattern SCHEME = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final Pattern ISIN = Pattern.compile("[A-Z]{2}[A-Z0-9]{9}[0-9]");
    private static final Pattern CUSIP = Pattern.compile("[A-Z0-9]{8}[0-9]");
    private static final Pattern SEDOL = Pattern.compile("[0-9B-DF-HJ-NP-TV-Z]{6}[0-9]");
    private static final Pattern FIGI = Pattern.compile("[B-DF-HJ-NP-TV-Z]{2}G[B-DF-HJ-NP-TV-Z0-9]{8}[0-9]");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");

    private IdentifierRules() {
    }

    /** The routing key for an instrument's value in a scheme: {@code CL_202409|IB_CONID}. */
    public static String key(String instrumentId, String scheme) {
        return Objects.requireNonNull(instrumentId, "instrumentId") + KEY_SEPARATOR
               + Objects.requireNonNull(scheme, "scheme");
    }

    /** A record with its key derived from its components. */
    public static InstrumentIdentifier of(String instrumentId, long asOfTime, String scheme,
                                          String value) {
        return new InstrumentIdentifier(key(instrumentId, scheme), asOfTime, asOfTime, instrumentId,
                                        scheme, value);
    }

    /** Every rule this record breaks, each naming the field; empty when it is valid. */
    public static List<String> violations(InstrumentIdentifier r) {
        Objects.requireNonNull(r, "identifier");
        List<String> v = new ArrayList<>();
        if (r.instrumentId().isBlank()) v.add("instrumentId is blank");
        if (r.instrumentId().contains(KEY_SEPARATOR)) {
            v.add("instrumentId '" + r.instrumentId() + "' contains the key separator '|'");
        }
        if (!SCHEME.matcher(r.scheme()).matches()) {
            v.add("scheme '" + r.scheme() + "' is not upper-case letters, digits and underscores "
                  + "starting with a letter");
        }
        if (r.value().isBlank() || !r.value().equals(r.value().strip())) {
            v.add(r.scheme() + " value '" + r.value() + "' is blank or has surrounding spaces");
        }
        String expectedKey = key(r.instrumentId(), r.scheme());
        if (!expectedKey.equals(r.identifierKey())) {
            v.add("identifierKey '" + r.identifierKey() + "' does not match its fields, which give '"
                  + expectedKey + "'");
        }
        String format = formatProblem(r.scheme(), r.value());
        if (format != null) v.add(r.scheme() + " '" + r.value() + "' " + format);
        return v;
    }

    /** Why a value is not a valid identifier of a standard scheme, or null if it is (or the
     *  scheme has no fixed format). */
    static String formatProblem(String scheme, String value) {
        switch (scheme) {
            case "ISIN":
                if (!ISIN.matcher(value).matches()) return "is not 2 letters, 9 alphanumerics and a digit";
                return luhnOfExpanded(value.substring(0, 11)) == value.charAt(11) - '0'
                        ? null : "has a wrong check digit";
            case "CUSIP":
                if (!CUSIP.matcher(value).matches()) return "is not 8 alphanumerics and a digit";
                return cusipCheck(value.substring(0, 8)) == value.charAt(8) - '0'
                        ? null : "has a wrong check digit";
            case "SEDOL":
                if (!SEDOL.matcher(value).matches()) return "is not 6 SEDOL characters and a digit";
                return sedolCheck(value.substring(0, 6)) == value.charAt(6) - '0'
                        ? null : "has a wrong check digit";
            case "FIGI":
                return FIGI.matcher(value).matches() ? null
                        : "is not a FIGI (12 characters, third G, no vowels, digit last)";
            case "IB_CONID":
                return DIGITS.matcher(value).matches() ? null : "is not a number";
            default:
                return null;
        }
    }

    /** ISIN: letters become two digits (A=10 .. Z=35), then the Luhn check over the digits. */
    private static int luhnOfExpanded(String body) {
        StringBuilder digits = new StringBuilder();
        for (char c : body.toCharArray()) digits.append(Character.isDigit(c) ? String.valueOf(c - '0')
                                                                             : String.valueOf(c - 'A' + 10));
        int sum = 0;
        boolean twice = true;                       // the rightmost body digit is doubled
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (twice) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
            twice = !twice;
        }
        return (10 - sum % 10) % 10;
    }

    /** CUSIP: values 0-9, A=10 .. Z=35; every second doubled; digits of each product summed. */
    private static int cusipCheck(String body) {
        int sum = 0;
        for (int i = 0; i < 8; i++) {
            char c = body.charAt(i);
            int v = Character.isDigit(c) ? c - '0' : c - 'A' + 10;
            if (i % 2 == 1) v *= 2;
            sum += v / 10 + v % 10;
        }
        return (10 - sum % 10) % 10;
    }

    /** SEDOL: weights 1, 3, 1, 7, 3, 9 over values 0-9, B=11 .. Z=35. */
    private static int sedolCheck(String body) {
        int[] w = {1, 3, 1, 7, 3, 9};
        int sum = 0;
        for (int i = 0; i < 6; i++) {
            char c = body.charAt(i);
            sum += (Character.isDigit(c) ? c - '0' : c - 'A' + 10) * w[i];
        }
        return (10 - sum % 10) % 10;
    }
}
