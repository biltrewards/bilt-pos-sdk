/*
 *    ____  _ _ _
 *   | __ )(_) | |_
 *   |  _ \| | | __|
 *   | |_) | | | |_
 *   |____/|_|_|\__|
 *
 *   Bilt POS SDK
 */
package com.bilt.pos.session.settlement;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

/**
 * Persistable reference for voiding or refunding one point redemption of an original sale. Build it
 * with the factory for how the sale took the points; the SDK picks the terminal request from it, so
 * it is the only place the two kinds differ:
 *
 * <ul>
 *   <li>{@link #loyalty(String, Instant, BigDecimal, String)}: the explicit loyalty redemption,
 *       refunded with a {@code LoyaltyRequest} {@code RedemptionRefund} for the member.
 *   <li>{@link #payment(String, Instant, BigDecimal)}: points the terminal spent as a payment of
 *       their own (implicit loyalty), refunded with a {@code PaymentRequest(Refund)}.
 * </ul>
 *
 * Persist {@link #getSource()} with the other fields to rebuild it with the right factory.
 */
public final class PointRedemptionRecord {

  private final PointRedemptionSource source;
  private final String poiTransactionId;
  private final Instant poiTransactionTimestamp;
  private final BigDecimal amount;
  private final String memberId;

  private PointRedemptionRecord(
      PointRedemptionSource source,
      String poiTransactionId,
      Instant poiTransactionTimestamp,
      BigDecimal amount,
      String memberId) {
    this.source = source;
    this.poiTransactionId = Objects.requireNonNull(poiTransactionId, "poiTransactionId");
    this.poiTransactionTimestamp = poiTransactionTimestamp;
    this.amount = amount;
    this.memberId = memberId;
  }

  /**
   * An explicit loyalty redemption, refunded for {@code memberId}.
   *
   * @param amount the money value redeemed, or {@code null} when it was not recorded
   * @throws NullPointerException without a POI reference or a member
   */
  public static PointRedemptionRecord loyalty(
      String poiTransactionId,
      Instant poiTransactionTimestamp,
      BigDecimal amount,
      String memberId) {
    return new PointRedemptionRecord(
        PointRedemptionSource.LOYALTY,
        poiTransactionId,
        poiTransactionTimestamp,
        amount,
        Objects.requireNonNull(memberId, "memberId"));
  }

  /**
   * Points the terminal spent as a payment of their own.
   *
   * @param amount the money value redeemed, or {@code null} when it was not recorded
   * @throws NullPointerException without a POI reference
   */
  public static PointRedemptionRecord payment(
      String poiTransactionId, Instant poiTransactionTimestamp, BigDecimal amount) {
    return new PointRedemptionRecord(
        PointRedemptionSource.PAYMENT, poiTransactionId, poiTransactionTimestamp, amount, null);
  }

  /**
   * The persistable reference of a redemption the terminal reported a POI reference for. {@code
   * memberId} is required for a {@link PointRedemptionSource#LOYALTY} redemption and ignored for a
   * payment.
   */
  public static PointRedemptionRecord from(PointRedemption redemption, String memberId) {
    Objects.requireNonNull(redemption, "redemption");
    return redemption.getSource() == PointRedemptionSource.LOYALTY
        ? loyalty(
            redemption.getPoiTransactionId(),
            redemption.getPoiTransactionTimestamp(),
            redemption.getAmount(),
            memberId)
        : payment(
            redemption.getPoiTransactionId(),
            redemption.getPoiTransactionTimestamp(),
            redemption.getAmount());
  }

  /** How the sale took the points: the request a void or refund sends depends on it. */
  public PointRedemptionSource getSource() {
    return source;
  }

  public String getPoiTransactionId() {
    return poiTransactionId;
  }

  public Instant getPoiTransactionTimestamp() {
    return poiTransactionTimestamp;
  }

  /** The money value of the points redeemed, or {@code null} when it was not recorded. */
  public BigDecimal getAmount() {
    return amount;
  }

  /** The member a loyalty redemption is refunded for; {@code null} for a payment. */
  public String getMemberId() {
    return memberId;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof PointRedemptionRecord)) {
      return false;
    }
    PointRedemptionRecord that = (PointRedemptionRecord) other;
    return source == that.source
        && poiTransactionId.equals(that.poiTransactionId)
        && Objects.equals(poiTransactionTimestamp, that.poiTransactionTimestamp)
        && (amount == null
            ? that.amount == null
            : that.amount != null && amount.compareTo(that.amount) == 0)
        && Objects.equals(memberId, that.memberId);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        source,
        poiTransactionId,
        poiTransactionTimestamp,
        amount == null ? null : amount.stripTrailingZeros(),
        memberId);
  }

  @Override
  public String toString() {
    return "PointRedemptionRecord(" + source + " " + poiTransactionId + ", " + amount + ")";
  }
}
