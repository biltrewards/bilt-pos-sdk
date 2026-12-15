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
import java.util.Objects;

/**
 * One tender leg a void reversed or a refund returned — a card payment, a point redemption or a
 * stored value payment — with the terminal's own reference and receipts for it. A sale with several
 * card payments gets one per card payment, so the register can print and store every receipt.
 *
 * <p>When the terminal spent points inside a card payment, its card leg's {@link #getAmount()} is
 * everything the reversal or refund returned and {@link #getPointRedemptionAmount()} is the part
 * that went back as points.
 */
public final class TenderMovement {

  private final TenderType tenderType;
  private final String originalPoiTransactionId;
  private final BigDecimal amount;
  private final String poiTransactionId;
  private final Instant poiTransactionTimestamp;
  private final String approvalCode;
  private final String serviceId;
  private final Receipt customerReceipt;
  private final Receipt merchantReceipt;
  private final BigDecimal pointRedemptionAmount;
  private final Integer pointsRestored;
  private final BigDecimal remainingRefundableAmount;

  private TenderMovement(Builder builder) {
    this.tenderType = Objects.requireNonNull(builder.tenderType, "tenderType");
    this.originalPoiTransactionId = builder.originalPoiTransactionId;
    this.amount = builder.amount;
    this.poiTransactionId = builder.poiTransactionId;
    this.poiTransactionTimestamp = builder.poiTransactionTimestamp;
    this.approvalCode = builder.approvalCode;
    this.serviceId = builder.serviceId;
    this.customerReceipt = builder.customerReceipt;
    this.merchantReceipt = builder.merchantReceipt;
    this.pointRedemptionAmount = builder.pointRedemptionAmount;
    this.pointsRestored = builder.pointsRestored;
    this.remainingRefundableAmount = builder.remainingRefundableAmount;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** The tender this leg returned money to: {@code CARD} or {@code STORED_VALUE}. */
  public TenderType getTenderType() {
    return tenderType;
  }

  /** The payment's POI transaction this reversed or refunded; {@code null} when unlinked. */
  public String getOriginalPoiTransactionId() {
    return originalPoiTransactionId;
  }

  /**
   * Amount returned to the tender; {@code null} when the terminal did not report it and the SDK had
   * no amount for the original payment.
   */
  public BigDecimal getAmount() {
    return amount;
  }

  /** Terminal reference of the reversal or refund itself. */
  public String getPoiTransactionId() {
    return poiTransactionId;
  }

  public Instant getPoiTransactionTimestamp() {
    return poiTransactionTimestamp;
  }

  /** Approval code of a refund; {@code null} for a reversal or when not reported. */
  public String getApprovalCode() {
    return approvalCode;
  }

  /** The Nexo {@code ServiceID} the reversal or refund request was sent with. */
  public String getServiceId() {
    return serviceId;
  }

  public Receipt getCustomerReceipt() {
    return customerReceipt;
  }

  public Receipt getMerchantReceipt() {
    return merchantReceipt;
  }

  /**
   * The part of {@link #getAmount()} that went back as points: on a card leg, the points part of a
   * card payment the terminal spent points inside; on a {@link TenderType#POINT_REDEMPTION} leg,
   * the whole amount. Zero when none did, as for every stored value leg and every card payment the
   * card paid in full. {@code null} only when it is not known: a refund of part of a card payment
   * with points in it, when the terminal did not report how much went back as points, or a linked
   * refund allocation, which does not carry the original payment's split.
   */
  public BigDecimal getPointRedemptionAmount() {
    return pointRedemptionAmount;
  }

  /**
   * The points a loyalty point redemption's refund restored to the member ({@code pointsRestored}),
   * as the terminal reported them. Points that expired since the redemption are not restored and
   * not counted. {@code null} when the terminal did not report them, and on every other leg.
   */
  public Integer getPointsRestored() {
    return pointsRestored;
  }

  /**
   * What is still refundable on a loyalty point redemption after this leg returned part or all of
   * it ({@code remainingRefundableAmount}), as the terminal reported it: zero when the redemption
   * is now fully refunded. {@code null} when the terminal did not report it, and on every other
   * leg.
   */
  public BigDecimal getRemainingRefundableAmount() {
    return remainingRefundableAmount;
  }

  /** Builder for {@link TenderMovement}. Intended for SDK use. */
  public static final class Builder {

    private TenderType tenderType;
    private String originalPoiTransactionId;
    private BigDecimal amount;
    private String poiTransactionId;
    private Instant poiTransactionTimestamp;
    private String approvalCode;
    private String serviceId;
    private Receipt customerReceipt;
    private Receipt merchantReceipt;
    private BigDecimal pointRedemptionAmount;
    private Integer pointsRestored;
    private BigDecimal remainingRefundableAmount;

    private Builder() {}

    public Builder tenderType(TenderType tenderType) {
      this.tenderType = tenderType;
      return this;
    }

    public Builder originalPoiTransactionId(String originalPoiTransactionId) {
      this.originalPoiTransactionId = originalPoiTransactionId;
      return this;
    }

    public Builder amount(BigDecimal amount) {
      this.amount = amount;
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

    public Builder approvalCode(String approvalCode) {
      this.approvalCode = approvalCode;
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

    public Builder pointRedemptionAmount(BigDecimal pointRedemptionAmount) {
      this.pointRedemptionAmount = pointRedemptionAmount;
      return this;
    }

    public Builder pointsRestored(Integer pointsRestored) {
      this.pointsRestored = pointsRestored;
      return this;
    }

    public Builder remainingRefundableAmount(BigDecimal remainingRefundableAmount) {
      this.remainingRefundableAmount = remainingRefundableAmount;
      return this;
    }

    public TenderMovement build() {
      return new TenderMovement(this);
    }
  }
}
