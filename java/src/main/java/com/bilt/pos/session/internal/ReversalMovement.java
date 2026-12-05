/*
 *    ____  _ _ _
 *   | __ )(_) | |_
 *   |  _ \| | | __|
 *   | |_) | | | |_
 *   |____/|_|_|\__|
 *
 *   Bilt POS SDK
 *
 *   Internal API — subject to change without notice.
 */
package com.bilt.pos.session.internal;

import com.bilt.pos.session.ReversalStep;
import com.bilt.pos.session.TenderType;
import com.bilt.pos.session.settlement.PointRedemptionSource;
import com.bilt.pos.session.settlement.StoredValueLoadRecord;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One reversible movement of a prior sale: which leg it is and the POI reference to reverse it by.
 * The step determines the wire verb — {@code StoredValueRequest(Reverse)} for fulfilled load lines,
 * {@code ReversalRequest} for tender legs, and the matching {@code LoyaltyRequest} refund type for
 * loyalty legs — except a {@link ReversalStep#REDEMPTION}, whose source decides: points the
 * terminal spent as a payment ({@link PointRedemptionSource#PAYMENT}) are a tender leg.
 */
public final class ReversalMovement {

  /** Stable resume identity; unlike a step enum, supports several load reversals. */
  public static final class Key {
    private final ReversalStep step;
    private final String poiTransactionId;
    // not part of the identity: whether the reversed leg moved money, which guards a refund
    private final boolean moneyLeg;

    private Key(ReversalStep step, String poiTransactionId, boolean moneyLeg) {
      this.step = step;
      this.poiTransactionId = poiTransactionId;
      this.moneyLeg = moneyLeg;
    }

    public ReversalStep getStep() {
      return step;
    }

    /** Whether the movement is a money leg; see {@link ReversalMovement#isMoneyLeg()}. */
    public boolean isMoneyLeg() {
      return moneyLeg;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof Key)) {
        return false;
      }
      Key that = (Key) other;
      return step == that.step && poiTransactionId.equals(that.poiTransactionId);
    }

    @Override
    public int hashCode() {
      return Objects.hash(step, poiTransactionId);
    }
  }

  private final ReversalStep step;
  final String poiTransactionId;
  final Instant poiTransactionTimestamp;
  final BigDecimal amount;
  final TenderType tender;
  // a redemption's source; null for every other step
  private final PointRedemptionSource pointRedemptionSource;
  // a card payment's points part: zero when it had none, null when that is not known
  final BigDecimal pointRedemptionAmount;
  // the whole payment this movement returns some or all of, when known
  private final BigDecimal paymentAmount;

  public ReversalMovement(
      ReversalStep step, String poiTransactionId, Instant poiTransactionTimestamp) {
    this(step, poiTransactionId, poiTransactionTimestamp, null, defaultTender(step));
  }

  /**
   * @param amount what the original movement moved, when known; a full reversal returns this much
   *     when the terminal does not echo an amount
   * @param tender the money tender the movement returns to; {@code null} for loyalty movements and
   *     stored value load reversals, which are not tenders
   */
  public ReversalMovement(
      ReversalStep step,
      String poiTransactionId,
      Instant poiTransactionTimestamp,
      BigDecimal amount,
      TenderType tender) {
    this(
        step,
        poiTransactionId,
        poiTransactionTimestamp,
        amount,
        tender,
        step == ReversalStep.REDEMPTION ? PointRedemptionSource.LOYALTY : null,
        null,
        amount);
  }

  /**
   * Points the terminal spent as a payment of their own: a money leg, reversed with a {@code
   * ReversalRequest} and refunded with a {@code PaymentRequest(Refund)} by its POI reference.
   */
  public static ReversalMovement pointRedemptionPayment(
      String poiTransactionId, Instant poiTransactionTimestamp, BigDecimal amount) {
    return new ReversalMovement(
        ReversalStep.REDEMPTION,
        poiTransactionId,
        poiTransactionTimestamp,
        amount,
        TenderType.POINT_REDEMPTION,
        PointRedemptionSource.PAYMENT,
        null,
        amount);
  }

  private ReversalMovement(
      ReversalStep step,
      String poiTransactionId,
      Instant poiTransactionTimestamp,
      BigDecimal amount,
      TenderType tender,
      PointRedemptionSource pointRedemptionSource,
      BigDecimal pointRedemptionAmount,
      BigDecimal paymentAmount) {
    this.step = step;
    this.poiTransactionId = poiTransactionId;
    this.poiTransactionTimestamp = poiTransactionTimestamp;
    this.amount = amount;
    this.tender = tender;
    this.pointRedemptionSource = pointRedemptionSource;
    this.pointRedemptionAmount = pointRedemptionAmount;
    this.paymentAmount = paymentAmount;
  }

  private static TenderType defaultTender(ReversalStep step) {
    if (step == ReversalStep.CARD) {
      return TenderType.CARD;
    }
    if (step == ReversalStep.REDEMPTION) {
      return TenderType.POINT_REDEMPTION;
    }
    return step == ReversalStep.STORED_VALUE ? TenderType.STORED_VALUE : null;
  }

  public ReversalStep getStep() {
    return step;
  }

  public String getPoiTransactionId() {
    return poiTransactionId;
  }

  public Instant getPoiTransactionTimestamp() {
    return poiTransactionTimestamp;
  }

  public TenderType getTender() {
    return tender;
  }

  /** A redemption's source; {@code null} for every other step. */
  public PointRedemptionSource getPointRedemptionSource() {
    return pointRedemptionSource;
  }

  /**
   * Whether this movement moved money: a stored value load, a card, a stored value payment, or
   * points the terminal spent as a payment. A money leg has no store-and-forward retry, so a failed
   * one aborts by default, and once reversed it blocks a refund until the void is finished.
   */
  public boolean isMoneyLeg() {
    return isMoneyLeg(step, pointRedemptionSource);
  }

  private static boolean isMoneyLeg(ReversalStep step, PointRedemptionSource source) {
    return step == ReversalStep.STORED_VALUE_LOAD
        || step == ReversalStep.CARD
        || step == ReversalStep.STORED_VALUE
        || (step == ReversalStep.REDEMPTION && source == PointRedemptionSource.PAYMENT);
  }

  /**
   * This card payment movement with the payment's points part: zero when the card paid it all,
   * {@code null} when that is not known. Returned whole, the points part goes back to the member.
   */
  public ReversalMovement withPointRedemption(BigDecimal pointRedemptionAmount) {
    return new ReversalMovement(
        step,
        poiTransactionId,
        poiTransactionTimestamp,
        amount,
        tender,
        pointRedemptionSource,
        pointRedemptionAmount,
        paymentAmount);
  }

  /** This movement returning {@code amount} of its payment: part of it, or all of it. */
  public ReversalMovement withAmount(BigDecimal amount) {
    return new ReversalMovement(
        step,
        poiTransactionId,
        poiTransactionTimestamp,
        amount,
        tender,
        pointRedemptionSource,
        pointRedemptionAmount,
        paymentAmount);
  }

  /** Whether {@code returned} is this movement's whole payment, so its recorded split applies. */
  boolean returnsWhole(BigDecimal returned) {
    return paymentAmount != null && returned != null && paymentAmount.compareTo(returned) == 0;
  }

  public Key key() {
    return new Key(
        step, Objects.requireNonNull(poiTransactionId, "poiTransactionId"), isMoneyLeg());
  }

  /** The key of a reversed movement of {@code step}, a loyalty redemption for a redemption. */
  public static Key key(ReversalStep step, String poiTransactionId) {
    return key(
        step,
        poiTransactionId,
        step == ReversalStep.REDEMPTION ? PointRedemptionSource.LOYALTY : null);
  }

  /** The key of a reversed movement of {@code step}, with a redemption's {@code source}. */
  public static Key key(ReversalStep step, String poiTransactionId, PointRedemptionSource source) {
    return new Key(
        Objects.requireNonNull(step, "step"),
        Objects.requireNonNull(poiTransactionId, "poiTransactionId"),
        isMoneyLeg(step, source));
  }

  /**
   * The movements of a sale in reversal order — money legs first, mirroring the payment sequence's
   * reverse-commit unwind order — one per non-null reference. Every reference is nullable by
   * design: {@code null} means the sale has no such leg (a guest sale has no award, a card-only
   * sale no rebate or redemption, a rewards-covered sale no card leg), so no movement is produced
   * for it. Whether the resulting list may be empty is the caller's rule — the sessions guard it. A
   * card reference equal to the stored value one yields only the stored value movement.
   */
  public static List<ReversalMovement> ofSale(
      PoiRef card, PoiRef storedValue, PoiRef redemption, PoiRef rebate, PoiRef award) {
    return ofSale(
        List.of(),
        card == null ? List.of() : List.of(card),
        storedValue,
        redemption,
        rebate,
        award);
  }

  /**
   * A sale including stored value line fulfillments, reversed before its funding, and any number of
   * card payments, given in the order they were made and reversed newest first.
   */
  public static List<ReversalMovement> ofSale(
      List<StoredValueLoadRecord> storedValueLoads,
      List<PoiRef> cards,
      PoiRef storedValue,
      PoiRef redemption,
      PoiRef rebate,
      PoiRef award) {
    return ofSale(storedValueLoads, cards, List.of(), storedValue, redemption, rebate, award);
  }

  /**
   * A sale with points the terminal spent as payments of their own too, given in the order they
   * were made and reversed newest first, after the card payments: the same reversal by POI
   * reference, under {@link ReversalStep#REDEMPTION} with the {@link PointRedemptionSource#PAYMENT}
   * source. The explicit {@code redemption} is reversed after the stored value payment, as before.
   */
  public static List<ReversalMovement> ofSale(
      List<StoredValueLoadRecord> storedValueLoads,
      List<PoiRef> cards,
      List<PoiRef> pointRedemptionPayments,
      PoiRef storedValue,
      PoiRef redemption,
      PoiRef rebate,
      PoiRef award) {
    List<ReversalMovement> movements = new ArrayList<>();
    for (StoredValueLoadRecord load : storedValueLoads) {
      movements.add(
          new ReversalMovement(
              ReversalStep.STORED_VALUE_LOAD,
              load.getPoiTransactionId(),
              load.getPoiTransactionTimestamp()));
    }
    // a reference listed twice is one payment: reversing it twice would fail the second time.
    // A card reference equal to the stored value one is a gift card payment recorded the old
    // way; it is reversed once, as the stored value leg.
    Set<String> cardTxnIds = new HashSet<>();
    for (int i = cards.size() - 1; i >= 0; i--) {
      PoiRef card = cards.get(i);
      boolean giftCard = storedValue != null && storedValue.txnId.equals(card.txnId);
      if (!giftCard && cardTxnIds.add(card.txnId)) {
        // a sale's record leaves the points part out when the card paid it all
        movements.add(
            new ReversalMovement(
                    ReversalStep.CARD, card.txnId, card.timestamp, card.amount, TenderType.CARD)
                .withPointRedemption(
                    card.pointRedemptionAmount == null
                        ? BigDecimal.ZERO
                        : card.pointRedemptionAmount));
      }
    }
    for (int i = pointRedemptionPayments.size() - 1; i >= 0; i--) {
      PoiRef payment = pointRedemptionPayments.get(i);
      if (cardTxnIds.add(payment.txnId)) {
        movements.add(pointRedemptionPayment(payment.txnId, payment.timestamp, payment.amount));
      }
    }
    add(movements, ReversalStep.STORED_VALUE, storedValue);
    // the explicit redemption is a tender too: its recorded amount counts when the terminal does
    // not report one
    if (redemption != null) {
      movements.add(
          new ReversalMovement(
              ReversalStep.REDEMPTION,
              redemption.txnId,
              redemption.timestamp,
              redemption.amount,
              TenderType.POINT_REDEMPTION));
    }
    add(movements, ReversalStep.REBATE, rebate);
    add(movements, ReversalStep.AWARD, award);
    return movements;
  }

  /** Adds the leg's movement; a {@code null} reference means the sale has no such leg. */
  private static void add(List<ReversalMovement> movements, ReversalStep step, PoiRef ref) {
    if (ref != null) {
      movements.add(new ReversalMovement(step, ref.txnId, ref.timestamp));
    }
  }
}
