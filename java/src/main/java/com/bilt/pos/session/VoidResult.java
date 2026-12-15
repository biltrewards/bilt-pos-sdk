/*
 *    ____  _ _ _
 *   | __ )(_) | |_
 *   |  _ \| | | __|
 *   | |_) | | | |_
 *   |____/|_|_|\__|
 *
 *   Bilt POS SDK
 */
package com.bilt.pos.session;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Outcome of {@code voidTransaction()}: the payment reversal plus a best-effort loyalty award
 * reversal.
 *
 * <p>The result describes the movements <em>this call</em> reversed. A resumed void — a retry after
 * a partial void aborted — does not restate the movements earlier attempts reversed: its amount,
 * transaction reference, and receipts cover only the legs sent this time (and may all be absent
 * when the retry found nothing left to send). A register printing a void receipt should print it
 * from the attempt that reversed the money leg, or reprint via the transaction status query.
 */
public final class VoidResult {

  private final boolean success;
  private final BigDecimal reversedAmount;
  private final List<TenderMovement> cardReversals;
  private final List<TenderMovement> pointRedemptionReversals;
  private final TenderMovement storedValueReversal;
  private final List<TenderAmount> reversedAmountByTender;
  private final String poiTransactionId;
  private final Instant poiTransactionTimestamp;
  private final String serviceId;
  private final Receipt customerReceipt;
  private final Receipt merchantReceipt;
  private final int pointsReversed;
  private final int remainingPointBalance;
  private final BigDecimal remainingRefundableAmount;
  private final Integer pointsRestored;

  private VoidResult(Builder builder) {
    this.success = builder.success;
    this.reversedAmount = builder.reversedAmount;
    this.cardReversals = Collections.unmodifiableList(new ArrayList<>(builder.cardReversals));
    this.pointRedemptionReversals =
        Collections.unmodifiableList(new ArrayList<>(builder.pointRedemptionReversals));
    this.storedValueReversal = builder.storedValueReversal;
    this.reversedAmountByTender =
        Collections.unmodifiableList(new ArrayList<>(builder.reversedAmountByTender));
    this.poiTransactionId = builder.poiTransactionId;
    this.poiTransactionTimestamp = builder.poiTransactionTimestamp;
    this.serviceId = builder.serviceId;
    this.customerReceipt = builder.customerReceipt;
    this.merchantReceipt = builder.merchantReceipt;
    this.pointsReversed = builder.pointsReversed;
    this.remainingPointBalance = builder.remainingPointBalance;
    this.remainingRefundableAmount = builder.remainingRefundableAmount;
    this.pointsRestored = builder.pointsRestored;
  }

  public static Builder builder() {
    return new Builder();
  }

  public boolean isSuccess() {
    return success;
  }

  /**
   * Amount reversed by this call's money tender legs, point redemptions included: the sum of {@link
   * #getReversedAmountByTender()}. A leg the terminal did not echo an amount for counts the
   * original payment's recorded amount when known; otherwise the total is {@code null} rather than
   * understated. A void with no tender leg reports the money value of the rebate reversal, else of
   * the stored value loads it reversed.
   */
  public BigDecimal getReversedAmount() {
    return reversedAmount;
  }

  /**
   * Terminal reference of the first reversal this call sent (the newest card payment when there are
   * several), for later status checks; see {@link #getCardReversals()} for every card payment's
   * reference and receipts.
   */
  public String getPoiTransactionId() {
    return poiTransactionId;
  }

  public Instant getPoiTransactionTimestamp() {
    return poiTransactionTimestamp;
  }

  /**
   * The Nexo {@code ServiceID} of the request whose terminal reference {@link
   * #getPoiTransactionId()} reports; {@code null} when that is absent.
   */
  public String getServiceId() {
    return serviceId;
  }

  /**
   * Receipt of the first leg this call sent; see {@link #getCardReversals()} for every card
   * payment's.
   */
  public Receipt getCustomerReceipt() {
    return customerReceipt;
  }

  /**
   * Receipt of the first leg this call sent; see {@link #getCardReversals()} for every card
   * payment's.
   */
  public Receipt getMerchantReceipt() {
    return merchantReceipt;
  }

  /**
   * Every card payment this call reversed, in the order the requests were sent (newest card payment
   * first), each with the terminal's own reference and receipts. Empty when no card payment was
   * reversed by this call. Every entry's {@link TenderMovement#getTenderType()} is {@code CARD}.
   * The stored value leg is {@link #getStoredValueReversal()}, and the point redemptions are {@link
   * #getPointRedemptionReversals()}.
   */
  public List<TenderMovement> getCardReversals() {
    return cardReversals;
  }

  /**
   * Every point redemption this call reversed, in the order the requests were sent: the points the
   * terminal took as payments of their own, then the explicit loyalty redemption. Each has the
   * terminal's own reference; the loyalty one's amount is what the terminal reported returning,
   * else the sale's recorded amount, else {@code null}. Empty when none was. Every entry's {@link
   * TenderMovement#getTenderType()} is {@code POINT_REDEMPTION}.
   */
  public List<TenderMovement> getPointRedemptionReversals() {
    return pointRedemptionReversals;
  }

  /**
   * The stored value (gift card) payment this call reversed, with the terminal's own reference and
   * receipts for it; {@code null} when this call reversed none. A sale has at most one.
   */
  public TenderMovement getStoredValueReversal() {
    return storedValueReversal;
  }

  /**
   * The amount each money tender leg of this call returned, in the order the legs were sent: one
   * entry per card payment, one per point redemption (the explicit loyalty redemption included) and
   * one for a stored value payment. A card payment the terminal spent points inside has two entries
   * with its reference, its card part under {@code CARD} and its points part under {@code
   * POINT_REDEMPTION}. Rebate and award reversals are not tenders and are not listed. When there is
   * any entry, the entries sum to {@link #getReversedAmount()}; when a leg's amount is unknown,
   * that entry's amount and {@link #getReversedAmount()} are both {@code null}.
   */
  public List<TenderAmount> getReversedAmountByTender() {
    return reversedAmountByTender;
  }

  /**
   * Loyalty points reversed alongside the void; best-effort. For a refund of a loyalty point
   * redemption, the points it restored to the member ({@code pointsRestored}), else the points of a
   * {@code Point}-unit amount it reported, else 0.
   */
  public int getPointsReversed() {
    return pointsReversed;
  }

  /** Member's balance after the reversal; {@code 0} when not reported. */
  public int getRemainingPointBalance() {
    return remainingPointBalance;
  }

  /**
   * After a refund of a loyalty point redemption, what is still refundable on it, as the terminal
   * reported it ({@code remainingRefundableAmount}): zero when the redemption is now fully
   * refunded. {@code null} when the terminal did not report it, and for any other void or refund. A
   * void reports it per redemption, in {@link #getPointRedemptionReversals()}.
   */
  public BigDecimal getRemainingRefundableAmount() {
    return remainingRefundableAmount;
  }

  /**
   * After a refund of a loyalty point redemption, the points it restored to the member, as the
   * terminal reported them ({@code pointsRestored}). Points that expired since the redemption are
   * not restored and not counted. {@code null} when the terminal did not report them, and for any
   * other void or refund. A void reports them per redemption, in {@link
   * #getPointRedemptionReversals()}.
   */
  public Integer getPointsRestored() {
    return pointsRestored;
  }

  /** Builder for {@link VoidResult}. Intended for SDK use. */
  public static final class Builder {

    private boolean success;
    private BigDecimal reversedAmount;
    private List<TenderMovement> cardReversals = new ArrayList<>();
    private List<TenderMovement> pointRedemptionReversals = new ArrayList<>();
    private TenderMovement storedValueReversal;
    private List<TenderAmount> reversedAmountByTender = new ArrayList<>();
    private String poiTransactionId;
    private Instant poiTransactionTimestamp;
    private String serviceId;
    private Receipt customerReceipt;
    private Receipt merchantReceipt;
    private int pointsReversed;
    private int remainingPointBalance;
    private BigDecimal remainingRefundableAmount;
    private Integer pointsRestored;

    private Builder() {}

    public Builder cardReversals(List<TenderMovement> cardReversals) {
      this.cardReversals =
          cardReversals == null ? new ArrayList<>() : new ArrayList<>(cardReversals);
      return this;
    }

    public Builder pointRedemptionReversals(List<TenderMovement> pointRedemptionReversals) {
      this.pointRedemptionReversals =
          pointRedemptionReversals == null
              ? new ArrayList<>()
              : new ArrayList<>(pointRedemptionReversals);
      return this;
    }

    public Builder addPointRedemptionReversal(TenderMovement pointRedemptionReversal) {
      this.pointRedemptionReversals.add(
          Objects.requireNonNull(pointRedemptionReversal, "pointRedemptionReversal"));
      return this;
    }

    public Builder addCardReversal(TenderMovement cardReversal) {
      this.cardReversals.add(Objects.requireNonNull(cardReversal, "cardReversal"));
      return this;
    }

    public Builder storedValueReversal(TenderMovement storedValueReversal) {
      this.storedValueReversal = storedValueReversal;
      return this;
    }

    public Builder reversedAmountByTender(List<TenderAmount> reversedAmountByTender) {
      this.reversedAmountByTender =
          reversedAmountByTender == null
              ? new ArrayList<>()
              : new ArrayList<>(reversedAmountByTender);
      return this;
    }

    public Builder success(boolean success) {
      this.success = success;
      return this;
    }

    public Builder reversedAmount(BigDecimal reversedAmount) {
      this.reversedAmount = reversedAmount;
      return this;
    }

    public Builder poiTransactionId(String poiTransactionId) {
      this.poiTransactionId = poiTransactionId;
      return this;
    }

    public Builder poiTransactionTimestamp(Instant poiTransactionTimestamp) {
      this.poiTransactionTimestamp = poiTransactionTimestamp;
      return this;
    }

    public Builder serviceId(String serviceId) {
      this.serviceId = serviceId;
      return this;
    }

    public Builder customerReceipt(Receipt customerReceipt) {
      this.customerReceipt = customerReceipt;
      return this;
    }

    public Builder merchantReceipt(Receipt merchantReceipt) {
      this.merchantReceipt = merchantReceipt;
      return this;
    }

    public Builder pointsReversed(int pointsReversed) {
      this.pointsReversed = pointsReversed;
      return this;
    }

    public Builder remainingPointBalance(int remainingPointBalance) {
      this.remainingPointBalance = remainingPointBalance;
      return this;
    }

    public Builder remainingRefundableAmount(BigDecimal remainingRefundableAmount) {
      this.remainingRefundableAmount = remainingRefundableAmount;
      return this;
    }

    public Builder pointsRestored(Integer pointsRestored) {
      this.pointsRestored = pointsRestored;
      return this;
    }

    public VoidResult build() {
      return new VoidResult(this);
    }
  }
}
