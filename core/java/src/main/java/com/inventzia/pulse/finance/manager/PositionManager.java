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
package com.inventzia.pulse.finance.manager;

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.finance.position.AccountingIdentity;
import com.inventzia.pulse.finance.position.InstrumentSpec;
import com.inventzia.pulse.finance.position.PositionTracker;
import com.inventzia.pulse.finance.position.Side;
import com.inventzia.pulse.finance.reference.InstrumentCatalog;
import com.inventzia.pulse.finance.schemas.common.EventVoid;
import com.inventzia.pulse.finance.schemas.orderflow.Cost;
import com.inventzia.pulse.finance.schemas.orderflow.Execution;
import com.inventzia.pulse.finance.schemas.reference.Instrument;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Owns a collection of {@link PositionTracker}s and books events into them.
 *
 * <p>The component between the datums and the kernel, and the thing whose absence left five
 * schemas and an accounting kernel with nothing joining them. D4a named the accounting identity as
 * "the checkpoint's key, supplied by whatever owns the collection of trackers"; this is that
 * owner.
 *
 * <p><b>The rewrite of the old MonoStrategyPositionManager, not a port of it.</b> That class
 * dispatched on {@code getDatumIntId()} through a single {@code switch} of about 350 lines across
 * eleven datum types. Here each type has its own {@code accept} overload, which the compiler
 * checks, and the decomposition is what pulse-beacon's typed {@code onEvent(Topic<P>, P)} wants
 * anyway. "Mono" is also gone from the name: the old class served one strategy and let the topic
 * name carry which, while this keys trackers by the full identity triple.
 *
 * <h2>External input never throws; it quarantines</h2>
 *
 * <p>This is the contract that shapes every method here. A fill for an unknown instrument, a
 * charge in the wrong currency, a side code nobody recognises: these are things feeds do, not
 * defects, and crashing a run over one would be worse than the problem. They are held in the
 * {@link Quarantine}, unbooked, with a reason, and no event id is consumed, so each can be applied
 * normally once its blocker clears.
 *
 * <p>What does throw is a defect in this code or in the kernel: a reconciliation residual, or a
 * tracker that cannot be constructed from a spec the catalog already validated. The distinction is
 * deliberate, and it is the distinction the old system lacked, where bad input and broken
 * arithmetic both ended up as a logged line.
 *
 * <h2>What the kernel does not check, and so this must</h2>
 *
 * <p>{@code applyTrade} validates side, quantity, quantity scale, price and event id, and does
 * <b>not</b> validate currency: only the fee and cash-flow entry points do, through
 * {@code requireSameCurrency}. That is defensible in the kernel, where currency lives on the
 * {@link InstrumentSpec} and a trade had no currency of its own to disagree with. Now that an
 * {@link Execution} carries one, the two can disagree, and nothing below this class would notice.
 * So the currency check for trades lives here.
 *
 * <p>Not thread-safe, deliberately: one manager per dispatch thread, like the trackers it owns.
 */
public final class PositionManager {

    private final InstrumentCatalog catalog;
    private final Quarantine quarantine = new Quarantine();
    private final Map<AccountingIdentity, PositionTracker> trackers = new LinkedHashMap<>();

    public PositionManager() {
        this(new InstrumentCatalog());
    }

    /** For a manager sharing reference data with others, or starting from a populated catalog. */
    public PositionManager(InstrumentCatalog catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    // ------------------------------------------------------------------
    // Reference data
    // ------------------------------------------------------------------

    /**
     * Take a published instrument description.
     *
     * <p>Unlike the event overloads, a malformed instrument <b>throws</b>. Reference data is
     * published by us rather than by a venue, so a bad multiplier is a defect in our own data
     * rather than something a counterparty did, and it must not be absorbed silently: every
     * position in that instrument would be wrong. See {@link InstrumentCatalog#accept}.
     *
     * @return whether this became the effective description
     */
    public boolean accept(Instrument instrument) {
        return catalog.accept(instrument);
    }

    // ------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------

    /**
     * Book a fill.
     *
     * <p>Checks, in order, and each failure quarantines rather than throwing: that the routing key
     * agrees with the identity fields beside it, that the side code is one the kernel knows, that
     * the instrument has a published description, that the fill's currency is that instrument's,
     * and that any commission is one the kernel will accept.
     */
    public IngestionResult accept(Execution e) {
        Objects.requireNonNull(e, "execution");

        Optional<IngestionResult> rejected = checkIdentity(
                e, e.accountingKey(), e.strategyId(), e.portfolioId(), e.instrumentId(),
                e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime());
        if (rejected.isPresent()) return rejected.get();

        Optional<Side> side = parseSide(e.side());
        if (side.isEmpty()) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "side '" + e.side() + "' is not a direction the kernel knows; expected BUY or "
                    + "SELL. The old seven-value encoding also asserted open/close intent, which "
                    + "is computed here rather than declared");
        }

        Optional<InstrumentSpec> spec = catalog.specFor(e.instrumentId());
        if (spec.isEmpty()) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "no description published for instrument '" + e.instrumentId() + "', so its "
                    + "multiplier, currency and quantity scale are unknown. The fill is real and "
                    + "is kept: an unknown instrument is not a reason to drop it");
        }
        if (!spec.get().currency().equalsIgnoreCase(e.currency())) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "fill is in " + e.currency() + " but instrument '" + e.instrumentId()
                    + "' settles in " + spec.get().currency() + ". applyTrade does not check "
                    + "currency, so booking this would silently mix denominations");
        }
        if (e.quantity() <= 0) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "quantity " + e.quantity() + " is not positive; direction belongs in the side "
                    + "field, not in the sign of the quantity");
        }
        if (e.commission() != null && e.commission().signum() < 0) {
            return hold(e, e.eventId(), Execution.TYPE_ID, e.sourceId(), e.eventTime(),
                    "commission " + e.commission().toPlainString() + " is a rebate, and the "
                    + "kernel refuses a negative fee. Representable on the wire, not yet bookable: "
                    + "the rebate policy is open");
        }

        PositionTracker tracker = trackerFor(identityOf(e.strategyId(), e.portfolioId(),
                                                        e.instrumentId()), spec.get());
        BigDecimal quantity = BigDecimal.valueOf(e.quantity());
        var outcome = e.commission() == null
                ? tracker.applyTrade(side.get(), quantity, e.price(), e.eventId())
                : tracker.applyTrade(side.get(), quantity, e.price(), e.commission(), e.eventId());

        return outcome.kind() == com.inventzia.pulse.finance.position.TradeOutcome.Kind.IGNORED_DUPLICATE
                ? IngestionResult.duplicate(e.eventId())
                : IngestionResult.applied();
    }

    /**
     * Book a charge.
     *
     * <p>Routed to {@code applyFeeInCurrency}, which is the definition of {@link Cost} rather than
     * a property of any particular charge: it reduces cash and accumulates the fees term. A
     * non-positive amount is held, because the kernel's {@code requirePositive} refuses both a
     * rebate and a zero charge, and an unknown charge should be absent rather than zero in any
     * case.
     */
    public IngestionResult accept(Cost c) {
        Objects.requireNonNull(c, "cost");

        Optional<IngestionResult> rejected = checkIdentity(
                c, c.accountingKey(), c.strategyId(), c.portfolioId(), c.instrumentId(),
                c.eventId(), Cost.TYPE_ID, c.sourceId(), c.eventTime());
        if (rejected.isPresent()) return rejected.get();

        Optional<InstrumentSpec> spec = catalog.specFor(c.instrumentId());
        if (spec.isEmpty()) {
            return hold(c, c.eventId(), Cost.TYPE_ID, c.sourceId(), c.eventTime(),
                    "no description published for instrument '" + c.instrumentId()
                    + "', so the charge cannot be checked against its settlement currency");
        }
        if (!spec.get().currency().equalsIgnoreCase(c.currency())) {
            return hold(c, c.eventId(), Cost.TYPE_ID, c.sourceId(), c.eventTime(),
                    "charge is in " + c.currency() + " but instrument '" + c.instrumentId()
                    + "' settles in " + spec.get().currency());
        }
        if (c.amount().signum() <= 0) {
            return hold(c, c.eventId(), Cost.TYPE_ID, c.sourceId(), c.eventTime(),
                    "amount " + c.amount().toPlainString() + " is not positive, and the kernel "
                    + "refuses a non-positive fee. A rebate or refund is representable but not "
                    + "yet bookable, and an unknown charge is absent rather than zero. "
                    + "Explanation given: " + c.explanation());
        }

        PositionTracker tracker = trackerFor(identityOf(c.strategyId(), c.portfolioId(),
                                                        c.instrumentId()), spec.get());
        boolean applied = tracker.applyFeeInCurrency(c.amount(), c.currency(), c.eventId());
        return applied ? IngestionResult.applied() : IngestionResult.duplicate(c.eventId());
    }

    /**
     * Always quarantines, by design.
     *
     * <p>Not a limitation to be fixed here. Undoing a booked event requires marking it excluded,
     * restoring the tracker from its checkpoint, and replaying the journal without it, because no
     * composition of the kernel's entry points reverses a fill that later fills have built on: the
     * allocation the voided fill performed against the exposure of the moment is not recoverable
     * from the current state, and an opposite-side trade manufactures realized PnL instead of
     * unwinding an allocation. Booking a void best-effort would leave books that are internally
     * consistent and wrong, which nothing downstream detects.
     *
     * <p>So it is held and surfaced until the journal supports replay with exclusion (D4b).
     */
    public IngestionResult accept(EventVoid v) {
        Objects.requireNonNull(v, "eventVoid");
        return hold(v, v.eventId(), EventVoid.TYPE_ID, v.sourceId(), v.eventTime(),
                "voids require replay with exclusion, which needs the journal (D4b). Voiding '"
                + v.voidedEventId() + "' of type " + v.voidedTypeId()
                + (v.replacedByEventId() == null
                        ? " with no replacement"
                        : " replaced by '" + v.replacedByEventId() + "'")
                + ". Held rather than approximated: no kernel entry point reverses a fill that "
                + "later fills have built on");
    }

    // ------------------------------------------------------------------
    // Inspection
    // ------------------------------------------------------------------

    /** The tracker for an identity, or empty if nothing has been booked against it. */
    public Optional<PositionTracker> trackerFor(AccountingIdentity identity) {
        return Optional.ofNullable(trackers.get(Objects.requireNonNull(identity, "identity")));
    }

    /** Every tracker, keyed by identity, in the order each was first booked. Unmodifiable. */
    public Map<AccountingIdentity, PositionTracker> trackers() {
        return Collections.unmodifiableMap(trackers);
    }

    public Quarantine quarantine() {
        return quarantine;
    }

    public InstrumentCatalog catalog() {
        return catalog;
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /**
     * The routing key must agree with the identity fields beside it.
     *
     * <p>The key is redundant by construction, carried so that routing agrees with the accounting
     * identity rather than with a topic's name. Redundancy only helps while it is checked: a key
     * disagreeing with its own fields would deliver an event to another position's tracker, and
     * both positions would then be wrong while each remained internally consistent.
     */
    private Optional<IngestionResult> checkIdentity(Datum payload, String accountingKey,
                                                    String strategyId, String portfolioId,
                                                    String instrumentId, String eventId,
                                                    String typeId, String sourceId,
                                                    long eventTime) {
        String expected;
        try {
            expected = identityOf(strategyId, portfolioId, instrumentId).key();
        } catch (IllegalArgumentException ex) {
            return Optional.of(hold(payload, eventId, typeId, sourceId, eventTime,
                    "identity fields are not a usable accounting identity: " + ex.getMessage()));
        }
        if (!expected.equals(accountingKey)) {
            return Optional.of(hold(payload, eventId, typeId, sourceId, eventTime,
                    "accountingKey '" + accountingKey + "' disagrees with the identity fields, "
                    + "which encode to '" + expected + "'. Booking it would credit another "
                    + "position's tracker"));
        }
        return Optional.empty();
    }

    private static AccountingIdentity identityOf(String strategyId, String portfolioId,
                                                 String instrumentId) {
        return new AccountingIdentity(strategyId, portfolioId, instrumentId);
    }

    private static Optional<Side> parseSide(String code) {
        if (code == null) return Optional.empty();
        return switch (code.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "BUY" -> Optional.of(Side.BUY);
            case "SELL" -> Optional.of(Side.SELL);
            default -> Optional.empty();
        };
    }

    /**
     * The tracker for an identity, created flat on first use.
     *
     * <p>Creation is lazy because a tracker's existence means "something has been booked against
     * this position", and pre-creating one per known instrument would make an untouched position
     * indistinguishable from a flat one that has traded.
     */
    private PositionTracker trackerFor(AccountingIdentity identity, InstrumentSpec spec) {
        return trackers.computeIfAbsent(identity, id -> PositionTracker.startingFlat(spec));
    }

    private IngestionResult hold(Datum payload, String eventId, String typeId, String sourceId,
                                 long eventTime, String reason) {
        quarantine.hold(new Quarantine.Entry(eventId, typeId, sourceId, eventTime, reason, payload));
        return IngestionResult.quarantined(reason);
    }
}
