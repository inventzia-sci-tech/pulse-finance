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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Position and PnL accounting for one instrument. Pure: no engine, no persistence, no clock.
 *
 * <p>Deliberately independent of pulse-beacon and of any datum type. The accounting is the part
 * that must be provably right, and it is far easier to prove against fixtures than inside a running
 * engine. See {@code initialtransitioning.md}.
 *
 * <h2>Atomicity</h2>
 * <p>Every input either applies completely or changes nothing. {@link #applyTrade} computes the
 * whole next state into locals before assigning any field, and records the execution id only once
 * the computation has succeeded. This matters because {@link #vwap() VWAP division can throw}: an
 * earlier version mutated cash, fees and the applied-id set first, so a rejected sell left the
 * position unchanged but the cash moved, and retrying it returned
 * {@link TradeOutcome.Kind#IGNORED_DUPLICATE} - corrupt state that then looked like a duplicate.
 *
 * <h2>Quantities are integral</h2>
 * <p>{@link BigDecimal} carries them so that settling D1 does not change the type, but a
 * non-integral quantity is <em>rejected</em>. The reason is a contract, not a preference: the
 * generated {@code PositionState} datum declares {@code signedPosition} as {@code int64}, so a
 * fractional position could not be published faithfully. Refusing it here means the kernel cannot
 * reach a state its own wire format cannot express. Relaxing one requires relaxing both, together,
 * as a wire version bump.
 *
 * <h2>Prices may be zero or negative</h2>
 * <p>Only quantities are required positive. A price is any finite decimal, because rejecting
 * {@code price <= 0} is wrong for real instruments - CL settled negative in April 2020, and the old
 * implementation's {@code price <= 0} guard was identified in the transition review as unsuitable
 * for exactly the instrument in our own sample data. Reinstating it here would have been the same
 * mistake. A mark is likewise unconstrained, and a flat position reports zero unrealized PnL
 * without consulting the mark at all - no market price should be needed to value nothing.
 *
 * <h2>Reporting baseline</h2>
 * <p>Every PnL figure is measured against an explicit baseline: {@code openingEquity} plus the
 * {@code openingUnrealizedPnl} already present at it. Netting off that opening unrealized is what
 * keeps the reconciliation identity true when a tracker starts mid-life - without it, restoring one
 * unit acquired at 100 and currently marked at 120 reports 20 of profit before any market movement,
 * and the identity's two sides disagree by exactly that 20.
 *
 * <p>Not thread-safe; one instance per instrument, mutated by one caller.
 */
public final class PositionTracker {

    /**
     * Scale and rounding for every division (D2).
     *
     * <p>12 digits because that is {@code StorageMapping}'s {@code DECIMAL(38,12)} default: choosing
     * any other calculation scale guarantees a mismatch between what is computed and what survives a
     * persistence round trip. {@code HALF_EVEN} because it does not bias a long run of roundings.
     *
     * <p>An earlier version divided exactly and threw on a non-terminating quotient. That made the
     * missing policy visible, which was the point, but it is not shippable: an ordinary book
     * (1 @ 100, then 2 @ 101) could not report its own VWAP.
     */
    public static final int CALCULATION_SCALE = 12;
    public static final RoundingMode CALCULATION_ROUNDING = RoundingMode.HALF_EVEN;

    /*
     * D2, the two standing rules behind the scale above.
     *
     * 1. ANY NEW DIVISION MUST EITHER BE EXACT OR CANCEL.
     *    Addition here is exact, so rounding can only enter through a division. Exactly two
     *    exist: the reported VWAP, which no accounting figure is derived from, and costRemoved on
     *    a partial reduce. The second rounds, and the identity stays exact only because the same
     *    rounded quantity appears negated in `realized` and in the remaining notional, so the two
     *    cancel. That is a property of how the reduce is written, not an accident: a future
     *    division added without a cancelling counterpart will start the reconciliation residual
     *    drifting, and the failing assertion will not say why. Hence this note.
     *
     * 2. NO PRESENTATION ROUNDING HAPPENS HERE, BY DECISION.
     *    Every figure this class reports carries full calculation precision. Per-currency minor
     *    units and settlement rounding are deliberately out of scope for the first release and
     *    belong to a reporting or settlement layer that does not exist yet; see
     *    docs/spec-accounting-decisions.md. A caller that needs cents must round at its own
     *    boundary and must not feed the rounded value back into state.
     *
     * Known and deliberately unchecked: StorageMapping persists a decimal as DECIMAL(38,12),
     * which leaves 26 integer digits, so a value above roughly 1e26 would be computable here and
     * not storable. No runtime guard exists, because a 205 billion notional uses 12 integer
     * digits and no real book approaches the limit. Unlike the int64 quantity ceiling, which IS
     * guarded, this one is recorded rather than enforced.
     */

    private static final BigDecimal LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE);
    private static final BigDecimal LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE);

    /** Reference data for this instrument (D1): multiplier, currency, quantity scale. */
    private final InstrumentSpec instrument;

    /** The reporting baseline: equity at the start of the period this tracker measures. */
    private final BigDecimal openingEquity;

    /** Unrealized PnL already present at the baseline, excluded from every figure reported. */
    private final BigDecimal openingUnrealizedPnl;

    private BigDecimal signedPosition;

    /**
     * Signed cost notional of the open position, {@code signedPosition * vwap}.
     *
     * <p>Carried as a notional rather than a unit price so accumulation is additive and the division
     * happens once, on read. The old implementation had this right.
     */
    private BigDecimal signedNotional;

    private BigDecimal cash;
    private BigDecimal grossRealizedPnl;
    private BigDecimal cumulativeFees;
    private BigDecimal cumulativeIncome = BigDecimal.ZERO;
    private BigDecimal cumulativeWithholding = BigDecimal.ZERO;
    private BigDecimal cumulativeExternalCashFlow;

    /**
     * Cost basis moved out of this position by a corporate action, cumulatively (D3).
     *
     * <p>The basis-adjustment term. A spin-off transfers basis to another instrument: the notional falls with
     * no cash, no trade and no fee, so unrealized PnL rises by the transferred amount while
     * nothing was earned. Without this term the residual would be exactly that amount.
     *
     * <p>Note what does <em>not</em> need it. A pure ratio split scales the position and preserves
     * the notional, and the caller supplies the correspondingly adjusted mark, so
     * {@code (position x r) x (mark / r) - notional} is unchanged and so is equity. Splits balance
     * on the original four terms.
     */
    private BigDecimal cumulativeAdjustment;

    /**
     * Ids of every event already applied, for D4 duplicate rejection.
     *
     * <p>One set across all four inputs, not one per kind. Before this, only a trade carried an
     * id, so on replay a trade deduplicated correctly while the fee beside it double-charged, and
     * a replayed dividend or spin-off applied twice. Worse, double-applying a fee leaves the books
     * internally consistent, so {@link #assertReconciled} would not catch it: the numbers are
     * simply wrong.
     *
     * <p>Ids must therefore be unique across kinds. A venue execution id and a fee id are
     * naturally distinct; a caller minting its own should namespace them.
     */
    private final Set<String> appliedEventIds;

    private PositionTracker(InstrumentSpec instrument, BigDecimal openingEquity,
                            BigDecimal openingUnrealizedPnl, BigDecimal signedPosition,
                            BigDecimal signedNotional, BigDecimal cash,
                            BigDecimal grossRealizedPnl, BigDecimal cumulativeFees,
                            BigDecimal cumulativeIncome, BigDecimal cumulativeWithholding,
                            BigDecimal cumulativeExternalCashFlow,
                            BigDecimal cumulativeAdjustment,
                            Set<String> appliedEventIds) {
        this.instrument = instrument;
        this.openingEquity = openingEquity;
        this.openingUnrealizedPnl = openingUnrealizedPnl;
        this.signedPosition = signedPosition;
        this.signedNotional = signedNotional;
        this.cash = cash;
        this.grossRealizedPnl = grossRealizedPnl;
        this.cumulativeFees = cumulativeFees;
        this.cumulativeIncome = cumulativeIncome;
        this.cumulativeWithholding = cumulativeWithholding;
        this.cumulativeExternalCashFlow = cumulativeExternalCashFlow;
        this.cumulativeAdjustment = cumulativeAdjustment;
        this.appliedEventIds = new LinkedHashSet<>(appliedEventIds);
    }

    // ------------------------------------------------------------------
    // Construction. Three named entry points, because "start flat", "start a reporting period
    // from a position I already hold" and "restore a tracker exactly" need different inputs and
    // mean different things. A single constructor taking (cash, position, vwap) silently conflated
    // the second and third, and got the second's baseline wrong.
    // ------------------------------------------------------------------

    /** A tracker starting flat for the given instrument. */
    public static PositionTracker startingFlat(InstrumentSpec instrument) {
        return new PositionTracker(Objects.requireNonNull(instrument, "instrument"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, Set.of());
    }

    /**
     * Begin a new reporting period holding an existing position: acquisition-based accounting whose
     * baseline is the opening <em>market</em> valuation.
     *
     * <p>Use this to start a day, a run or a mandate from a position carried in. Cumulative totals
     * start at zero by definition - this is a new period, not a continuation - so it is <b>not</b>
     * restoration; for that use {@link #restore(PositionSnapshot)}, which also preserves the
     * applied execution ids this method necessarily starts empty.
     *
     * <p>{@code openingVwap} is what the position cost; {@code openingMark} is what it was worth
     * when the period began. They are different inputs on purpose. The baseline is the mark, and
     * the unrealized PnL already sitting between the two is recorded and netted out, so the period
     * reports only what happens during it.
     *
     * @param openingVwap per-unit acquisition VWAP; ignored when the position is zero
     * @param openingMark per-unit market price at the period's start; ignored when flat
     */
    public static PositionTracker openingPeriod(BigDecimal openingCash, BigDecimal openingPosition,
                                                BigDecimal openingVwap, BigDecimal openingMark,
                                                InstrumentSpec instrument) {
        Objects.requireNonNull(instrument, "instrument");
        Objects.requireNonNull(openingCash, "openingCash");
        requireQuantityScale(Objects.requireNonNull(openingPosition, "openingPosition"),
                "openingPosition", instrument);
        requirePublishable(openingPosition, "openingPosition");

        if (openingPosition.signum() == 0) {
            return new PositionTracker(instrument, openingCash, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, openingCash,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, Set.of());
        }
        Objects.requireNonNull(openingVwap, "openingVwap");
        Objects.requireNonNull(openingMark, "openingMark");
        BigDecimal notional = openingPosition.multiply(openingVwap);
        BigDecimal mult = instrument.multiplier();
        BigDecimal baseline = openingCash.add(openingPosition.multiply(openingMark).multiply(mult));
        BigDecimal openingUnrealized = openingPosition.multiply(openingMark.subtract(openingVwap))
                .multiply(mult);
        return new PositionTracker(instrument, baseline, openingUnrealized, openingPosition,
                notional, openingCash, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, Set.of());
    }

    /**
     * Restore a tracker to an exact earlier state, cumulative totals, reporting baseline and
     * applied execution ids included.
     *
     * <p>This is the recovery path. Everything a continuing tracker must not forget travels in the
     * snapshot - in particular the applied execution ids, without which the first replayed fill
     * after recovery is counted twice.
     */
    public static PositionTracker restore(PositionSnapshot s) {
        Objects.requireNonNull(s, "snapshot");
        requireQuantityScale(s.signedPosition(), "snapshot.signedPosition", s.instrument());
        requirePublishable(s.signedPosition(), "snapshot.signedPosition");
        return new PositionTracker(s.instrument(), s.openingEquity(), s.openingUnrealizedPnl(),
                s.signedPosition(), s.signedNotional(), s.cash(), s.grossRealizedPnl(),
                s.cumulativeFees(), s.cumulativeIncome(), s.cumulativeWithholding(),
                s.cumulativeExternalCashFlow(), s.cumulativeAdjustment(),
                s.appliedEventIds());
    }

    /** This tracker's complete state, for persistence or a later {@link #restore}. */
    public PositionSnapshot snapshot() {
        return new PositionSnapshot(cash, signedPosition, signedNotional, grossRealizedPnl,
                cumulativeFees, cumulativeIncome, cumulativeWithholding,
                cumulativeExternalCashFlow, cumulativeAdjustment, openingEquity,
                openingUnrealizedPnl, instrument, appliedEventIds);
    }

    // ------------------------------------------------------------------
    // Inputs
    // ------------------------------------------------------------------

    /** Apply a trade with no fee. */
    public TradeOutcome applyTrade(Side side, BigDecimal quantity, BigDecimal price,
                                   String eventId) {
        return applyTrade(side, quantity, price, BigDecimal.ZERO, eventId);
    }

    /**
     * Apply a trade, atomically.
     *
     * <p>Either every field moves or none does, and the execution id is recorded last. A rejected
     * trade - a non-integral quantity, a negative fee, or a VWAP whose division does not terminate -
     * leaves the tracker exactly as it was and may be retried once the cause is fixed.
     *
     * <p>The fee reduces cash and accumulates in {@link #cumulativeFees()}. It does <b>not</b> enter
     * the VWAP and does <b>not</b> reduce {@link #grossRealizedPnl()}: those are separate terms by
     * design (D3), and conflating them is what made the old pair of PnL figures impossible to
     * reconcile.
     *
     * @param eventId the venue's execution identifier. <b>Required</b> (D4): an event that cannot
     *                be deduplicated is a recovery hazard that only surfaces after a restart, so
     *                it is refused here where the gap can be fixed rather than left to make every
     *                future replay unsound. Already seen means the trade is ignored and
     *                {@link TradeOutcome.Kind#IGNORED_DUPLICATE} returned.
     */
    public TradeOutcome applyTrade(Side side, BigDecimal quantity, BigDecimal price,
                                   BigDecimal fee, String eventId) {
        Objects.requireNonNull(side, "side");
        requireEventId(eventId, "trade");
        requirePositive(quantity, "quantity");
        requireQuantityScale(quantity, "quantity", instrument);
        requireFinitePrice(price, "price");
        Objects.requireNonNull(fee, "fee");
        if (fee.signum() < 0) {
            throw new IllegalArgumentException("fee must not be negative: " + fee);
        }

        if (appliedEventIds.contains(eventId)) {
            return ignoredDuplicate();
        }

        // ---- compute the whole next state into locals; assign nothing yet ----
        BigDecimal signedQuantity = quantity.multiply(BigDecimal.valueOf(side.sign()));
        BigDecimal positionBefore = signedPosition;
        BigDecimal consideration = quantity.multiply(price).multiply(instrument.multiplier());

        BigDecimal nextCash = cash.subtract(consideration.multiply(BigDecimal.valueOf(side.sign())));
        BigDecimal nextFees = cumulativeFees;
        if (fee.signum() > 0) {
            nextCash = nextCash.subtract(fee);
            nextFees = nextFees.add(fee);
        }

        BigDecimal nextPosition;
        BigDecimal nextNotional;
        BigDecimal nextGross = grossRealizedPnl;
        TradeOutcome outcome;

        if (positionBefore.signum() == 0) {
            nextPosition = signedQuantity;
            nextNotional = signedQuantity.multiply(price);
            outcome = new TradeOutcome(TradeOutcome.Kind.OPEN, BigDecimal.ZERO, BigDecimal.ZERO,
                    quantity, price);
        } else if (positionBefore.signum() == side.sign()) {
            // Same direction: the position grows and its VWAP moves. No PnL realized.
            nextPosition = positionBefore.add(signedQuantity);
            nextNotional = signedNotional.add(signedQuantity.multiply(price));
            outcome = new TradeOutcome(TradeOutcome.Kind.ADD, BigDecimal.ZERO, BigDecimal.ZERO,
                    quantity, price);
        } else {
            BigDecimal exposure = positionBefore.abs();
            BigDecimal closedQuantity = quantity.min(exposure);

            // Realized PnL is computed from the signed NOTIONAL, never from a divided VWAP.
            // Reading a rounded VWAP back into an accumulating total would let that rounding
            // enter PnL permanently and compound across successive reduces.
            //
            //   costRemoved = notionalBefore * closedQty / exposure      (the only division)
            //   realized    = ( -signedClosedQty * price - costRemoved ) * multiplier
            //
            // The multiplier scales the WHOLE bracket: the notional is stored unmultiplied, so
            // multiplying only the proceeds mixes two different units - with CL's multiplier of
            // 1000 that error turned a realized 60,000 into 1,558,500.
            //
            // When closedQuantity == exposure (a close or a reversal) the division is exact and
            // costRemoved == notionalBefore, so only a partial reduce rounds at all.
            BigDecimal costRemoved = closedQuantity.compareTo(exposure) == 0
                    ? signedNotional
                    : signedNotional.multiply(closedQuantity)
                            .divide(exposure, CALCULATION_SCALE, CALCULATION_ROUNDING);
            BigDecimal signedClosedQuantity = closedQuantity.multiply(
                    BigDecimal.valueOf(side.sign()));
            BigDecimal realized = signedClosedQuantity.multiply(price).negate()
                    .subtract(costRemoved)
                    .multiply(instrument.multiplier());
            nextGross = grossRealizedPnl.add(realized);

            BigDecimal remainder = quantity.subtract(closedQuantity);
            if (remainder.signum() > 0) {
                // Reversal: flat through zero, then the remainder opens at the trade price.
                nextPosition = remainder.multiply(BigDecimal.valueOf(side.sign()));
                nextNotional = nextPosition.multiply(price);
                outcome = new TradeOutcome(TradeOutcome.Kind.REVERSE, closedQuantity, realized,
                        remainder, price);
            } else {
                nextPosition = positionBefore.add(signedQuantity);
                if (nextPosition.signum() == 0) {
                    nextNotional = BigDecimal.ZERO;
                    outcome = new TradeOutcome(TradeOutcome.Kind.CLOSE, closedQuantity, realized,
                            BigDecimal.ZERO, null);
                } else {
                    // The remaining notional is what was NOT allocated to the closed portion.
                    // Deriving it as nextPosition * vwapBefore instead would reintroduce the
                    // divided VWAP, and any rounding in it would then no longer cancel against
                    // the rounding in realized - which is what keeps the identity exact.
                    nextNotional = signedNotional.subtract(costRemoved);
                    outcome = new TradeOutcome(TradeOutcome.Kind.REDUCE, closedQuantity, realized,
                            BigDecimal.ZERO, null);
                }
            }
        }

        // The position must be publishable before anything is committed: PositionState.signedPosition
        // is int64, and a tracker that overflows it has reached a state its own wire format cannot
        // express.
        requirePublishable(nextPosition, "resulting position");

        // ---- commit ----
        cash = nextCash;
        cumulativeFees = nextFees;
        signedPosition = nextPosition;
        signedNotional = nextNotional;
        grossRealizedPnl = nextGross;
        appliedEventIds.add(eventId);              // last: only an applied trade is recorded
        assertReconciled("applyTrade");
        return outcome;
    }

    /**
     * Move cost basis out of this position without a trade, a fee or any cash (D3).
     *
     * <p>The spin-off case: part of the holding's basis belongs to a different instrument from now
     * on. The notional falls by {@code notionalRemoved}, so unrealized PnL rises, and the same
     * economic amount accumulates in {@link #cumulativeAdjustment()}, so net PnL does not move. A
     * negative value transfers basis in.
     *
     * <p><b>Units.</b> The two are not the same number. {@code notionalRemoved} is in the units of
     * {@link #signedNotional()}, which is quantity x price and carries <em>no</em> contract
     * multiplier, because that is what it is subtracted from. {@code cumulativeAdjustment} is
     * <em>monetary</em>, because every other term of the reconciliation identity is, so what
     * accumulates is {@code notionalRemoved x multiplier}. Conflating the two leaves a residual of
     * {@code notionalRemoved x (multiplier - 1)}, which is invisible at multiplier 1 and wrong for
     * every real futures contract.
     *
     * <p><b>Not for splits.</b> A ratio split preserves the notional and scales the position, and
     * balances on the four original terms. There is no input for one yet, and adding one is
     * separate work: the legacy implementation is not a usable guide, since it built a
     * {@code BigDecimal} from a {@code double} and truncated the position with a {@code (long)}
     * cast under its own {@code // TODO}.
     *
     * <p><b>What is rejected.</b> Only one state is arithmetically inadmissible: a flat position
     * holding a nonzero notional, which would report unrealized PnL on nothing and is already
     * refused by {@link PositionSnapshot}. Since a flat tracker's notional is zero, that makes zero
     * the only adjustment a flat tracker accepts.
     *
     * <p>No sign relationship between basis and position is required. An earlier version demanded
     * that they share a sign, which is false as soon as prices may be negative: a long acquired at
     * -5 holds a negative notional legitimately, and the rule rejected even a zero-valued
     * adjustment against it. It also means basis may be transferred out beyond the whole of it,
     * leaving a negative remainder on a long. That is representable and the identity holds through
     * it; whether a particular corporate action should do so is a question about the data, to be
     * answered by the caller, not an invariant of the arithmetic.
     *
     * <p>Validated before anything is committed, so a rejected adjustment leaves the tracker
     * untouched and its event id unclaimed.
     *
     * @throws IllegalArgumentException if a nonzero adjustment is applied to a flat position
     */
    public boolean applyBasisAdjustment(BigDecimal notionalRemoved, String eventId) {
        Objects.requireNonNull(notionalRemoved, "notionalRemoved");
        requireEventId(eventId, "basis adjustment");
        if (appliedEventIds.contains(eventId)) {
            return false;
        }
        BigDecimal nextNotional = signedNotional.subtract(notionalRemoved);
        if (signedPosition.signum() == 0 && nextNotional.signum() != 0) {
            throw new IllegalArgumentException(
                    "a basis transfer of " + notionalRemoved.toPlainString() + " would leave a flat "
                    + "position carrying a notional of " + nextNotional.toPlainString()
                    + ", which would report unrealized PnL on no position");
        }

        // ---- commit ----
        signedNotional = nextNotional;
        cumulativeAdjustment = cumulativeAdjustment
                .add(notionalRemoved.multiply(instrument.multiplier()));
        appliedEventIds.add(eventId);
        assertReconciled("applyBasisAdjustment");
        return true;
    }

    /**
     * Book a paid cash distribution: income, the tax withheld from it, and the net cash, as one
     * indivisible operation (D3).
     *
     * <p><b>One operation, not two, and that is a correctness requirement rather than tidiness.</b>
     * A dividend is one business event with one id. Calling an income entry point and then a
     * withholding one would mean the shared applied-id set suppresses the second call, booking the
     * gross and silently dropping the tax; and even with separate ids, a refusal between the two
     * would leave the books half-posted. So everything is validated first, then cash and both
     * accumulators move together, and the id is recorded last.
     *
     * <p><b>Payment basis.</b> This is a distribution that has been paid, not declared and not
     * accrued. Recognising entitlement would need a receivable, and the only assets this class
     * knows are cash and the position: a receivable has to enter {@code equity()} or net PnL is
     * wrong between record date and payment, which is a further term and a separate change.
     * Payables on a short that owes but has not yet paid are the same missing item.
     *
     * <p><b>Nothing is derived from the position held.</b> Both amounts come from the source.
     * Entitlement is fixed at the record date and the position now may differ from the position
     * then, so computing a dividend from current holdings would be wrong exactly when it mattered.
     *
     * @param grossIncome  income before tax, <b>signed</b>: negative when a short position is
     *                     debited. Zero is permitted, for a distribution that is pure withholding
     * @param withholding  tax withheld, as a positive deduction, or zero. Negative is refused: a
     *                     reclaim or refund is a different event whose signed semantics are not
     *                     defined, and the accumulator is kept so that remains addable later
     * @return {@code true} if applied, {@code false} if {@code eventId} was already seen
     * @throws IllegalArgumentException if withholding is negative, or if either amount is null
     */
    public boolean applyCashDistribution(BigDecimal grossIncome, BigDecimal withholding,
                                         String eventId) {
        Objects.requireNonNull(grossIncome, "grossIncome");
        Objects.requireNonNull(withholding, "withholding");
        requireEventId(eventId, "cash distribution");
        if (withholding.signum() < 0) {
            throw new IllegalArgumentException(
                    "withholding must not be negative: " + withholding.toPlainString()
                    + ". A positive value is tax deducted at source; a reclaim or refund is a "
                    + "different event whose signed semantics are deliberately undefined in v1, "
                    + "and cumulativeWithholding is kept separate so one can be added later.");
        }
        if (appliedEventIds.contains(eventId)) {
            return false;
        }

        // Validation is complete, so the three movements below cannot be interrupted part-way.
        BigDecimal netCash = grossIncome.subtract(withholding);

        // ---- commit ----
        cash = cash.add(netCash);
        cumulativeIncome = cumulativeIncome.add(grossIncome);
        cumulativeWithholding = cumulativeWithholding.add(withholding);
        appliedEventIds.add(eventId);
        assertReconciled("applyCashDistribution");
        return true;
    }

    /**
     * Scale the position by a whole-unit ratio, preserving the cost basis: a split (D3).
     *
     * <p>{@code aftUnit} shares replace every {@code preUnit} held, so a two-for-one split is
     * {@code applySplit(1, 2, id)} and a one-for-three reverse split is {@code applySplit(3, 1, id)}.
     *
     * <p><b>The ratio arrives as two integers and is never pre-divided.</b> A three-for-one as a
     * single decimal multiplier is 3, which is exact, but its price counterpart is one third and a
     * reverse split takes the quantity to a third, neither of which terminates. Carrying the ratio
     * and applying it as a multiply followed by a divide keeps the division cancelling, which is
     * this class's first standing rule. The legacy implementation did the opposite: it built a
     * {@code BigDecimal} from a {@code double} and truncated the position with a {@code (long)}
     * cast under its own {@code // TODO}.
     *
     * <p><b>Why no accounting term moves.</b> The notional is untouched, so the cost basis is
     * preserved and the reported VWAP changes by exactly the inverse ratio without any figure
     * being rounded. That is a direct consequence of the D2 decision to hold signed notional
     * rather than VWAP: had the per-unit price been stored, every split would have needed a
     * rounding policy. The reconciliation identity is untouched for a sharper reason, visible in
     * the residual's own derivation: both sides carry {@code signedPosition x mark x multiplier}
     * and it is evaluated at a mark of zero, where position does not appear at all. A split is
     * therefore invisible to the check, which is correct rather than a gap, because nothing was
     * earned or spent.
     *
     * <p><b>Whole units only, and a remainder is refused rather than truncated.</b> A
     * three-for-two split of five units would yield seven and a half, which D1 forbids: the
     * position would not fit {@code PositionState.signedPosition}, an int64. Real venues settle that
     * remainder in cash, which is a cash-in-lieu policy this kernel has no input for, so the
     * event is refused and named rather than silently rounded. Truncating it would quietly destroy
     * value, which is exactly what the legacy {@code (long)} cast did.
     *
     * @param preUnit  units held before, strictly positive
     * @param aftUnit  units held after, strictly positive
     * @return {@code true} if applied, {@code false} if {@code eventId} was already seen
     * @throws IllegalArgumentException if either side of the ratio is not positive, or if the
     *         resulting position would not be a whole number
     */
    public boolean applySplit(long preUnit, long aftUnit, String eventId) {
        requireEventId(eventId, "split");
        if (preUnit <= 0 || aftUnit <= 0) {
            throw new IllegalArgumentException(
                    "a split ratio must be strictly positive on both sides: " + aftUnit + " for "
                    + preUnit);
        }
        if (appliedEventIds.contains(eventId)) {
            return false;
        }

        // Multiply then divide, so the division cancels and no precision is invented.
        BigDecimal scaled = signedPosition.multiply(BigDecimal.valueOf(aftUnit));
        BigDecimal[] quotientAndRemainder =
                scaled.divideAndRemainder(BigDecimal.valueOf(preUnit));
        if (quotientAndRemainder[1].signum() != 0) {
            throw new IllegalArgumentException(
                    "a split of " + aftUnit + " for " + preUnit + " leaves a fractional position: "
                    + signedPosition.toPlainString() + " becomes "
                    + scaled.toPlainString() + "/" + preUnit + ". Whole units only, because "
                    + "PositionState.signedPosition is an int64 (D1); the remainder a venue would "
                    + "settle in cash needs a cash-in-lieu input this kernel does not have. "
                    + "Refused rather than truncated: truncating destroys value silently.");
        }
        BigDecimal nextPosition = quotientAndRemainder[0];
        requirePublishable(nextPosition, "post-split position");

        // ---- commit ----
        signedPosition = nextPosition;        // the notional is deliberately untouched
        appliedEventIds.add(eventId);
        assertReconciled("applySplit");
        return true;
    }

    /**
     * A standalone fee in the instrument's own currency.
     *
     * @return {@code true} if applied, {@code false} if {@code eventId} was already seen. Reported
     *         rather than silently ignored, so a caller can tell a redelivery from a new charge.
     */
    public boolean applyFee(BigDecimal fee, String eventId) {
        requirePositive(fee, "fee");
        requireEventId(eventId, "fee");
        if (appliedEventIds.contains(eventId)) {
            return false;
        }
        cash = cash.subtract(fee);
        cumulativeFees = cumulativeFees.add(fee);
        appliedEventIds.add(eventId);
        assertReconciled("applyFee");
        return true;
    }

    /**
     * A standalone fee, with its currency stated.
     *
     * <p>Rejected unless it matches the instrument's currency. The spec is the single source for
     * currency (D1), and adding unlike amounts silently is how a book comes to report a number
     * that means nothing. Converting is a deliberate operation that belongs to a cash-flow event,
     * not to a side effect of booking a fee.
     *
     * <p><b>Named rather than overloaded</b>, deliberately. With the event id now mandatory, an
     * {@code applyFee(BigDecimal, String)} overload pair would be ambiguous between a currency and
     * an id, and the compiler would silently pick one: a call meaning
     * {@code applyFee(amount, "EUR")} resolved to the id form and booked the fee under event id
     * "EUR" instead of rejecting the currency. A distinct name makes that impossible.
     */
    public boolean applyFeeInCurrency(BigDecimal fee, String currency, String eventId) {
        requireSameCurrency(currency, "fee");
        return applyFee(fee, eventId);
    }

    /**
     * A deposit (positive) or withdrawal (negative) that is not a trade.
     *
     * <p>Tracked separately because it changes equity without producing trading PnL. Omitting the
     * term would report a 10,000 deposit as 10,000 of profit.
     */
    public boolean applyExternalCashFlow(BigDecimal amount, String eventId) {
        Objects.requireNonNull(amount, "amount");
        requireEventId(eventId, "cash flow");
        if (appliedEventIds.contains(eventId)) {
            return false;
        }
        cash = cash.add(amount);
        cumulativeExternalCashFlow = cumulativeExternalCashFlow.add(amount);
        appliedEventIds.add(eventId);
        assertReconciled("applyExternalCashFlow");
        return true;
    }

    /** An external cash flow, with its currency stated; rejected unless it matches (D1). */
    public boolean applyExternalCashFlowInCurrency(BigDecimal amount, String currency,
                                                   String eventId) {
        requireSameCurrency(currency, "cash flow");
        return applyExternalCashFlow(amount, eventId);
    }

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    public BigDecimal signedPosition() { return signedPosition; }

    public BigDecimal cash() { return cash; }

    /** Realized trading PnL, <em>gross</em>: before fees, excluding external cash flows. */
    public BigDecimal grossRealizedPnl() { return grossRealizedPnl; }

    public BigDecimal cumulativeFees() { return cumulativeFees; }

    /**
     * Income earned on the holding, cumulatively and <em>gross</em> of withholding (D3).
     *
     * <p>A term of its own because a dividend is neither trading profit nor a contribution. Before
     * it existed the choice was to book one as an external cash flow, which keeps the identity
     * whole while excluding it from performance and so understates total return, or as realised
     * PnL, which includes it while calling it trading profit.
     *
     * <p><b>Signed.</b> A short position pays the distribution, so income can be negative, and the
     * sign carries the direction. That is a deliberate departure from {@link #cumulativeFees},
     * whose inputs must be positive: conflating the two is what made a rebate unbookable.
     */
    public BigDecimal cumulativeIncome() { return cumulativeIncome; }

    /**
     * Tax withheld at source on income, cumulatively, as a positive deduction (D3).
     *
     * <p>Separate from {@link #cumulativeFees} deliberately, though both subtract. A reclaim needs
     * tax distinguishable from commission, and folding them together would be arithmetically
     * right and destroy the only thing the distinction is for.
     */
    public BigDecimal cumulativeWithholding() { return cumulativeWithholding; }

    public BigDecimal cumulativeExternalCashFlow() { return cumulativeExternalCashFlow; }

    /**
     * Cost basis moved out by corporate actions, cumulatively, as a <em>monetary</em> amount (D3):
     * the notional removed multiplied by the contract multiplier, so it is commensurable with the
     * other terms of the reconciliation identity. See {@link #applyBasisAdjustment}.
     */
    public BigDecimal cumulativeAdjustment() { return cumulativeAdjustment; }

    /** This instrument's reference data (D1). */
    public InstrumentSpec instrument() { return instrument; }

    /** Shorthand for {@code instrument().multiplier()}. */
    public BigDecimal multiplier() { return instrument.multiplier(); }

    /** Shorthand for {@code instrument().currency()}. */
    public String currency() { return instrument.currency(); }

    /** The reporting baseline, excluded from every PnL figure reported here. */
    public BigDecimal openingEquity() { return openingEquity; }

    /** Unrealized PnL already present at the baseline, likewise excluded. */
    public BigDecimal openingUnrealizedPnl() { return openingUnrealizedPnl; }

    /**
     * Per-unit VWAP of the open position, or empty when flat.
     *
     * <p>Empty rather than zero: a flat position has no average price, and returning zero invites a
     * caller to report "VWAP 0.00" in a statement. Note that the generated {@code PositionState} datum
     * publishes {@code 0} for a flat position, as the original did - see
     * {@code schemas/position.yaml} for that conversion and why it is safe (the datum also carries
     * {@code signedPosition}, so "flat" remains distinguishable from "acquired at zero").
     *
     * <p><b>Reporting only.</b> This is a divided value at {@link #CALCULATION_SCALE}, and no
     * accounting figure is derived from it - realized PnL comes from the signed notional and
     * unrealized PnL from {@link #signedNotional}. That separation is what keeps the reconciliation
     * identity exact: a rounded VWAP read back into a total would compound across reduces.
     */
    public Optional<BigDecimal> vwap() {
        if (signedPosition.signum() == 0) {
            return Optional.empty();
        }
        return Optional.of(signedNotional.divide(signedPosition,
                CALCULATION_SCALE, CALCULATION_ROUNDING));
    }

    /**
     * The signed cost notional of the open position: {@code signedPosition * vwap}, undivided.
     *
     * <p>The accounting source of truth, and what a checkpoint file must carry instead of a VWAP.
     * The
     * old {@code PosPnLTracker} stored exactly this in its {@code posVwap} field and divided only in
     * {@code getUnitVwap()} - a detail worth preserving rather than rediscovering.
     */
    public BigDecimal signedNotional() { return signedNotional; }

    /**
     * Unrealized PnL at a mark price: {@code signedPosition * (mark - vwap) * multiplier}.
     *
     * <p>Zero when flat, <em>without examining the mark</em>: valuing nothing needs no market price,
     * and requiring one would reject a legitimate flat-book valuation.
     */
    /*
     * Untracked positions (the old system's "blacklist"). A delisted security, or one whose ticker
     * moved out of the followed universe, still holds a position whose accounting must march
     * forward but which cannot be marked live. The state is reversible: if the name returns it is
     * un-blacklisted and marking resumes.
     *
     * This class tolerates that almost by accident, and the accident is worth naming: `mark` is a
     * parameter to each query rather than stored state, so an unmarkable position simply has no
     * caller supplying one, and nothing here goes stale. What is missing is anywhere to record
     * THAT a position is unmarkable and why, which belongs in the checkpoint rather than here, and
     * a rule for whether fees and cash flows still accrue on a delisted name. Both are open; see
     * docs/spec-accounting-decisions.md.
     *
     * The consequence for callers: a mark-dependent figure on an unmarkable position must be
     * reported as UNAVAILABLE, never as zero and never as a last-known value re-presented as
     * current. The old code used NaN as the absent-price sentinel and left commented-out NaN
     * debugging behind as evidence of the trouble that caused.
     */

    public BigDecimal unrealizedPnl(BigDecimal mark) {
        if (signedPosition.signum() == 0) {
            return BigDecimal.ZERO;
        }
        requireFinitePrice(mark, "mark");
        // ( signedPosition * mark - signedNotional ) * multiplier.
        //
        // Exact: no division, so no rounding enters an accounting figure. Algebraically identical
        // to signedPosition * (mark - vwap) * multiplier only when the VWAP divides exactly - which
        // is precisely the case that cannot be assumed. The old PosPnLTracker computed it this way
        // too (`_unRealizedPnl = mark * sgndPos` then `.minus(posVwap)`), and an earlier draft of
        // this class regressed from it.
        return signedPosition.multiply(mark).subtract(signedNotional).multiply(instrument.multiplier());
    }

    /**
     * Unrealized PnL accrued <em>during this reporting period</em>: {@link #unrealizedPnl(BigDecimal)}
     * less the {@link #openingUnrealizedPnl()} already present at the baseline.
     *
     * <p>This, not the raw figure, is the term in the reconciliation identity. For a tracker that
     * began flat or at its acquisition price the two are identical.
     */
    public BigDecimal unrealizedPnlThisPeriod(BigDecimal mark) {
        return unrealizedPnl(mark).subtract(openingUnrealizedPnl);
    }

    /** Mark-to-market value of the open position; zero when flat, whatever the mark. */
    public BigDecimal positionValue(BigDecimal mark) {
        if (signedPosition.signum() == 0) {
            return BigDecimal.ZERO;
        }
        requireFinitePrice(mark, "mark");
        return signedPosition.multiply(mark).multiply(instrument.multiplier());
    }

    /** {@code cash + positionValue(mark)}. */
    public BigDecimal equity(BigDecimal mark) {
        return cash.add(positionValue(mark));
    }

    /**
     * Net PnL since the reporting baseline:
     * {@code equity(mark) - openingEquity - cumulativeExternalCashFlow}.
     *
     * <p>One side of the reconciliation identity; the other is
     * {@code grossRealizedPnl + unrealizedPnlThisPeriod(mark) - cumulativeFees}.
     */
    public BigDecimal netPnl(BigDecimal mark) {
        return equity(mark).subtract(openingEquity).subtract(cumulativeExternalCashFlow);
    }

    /**
     * The reconciliation residual: zero whenever the accounting is self-consistent.
     *
     * <p>What the old implementation was most of the way towards and never finished. Note what it is
     * <em>not</em>: a comparison of two PnL figures for equality. Gross trading PnL, fees and
     * external cash flows are separate terms, and a fee on an unchanged-price round trip leaves
     * gross at zero while equity falls - so a direct equality would be false on correct books.
     *
     * <p>A non-zero result is a bug in this class, not a data problem. Callers should treat it as
     * fatal.
     */
    public BigDecimal reconciliationDiscrepancy(BigDecimal mark) {
        BigDecimal fromComponents = grossRealizedPnl
                .add(unrealizedPnlThisPeriod(mark))
                .add(cumulativeIncome)
                .subtract(cumulativeWithholding)
                .subtract(cumulativeFees)
                .subtract(cumulativeAdjustment);
        return netPnl(mark).subtract(fromComponents);
    }

    /**
     * Fail immediately if the reconciliation identity no longer holds (D3).
     *
     * <p>Called after every mutation, so the operation that broke the books is named rather than
     * the discrepancy being discovered at the next report, by which time the cause is gone. A
     * non-zero residual is a defect in this class, never bad input: every input is validated
     * before it is applied, and the identity is an arithmetic consequence of the state, not a
     * claim about the data.
     *
     * <p>The residual is <b>mark-independent</b>, which is what makes this check possible without
     * a price: in
     * {@code netPnl(m) - [gross + (unrealized(m) - openingUnrealized) - fees - adjustment]}
     * the {@code m} terms cancel, since {@code netPnl} and {@code unrealized} both carry
     * {@code signedPosition x m x multiplier} with opposite signs. Evaluated at zero for that
     * reason, and {@code theResidualIsMarkIndependent} pins the property.
     *
     * @throws IllegalStateException naming the operation and the residual
     */
    private void assertReconciled(String operation) {
        BigDecimal residual = reconciliationDiscrepancy(BigDecimal.ZERO);
        if (residual.signum() != 0) {
            throw new IllegalStateException(
                    "the reconciliation identity no longer holds after " + operation
                    + ": residual " + residual.toPlainString() + ". This is a defect in "
                    + "PositionTracker, not a data problem; the accounting cannot be trusted and "
                    + "the run must not continue. State: position=" + signedPosition
                    + " notional=" + signedNotional + " cash=" + cash
                    + " gross=" + grossRealizedPnl + " fees=" + cumulativeFees
                    + " externalCashFlow=" + cumulativeExternalCashFlow
                    + " adjustment=" + cumulativeAdjustment);
        }
    }

    /** Whether this event id has already been applied (D4). */
    public boolean hasApplied(String eventId) {
        return appliedEventIds.contains(eventId);
    }

    // ------------------------------------------------------------------

    private TradeOutcome ignoredDuplicate() {
        return new TradeOutcome(TradeOutcome.Kind.IGNORED_DUPLICATE, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, null);
    }

    private static BigDecimal requirePositive(BigDecimal v, String what) {
        Objects.requireNonNull(v, what);
        if (v.signum() <= 0) {
            throw new IllegalArgumentException(what + " must be strictly positive: " + v);
        }
        return v;
    }

    /**
     * A price or mark may be zero or negative; it may not be absent.
     *
     * <p>Named for what it checks so the absence of a positivity constraint is visible as a
     * decision rather than looking like an omission.
     */
    private static BigDecimal requireFinitePrice(BigDecimal v, String what) {
        return Objects.requireNonNull(v, what);
    }

    /**
     * A position must fit {@code int64}, because that is what {@code PositionState.signedPosition}
     * declares.
     *
     * <p>Checked on the <em>resulting</em> position before any commit, and on opening and restored
     * positions. Validating only the incoming quantity is not enough: buying {@code Long.MAX_VALUE}
     * units and then one more passes every per-trade check and still leaves a position of
     * 9223372036854775808, which cannot be published.
     */
    private static BigDecimal requirePublishable(BigDecimal position, String what) {
        if (position.compareTo(LONG_MAX) > 0 || position.compareTo(LONG_MIN) < 0) {
            throw new IllegalArgumentException(
                    what + " does not fit int64: " + position.toPlainString()
                    + ". PositionState.signedPosition is int64, so this position could not be "
                    + "published (D1).");
        }
        return position;
    }

    /**
     * A quantity may be no finer than the instrument permits (D1).
     *
     * <p>Honours {@link InstrumentSpec#quantityScale()} rather than hardcoding whole numbers, so
     * the field is real rather than decorative. {@code InstrumentSpec} separately refuses a scale
     * the wire format cannot carry, which is what keeps the kernel from reaching a state its own
     * schema cannot express.
     */
    private static BigDecimal requireQuantityScale(BigDecimal v, String what,
                                                   InstrumentSpec instrument) {
        int scale = Math.max(v.stripTrailingZeros().scale(), 0);
        if (scale > instrument.quantityScale()) {
            throw new IllegalArgumentException(
                    what + " has " + scale + " decimal place(s), but " + instrument.instrumentId()
                    + " permits " + instrument.quantityScale() + ": " + v.toPlainString());
        }
        return v;
    }

    /**
     * Every mutation needs an id, because one that cannot be deduplicated cannot survive a replay.
     *
     * <p>Refused at the boundary rather than accepted and discovered after a restart, when the
     * double-applied event is indistinguishable from a genuine second one.
     */
    private static String requireEventId(String eventId, String what) {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException(
                    "a " + what + " needs an event id: without one it cannot be deduplicated, so "
                    + "a replay or a redelivery would apply it twice (D4).");
        }
        return eventId;
    }

    private void requireSameCurrency(String currency, String what) {
        Objects.requireNonNull(currency, "currency");
        if (!instrument.currency().equalsIgnoreCase(currency)) {
            throw new IllegalArgumentException(
                    what + " is in " + currency + " but " + instrument.instrumentId()
                    + " is accounted in " + instrument.currency()
                    + "; converting is a deliberate cash-flow event, not a side effect.");
        }
    }
}
