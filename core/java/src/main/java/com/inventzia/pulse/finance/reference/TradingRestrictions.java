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

import com.inventzia.pulse.finance.schemas.reference.TradingRestriction;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The restrictions in force, from {@link TradingRestriction} records as they are published, and the
 * question a strategy asks before it trades: may this order go, and must I close?
 *
 * <p>The original's EgeriaAlgoV01 answered it by hand from six booleans, throwing at runtime when
 * they contradicted each other. Here the side states cannot contradict, and the answer for a
 * strategy combines the firm-wide record ({@code ALL}) with the strategy's own, per side: the
 * tighter permission, and a close obligation if either requires one. A name both halted and being
 * liquidated therefore reports that it must be closed and refuses every order until the halt
 * lifts.
 *
 * <p>Positions and orders are exact decimals, so nothing here changes when quantities become
 * fractional.
 */
public final class TradingRestrictions {

    /** The scope of the firm-wide list. */
    public static final String ALL = "ALL";

    /** The separator in the routing key. */
    public static final String KEY_SEPARATOR = "|";

    /** What may happen to one side of a position, as a record states it. */
    public enum SideState {
        /** May increase or reduce: the default. */
        OPEN,
        /** May reduce, never increase. */
        REDUCE_ONLY,
        /** May neither increase nor reduce. */
        FROZEN,
        /** Must reduce to zero; may not increase. */
        CLOSE;

        /** A record's state, refusing anything else by name. */
        public static SideState parse(String field, String value) {
            try {
                return valueOf(Objects.requireNonNull(value, field));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(field + " '" + value
                        + "' is not OPEN, REDUCE_ONLY, FROZEN or CLOSE");
            }
        }
    }

    /** What may change on a side, tightest last. */
    public enum Permission { INCREASE_OR_REDUCE, REDUCE, NONE }

    /** One side's combined rule: what may change, and whether it must be closed. */
    public record SideRule(Permission permission, boolean mustClose) {

        static final SideRule OPEN = new SideRule(Permission.INCREASE_OR_REDUCE, false);

        static SideRule of(SideState s) {
            return switch (s) {
                case OPEN -> OPEN;
                case REDUCE_ONLY -> new SideRule(Permission.REDUCE, false);
                case FROZEN -> new SideRule(Permission.NONE, false);
                case CLOSE -> new SideRule(Permission.REDUCE, true);
            };
        }

        SideRule and(SideRule other) {
            Permission tighter = permission.ordinal() >= other.permission.ordinal()
                    ? permission : other.permission;
            return new SideRule(tighter, mustClose || other.mustClose);
        }

        boolean mayIncrease() {
            return permission == Permission.INCREASE_OR_REDUCE;
        }

        boolean mayReduce() {
            return permission != Permission.NONE;
        }
    }

    /** The combined rule for a strategy and an instrument. */
    public record Effective(SideRule longSide, SideRule shortSide) {

        /** No restriction on either side. */
        public static final Effective NONE = new Effective(SideRule.OPEN, SideRule.OPEN);

        public boolean isUnrestricted() {
            return equals(NONE);
        }
    }

    /** The answer to "may this order go": allowed, or refused with the side and the reason. */
    public record Decision(boolean allowed, String reason) {
        static final Decision ALLOWED = new Decision(true, null);
    }

    private final Map<String, TradingRestriction> inForce = new HashMap<>();

    /** The routing key: {@code ALL|VOD}, {@code EGERIA|AAPL}. */
    public static String key(String scope, String instrumentId) {
        return Objects.requireNonNull(scope, "scope") + KEY_SEPARATOR
               + Objects.requireNonNull(instrumentId, "instrumentId");
    }

    /** A record with its key derived from its components. */
    public static TradingRestriction of(String scope, String instrumentId, long asOfTime,
                                        SideState longSide, SideState shortSide, String reason) {
        return new TradingRestriction(key(scope, instrumentId), asOfTime, asOfTime, scope, instrumentId,
                                      longSide.name(), shortSide.name(), reason);
    }

    /** Every rule this record breaks, each naming the field; empty when it is valid. */
    public static List<String> violations(TradingRestriction r) {
        List<String> v = new ArrayList<>();
        if (r.scope().isBlank() || r.scope().contains(KEY_SEPARATOR)) {
            v.add("scope '" + r.scope() + "' is blank or contains '|'");
        }
        if (r.instrumentId().isBlank()) v.add("instrumentId is blank");
        String expected = key(r.scope(), r.instrumentId());
        if (!expected.equals(r.restrictionKey())) {
            v.add("restrictionKey '" + r.restrictionKey() + "' does not match its fields, which give '"
                  + expected + "'");
        }
        for (String[] side : new String[][]{{"longSide", r.longSide()}, {"shortSide", r.shortSide()}}) {
            try {
                SideState.parse(side[0], side[1]);
            } catch (IllegalArgumentException e) {
                v.add(e.getMessage());
            }
        }
        return v;
    }

    /** Apply a record: it replaces the one in force for its scope and instrument. */
    public void accept(TradingRestriction r) {
        Objects.requireNonNull(r, "restriction");
        List<String> v = violations(r);
        if (!v.isEmpty()) {
            throw new IllegalArgumentException("restriction " + r.restrictionKey() + ": "
                                               + String.join("; ", v));
        }
        TradingRestriction previous = inForce.get(r.restrictionKey());
        if (previous != null && r.asOfTime() < previous.asOfTime()) {
            throw new IllegalArgumentException("restriction " + r.restrictionKey() + " at "
                    + r.asOfTime() + " is older than the one in force at " + previous.asOfTime());
        }
        inForce.put(r.restrictionKey(), r);
    }

    /** The record in force for a scope and instrument, if any. */
    public Optional<TradingRestriction> record(String scope, String instrumentId) {
        return Optional.ofNullable(inForce.get(key(scope, instrumentId)));
    }

    /** What binds this strategy on this instrument: the firm-wide record and its own, combined. */
    public Effective effective(String strategyId, String instrumentId) {
        Objects.requireNonNull(strategyId, "strategyId");
        SideRule longSide = SideRule.OPEN;
        SideRule shortSide = SideRule.OPEN;
        for (String scope : new String[]{ALL, strategyId}) {
            TradingRestriction r = inForce.get(key(scope, instrumentId));
            if (r == null) continue;
            longSide = longSide.and(SideRule.of(SideState.valueOf(r.longSide())));
            shortSide = shortSide.and(SideRule.of(SideState.valueOf(r.shortSide())));
        }
        return new Effective(longSide, shortSide);
    }

    /**
     * Whether an order of {@code quantity} (positive buys, negative sells) may go from
     * {@code position}. The change is judged per side: an order that sells through zero reduces
     * the long and opens a short, and each part needs its own side's permission.
     */
    public Decision permits(String strategyId, String instrumentId, BigDecimal position,
                            BigDecimal quantity) {
        Objects.requireNonNull(position, "position");
        Objects.requireNonNull(quantity, "quantity");
        if (quantity.signum() == 0) return Decision.ALLOWED;
        Effective e = effective(strategyId, instrumentId);
        BigDecimal after = position.add(quantity);

        int longChange = after.max(BigDecimal.ZERO).compareTo(position.max(BigDecimal.ZERO));
        int shortChange = after.negate().max(BigDecimal.ZERO).compareTo(position.negate().max(BigDecimal.ZERO));

        Decision d = judge("long", longChange, e.longSide(), instrumentId);
        if (!d.allowed()) return d;
        return judge("short", shortChange, e.shortSide(), instrumentId);
    }

    private static Decision judge(String side, int change, SideRule rule, String instrumentId) {
        if (change > 0 && !rule.mayIncrease()) {
            return new Decision(false, "the " + side + " side of " + instrumentId + " may not increase ("
                                       + describe(rule) + ")");
        }
        if (change < 0 && !rule.mayReduce()) {
            return new Decision(false, "the " + side + " side of " + instrumentId + " is frozen"
                                       + (rule.mustClose() ? ", though it must be closed once trading resumes" : ""));
        }
        return Decision.ALLOWED;
    }

    private static String describe(SideRule rule) {
        if (rule.mustClose()) return "it must be closed";
        return rule.permission() == Permission.NONE ? "it is frozen" : "it is reduce-only";
    }

    /**
     * The order that closes what a {@code CLOSE} requires closed: minus the position on a side
     * that must be closed, or empty when nothing is owed. Whether it may go now is
     * {@link #permits}'s question; a frozen name owes the close but cannot pay it yet.
     */
    public Optional<BigDecimal> requiredToClose(String strategyId, String instrumentId,
                                                BigDecimal position) {
        Effective e = effective(strategyId, instrumentId);
        if ((position.signum() > 0 && e.longSide().mustClose())
                || (position.signum() < 0 && e.shortSide().mustClose())) {
            return Optional.of(position.negate());
        }
        return Optional.empty();
    }
}
