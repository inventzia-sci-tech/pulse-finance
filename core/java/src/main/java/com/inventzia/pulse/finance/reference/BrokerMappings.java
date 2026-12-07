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

import com.inventzia.pulse.finance.schemas.reference.BrokerMapping;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The broker mappings in force, and what one broker needs for one instrument: its root's record
 * overridden field by field by the instrument's own.
 *
 * <p>Built over the instrument master, since resolving needs each instrument's rootSymbol, and the
 * broker's symbol defaults to ours: the rootSymbol for a derivative, the instrumentId otherwise.
 */
public final class BrokerMappings {

    /** The level of a record whose subject is a rootSymbol. */
    public static final String ROOT = "ROOT";

    /** The level of a record whose subject is an instrumentId. */
    public static final String INSTRUMENT = "INSTRUMENT";

    /** The separator in the routing key. */
    public static final String KEY_SEPARATOR = "|";

    private static final Pattern BROKER = Pattern.compile("[A-Z][A-Z0-9_]*");

    /** Where a resolved field came from. */
    public enum Source { ROOT, INSTRUMENT, DEFAULT }

    /** The fields a mapping can carry, by name, for completeness checks and the per-field merge. */
    public static final List<String> FIELDS = List.of("brokerSymbol", "routingExchange",
            "marketDataType", "tradingClass", "longCutoffDate", "shortCutoffDate");

    private static final Map<String, Function<BrokerMapping, Object>> GET = new LinkedHashMap<>();
    static {
        GET.put("brokerSymbol", BrokerMapping::brokerSymbol);
        GET.put("routingExchange", BrokerMapping::routingExchange);
        GET.put("marketDataType", BrokerMapping::marketDataType);
        GET.put("tradingClass", BrokerMapping::tradingClass);
        GET.put("longCutoffDate", BrokerMapping::longCutoffDate);
        GET.put("shortCutoffDate", BrokerMapping::shortCutoffDate);
    }

    /**
     * What one broker needs for one instrument, with where each field came from. A field neither
     * level gives is null, except brokerSymbol, which defaults to ours.
     */
    public record Resolved(String broker, String instrumentId, String brokerSymbol,
                           String routingExchange, String marketDataType, String tradingClass,
                           LocalDate longCutoffDate, LocalDate shortCutoffDate,
                           Map<String, Source> sourceOf) {

        public Resolved {
            sourceOf = Map.copyOf(sourceOf);
        }

        /** A field's value by name. */
        public Object get(String field) {
            return switch (field) {
                case "brokerSymbol" -> brokerSymbol;
                case "routingExchange" -> routingExchange;
                case "marketDataType" -> marketDataType;
                case "tradingClass" -> tradingClass;
                case "longCutoffDate" -> longCutoffDate;
                case "shortCutoffDate" -> shortCutoffDate;
                default -> throw new IllegalArgumentException("no mapping field '" + field + "'");
            };
        }
    }

    private final Map<String, String> rootOf = new HashMap<>();
    private final Map<String, BrokerMapping> inForce = new HashMap<>();
    private final boolean requireKnownSubjects;

    /** Over the instrument master, refusing a mapping whose subject the master lacks. */
    public BrokerMappings(Collection<Instrument> instruments) {
        this(instruments, true);
    }

    /**
     * Over the instruments known so far. A client that subscribes to part of a universe receives
     * mappings for instruments it never sees; with {@code requireKnownSubjects} false it keeps them
     * rather than failing, and {@link #resolve} still refuses an instrument it does not know.
     */
    public BrokerMappings(Collection<Instrument> instruments, boolean requireKnownSubjects) {
        this.requireKnownSubjects = requireKnownSubjects;
        instruments.forEach(this::addInstrument);
    }

    /** An instrument has become known, as when a universe actor receives one mid-run. */
    public void addInstrument(Instrument i) {
        rootOf.put(i.instrumentId(), i.rootSymbol());
    }

    /** The routing key: {@code IB|ROOT|CL}. */
    public static String key(String broker, String level, String subject) {
        return Objects.requireNonNull(broker, "broker") + KEY_SEPARATOR
               + Objects.requireNonNull(level, "level") + KEY_SEPARATOR
               + Objects.requireNonNull(subject, "subject");
    }

    /** Every rule this record breaks on its own, each naming the field; empty when it is valid. */
    public static List<String> violations(BrokerMapping m) {
        List<String> v = new ArrayList<>();
        if (!BROKER.matcher(m.broker()).matches()) {
            v.add("broker '" + m.broker() + "' is not upper-case letters, digits and underscores "
                  + "starting with a letter");
        }
        if (!ROOT.equals(m.level()) && !INSTRUMENT.equals(m.level())) {
            v.add("level '" + m.level() + "' is not ROOT or INSTRUMENT");
        }
        if (m.subject().isBlank() || m.subject().contains(KEY_SEPARATOR)) {
            v.add("subject '" + m.subject() + "' is blank or contains '|'");
        }
        String expected = key(m.broker(), m.level(), m.subject());
        if (!expected.equals(m.mappingKey())) {
            v.add("mappingKey '" + m.mappingKey() + "' does not match its fields, which give '"
                  + expected + "'");
        }
        if (ROOT.equals(m.level()) && (m.longCutoffDate() != null || m.shortCutoffDate() != null)) {
            v.add("cutoff dates belong to one contract, so to an INSTRUMENT record, not a ROOT one");
        }
        boolean saysSomething = false;
        for (Function<BrokerMapping, Object> g : GET.values()) {
            Object value = g.apply(m);
            if (value instanceof String s && (s.isBlank() || !s.equals(s.strip()))) {
                v.add("a field is blank or has surrounding spaces: '" + s + "'");
            }
            if (value != null) saysSomething = true;
        }
        if (!saysSomething) v.add("the record sets no field, so it maps nothing");
        return v;
    }

    /** Apply a record: it replaces the one in force for its key. Its subject must be known. */
    public void accept(BrokerMapping m) {
        Objects.requireNonNull(m, "mapping");
        List<String> v = new ArrayList<>(violations(m));
        if (requireKnownSubjects && INSTRUMENT.equals(m.level()) && !rootOf.containsKey(m.subject())) {
            v.add("instrument '" + m.subject() + "' is not in the master");
        }
        if (requireKnownSubjects && ROOT.equals(m.level()) && !rootOf.containsValue(m.subject())) {
            v.add("root '" + m.subject() + "' is the rootSymbol of no instrument in the master");
        }
        if (!v.isEmpty()) {
            throw new IllegalArgumentException("mapping " + m.mappingKey() + ": " + String.join("; ", v));
        }
        BrokerMapping previous = inForce.get(m.mappingKey());
        if (previous != null && m.asOfTime() < previous.asOfTime()) {
            throw new IllegalArgumentException("mapping " + m.mappingKey() + " at " + m.asOfTime()
                    + " is older than the one in force at " + previous.asOfTime());
        }
        inForce.put(m.mappingKey(), m);
    }

    /** What this broker needs for this instrument. */
    public Resolved resolve(String broker, String instrumentId) {
        if (!rootOf.containsKey(instrumentId)) {
            throw new IllegalArgumentException("instrument '" + instrumentId + "' is not in the master");
        }
        String root = rootOf.get(instrumentId);
        BrokerMapping rootRecord = root == null ? null : inForce.get(key(broker, ROOT, root));
        BrokerMapping own = inForce.get(key(broker, INSTRUMENT, instrumentId));

        Map<String, Object> value = new HashMap<>();
        Map<String, Source> source = new HashMap<>();
        for (Map.Entry<String, Function<BrokerMapping, Object>> f : GET.entrySet()) {
            Object fromOwn = own == null ? null : f.getValue().apply(own);
            Object fromRoot = rootRecord == null ? null : f.getValue().apply(rootRecord);
            if (fromOwn != null) {
                value.put(f.getKey(), fromOwn);
                source.put(f.getKey(), Source.INSTRUMENT);
            } else if (fromRoot != null) {
                value.put(f.getKey(), fromRoot);
                source.put(f.getKey(), Source.ROOT);
            }
        }
        if (!value.containsKey("brokerSymbol")) {
            value.put("brokerSymbol", root != null ? root : instrumentId);
            source.put("brokerSymbol", Source.DEFAULT);
        }
        return new Resolved(broker, instrumentId, (String) value.get("brokerSymbol"),
                            (String) value.get("routingExchange"), (String) value.get("marketDataType"),
                            (String) value.get("tradingClass"), (LocalDate) value.get("longCutoffDate"),
                            (LocalDate) value.get("shortCutoffDate"), source);
    }

    /** The instruments, of those given, for which this broker has no value of the field. */
    public Set<String> missing(String broker, String field, Collection<String> instrumentIds) {
        if (!FIELDS.contains(field)) throw new IllegalArgumentException("no mapping field '" + field + "'");
        Set<String> out = new TreeSet<>();
        for (String id : instrumentIds) if (resolve(broker, id).get(field) == null) out.add(id);
        return out;
    }

    /** Refuse unless this broker has the field for every given instrument: the startup check. */
    public void requireComplete(String broker, String field, Collection<String> instrumentIds) {
        Set<String> gap = missing(broker, field, instrumentIds);
        if (!gap.isEmpty()) {
            throw new IllegalStateException(gap.size() + " instrument(s) have no " + field + " at "
                                            + broker + ": " + gap);
        }
    }
}
