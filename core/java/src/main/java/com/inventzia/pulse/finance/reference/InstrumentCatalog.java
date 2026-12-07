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

import com.inventzia.pulse.finance.position.InstrumentSpec;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Where an {@link InstrumentSpec} comes from: the effective description of each instrument,
 * projected from the {@link Instrument} reference datum.
 *
 * <p>D1 put the instrument spec beside the events rather than inside them, which left open where
 * it actually comes from. This is the answer. A position manager cannot book a fill without a
 * spec, because the multiplier, the currency and the quantity scale are all enforced by the
 * kernel, so a fill for an instrument this catalog does not know is the canonical quarantine case.
 *
 * <p><b>Why this is a separate package from the kernel.</b> {@link InstrumentSpec} imports nothing
 * but {@code java.math} and {@code java.util}, which is what lets the arithmetic be proven against
 * fixtures with no engine and no pulse-data. The projection has to touch a generated datum, so
 * putting it on {@code InstrumentSpec} would have cost that package its purity for one static
 * method. It lives here instead, and the kernel stays unaware that datums exist.
 *
 * <p><b>Bad reference data fails on arrival, not at booking time.</b> {@link #accept} projects
 * immediately and lets {@code InstrumentSpec}'s own constructor reject a non-positive multiplier,
 * a currency that is not ISO 4217, or a quantity scale beyond what the wire format carries. So a
 * malformed instrument is rejected when it is published, with the offending instrument named,
 * rather than surfacing much later as a failure to book an unrelated fill.
 *
 * <p><b>Validation is not repeated here, deliberately.</b> Every rule lives in
 * {@code InstrumentSpec}. Restating any of them would create a second set to drift from the first,
 * which is how the old codebase came to enforce one invariant in three places that disagreed.
 *
 * <p><b>Not thread-safe</b>, and not intended to be: it is owned by one manager on one dispatch
 * thread, like the trackers beside it.
 */
public final class InstrumentCatalog {

    private final Map<String, Entry> byInstrumentId = new HashMap<>();

    private record Entry(InstrumentSpec spec, long asOfTime, Instrument source) {}

    /**
     * Take a published description as the effective one for its instrument.
     *
     * <p>Reference data is versioned by time rather than replaced in place, so descriptions can
     * arrive out of order. The newest {@code asOfTime} wins, and an older one arriving afterwards
     * is reported rather than applied: silently downgrading a corrected multiplier would re-price
     * everything booked after the correction.
     *
     * @return {@code true} if this became the effective description, {@code false} if a
     *         description at or after this one's {@code asOfTime} was already held. Reported
     *         rather than thrown, matching the kernel's convention for a benign no-op, so a caller
     *         can tell a redelivery from a correction.
     * @throws IllegalArgumentException if the description cannot be projected, naming the
     *         instrument; or if a <em>different</em> description already holds this exact
     *         {@code asOfTime}, which is a conflict rather than a duplicate
     */
    public boolean accept(Instrument instrument) {
        Objects.requireNonNull(instrument, "instrument");
        InstrumentSpec spec = toSpec(instrument);          // validates, so bad data fails here
        Entry held = byInstrumentId.get(instrument.instrumentId());

        if (held != null && instrument.asOfTime() == held.asOfTime()) {
            // Same instant, different content: the same situation as a changed payload under an
            // already-seen event id, and resolvable only by whoever published both.
            // When it was published is not part of the description: a resumed run's universe
            // gateway publishes the same instrument again, dated to the new run's start.
            if (!sameDescription(held.source(), instrument)) {
                throw new IllegalArgumentException(
                        "two different descriptions of instrument '" + instrument.instrumentId()
                        + "' both claim asOfTime " + instrument.asOfTime()
                        + "; this is a conflict in the reference data, not a redelivery, and "
                        + "cannot be resolved here");
            }
            return false;                                   // exact redelivery
        }
        if (held != null && instrument.asOfTime() < held.asOfTime()) {
            return false;                                   // stale: a newer description holds
        }

        byInstrumentId.put(instrument.instrumentId(), new Entry(spec, instrument.asOfTime(), instrument));
        return true;
    }

    /**
     * The effective spec for an instrument, or empty if none has been published.
     *
     * <p>Empty is not an error here: it is the signal that an arriving event must be held in
     * quarantine until its instrument is known, rather than booked against a guessed spec.
     */
    /** Equal in every field but publicationTime. */
    static boolean sameDescription(Instrument a, Instrument b) {
        return withPublicationTime(a, 0L).equals(withPublicationTime(b, 0L));
    }

    /** The same description, published at another time. */
    public static Instrument withPublicationTime(Instrument i, long publicationTime) {
        return new Instrument(i.instrumentId(), i.asOfTime(), publicationTime, i.instrumentType(),
                i.currency(), i.contractMultiplier(), i.priceUnitFactor(), i.tickSize(),
                i.quantityScale(), i.priceScale(), i.roundLot(), i.oddLotAllowed(), i.exchangeId(),
                i.mainFactor(), i.subFactor(), i.region(), i.rootSymbol(), i.underlyingId(),
                i.baseAsset(), i.contractMonth(), i.lastTradeDate(), i.firstNoticeDate(),
                i.settlementType(), i.strike(), i.optionRight(), i.exerciseStyle(), i.maturityDate(),
                i.couponRate(), i.couponFrequency(), i.faceValue(), i.dayCountConvention(),
                i.description());
    }

    public Optional<InstrumentSpec> specFor(String instrumentId) {
        Entry e = byInstrumentId.get(Objects.requireNonNull(instrumentId, "instrumentId"));
        return e == null ? Optional.empty() : Optional.of(e.spec());
    }

    /**
     * The effective spec, or a failure naming what is missing and why it matters.
     *
     * <p>For callers that have already established the instrument must be known. A manager
     * ingesting external events should use {@link #specFor} and quarantine the absent case
     * instead, since an unknown instrument is ordinary operational reality rather than a defect.
     *
     * @throws IllegalArgumentException if no description has been published
     */
    public InstrumentSpec requireSpec(String instrumentId) {
        return specFor(instrumentId).orElseThrow(() -> new IllegalArgumentException(
                "no instrument description published for '" + instrumentId + "', so its "
                + "multiplier, currency and quantity scale are unknown and nothing can be booked "
                + "against it. An external event for an unknown instrument belongs in the "
                + "quarantine, not in a tracker."));
    }

    /**
     * The {@code asOfTime} of the effective description, for diagnostics and reconciliation.
     *
     * <p>Note what this is not: a lookup of the description in force at some past instant. The
     * catalog holds only the latest, so a figure computed under a since-corrected description
     * cannot be reproduced from it. That needs the instrument-spec version D1 deferred for v1, and
     * is D4's open versioning item.
     */
    public Optional<Long> asOfTimeFor(String instrumentId) {
        Entry e = byInstrumentId.get(Objects.requireNonNull(instrumentId, "instrumentId"));
        return e == null ? Optional.empty() : Optional.of(e.asOfTime());
    }

    /** How many instruments have an effective description. */
    public int size() {
        return byInstrumentId.size();
    }

    /**
     * The projection itself: the reference datum reduced to what the arithmetic needs.
     *
     * <p>The same relationship {@code PositionSnapshot} has to {@code PositionState}: a rich
     * distributed description on one side, and on the other exactly the values the kernel
     * enforces. Everything else the datum carries, the classification, the venue, the description,
     * the price scale, is for the portfolio layer, for order placement or for a human, and the
     * accounting is deliberately not given access to it.
     *
     * <p>Static and public so it can be tested, and used, without a catalog.
     *
     * @throws IllegalArgumentException from {@code InstrumentSpec} if the values are not a valid
     *         spec, with the instrument named
     */
    /**
     * What one unit of price is worth per contract, in the instrument's currency:
     * {@code contractMultiplier x priceUnitFactor}. 1000 for CL, 150 for OJ quoted in cents, 0.01
     * for a stock quoted in pence. The multiplier the accounting kernel applies.
     */
    public static java.math.BigDecimal pointValue(Instrument instrument) {
        Objects.requireNonNull(instrument, "instrument");
        return instrument.contractMultiplier().multiply(instrument.priceUnitFactor());
    }

        public static InstrumentSpec toSpec(Instrument instrument) {
        Objects.requireNonNull(instrument, "instrument");
        try {
            return new InstrumentSpec(instrument.instrumentId(), pointValue(instrument),
                                      instrument.currency(), instrument.quantityScale());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "instrument '" + instrument.instrumentId() + "' is not a usable spec: "
                    + e.getMessage(), e);
        }
    }
}
