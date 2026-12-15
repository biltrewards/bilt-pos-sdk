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

import com.bilt.pos.session.payment.CardPaymentResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

/** Persistable reference for voiding or refunding one card payment of an original sale. */
public final class CardPaymentRecord {

  private final String poiTransactionId;
  private final Instant poiTransactionTimestamp;
  private final BigDecimal amount;
  private final BigDecimal pointRedemptionAmount;

  private CardPaymentRecord(Builder builder) {
    this.poiTransactionId = Objects.requireNonNull(builder.poiTransactionId, "poiTransactionId");
    this.poiTransactionTimestamp = builder.poiTransactionTimestamp;
    this.amount = builder.amount;
    this.pointRedemptionAmount = builder.pointRedemptionAmount;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** The persistable reference of a card payment the terminal reported a POI reference for. */
  public static CardPaymentRecord from(CardPaymentResult payment) {
    Objects.requireNonNull(payment, "payment");
    return builder()
        .poiTransactionId(payment.getPoiTransactionId())
        .poiTransactionTimestamp(payment.getPoiTransactionTimestamp())
        .amount(payment.getAmount())
        .pointRedemptionAmount(
            payment.getPointRedemptionAmount().signum() > 0
                ? payment.getPointRedemptionAmount()
                : null)
        .build();
  }

  public String getPoiTransactionId() {
    return poiTransactionId;
  }

  public Instant getPoiTransactionTimestamp() {
    return poiTransactionTimestamp;
  }

  /**
   * Amount the payment authorized, or {@code null} when the record was built from a bare POI
   * reference (the single-card {@code OriginalSaleRecord.Builder.cardPoiTransactionId} path).
   */
  public BigDecimal getAmount() {
    return amount;
  }

  /**
   * The part of {@link #getAmount()} paid with points ({@link
   * CardPaymentResult#getPointRedemptionAmount()}), or {@code null} when the card paid it all or it
   * was not recorded. A void or full refund reports this part under the point redemption tender. It
   * is part of the card payment, not a redemption of its own: refund it with {@link
   * RefundAllocation#card(java.math.BigDecimal, OriginalSaleRecord)}.
   */
  public BigDecimal getPointRedemptionAmount() {
    return pointRedemptionAmount;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof CardPaymentRecord)) {
      return false;
    }
    CardPaymentRecord that = (CardPaymentRecord) other;
    return poiTransactionId.equals(that.poiTransactionId)
        && Objects.equals(poiTransactionTimestamp, that.poiTransactionTimestamp)
        && (amount == null
            ? that.amount == null
            : that.amount != null && amount.compareTo(that.amount) == 0)
        && (pointRedemptionAmount == null
            ? that.pointRedemptionAmount == null
            : that.pointRedemptionAmount != null
                && pointRedemptionAmount.compareTo(that.pointRedemptionAmount) == 0);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        poiTransactionId,
        poiTransactionTimestamp,
        amount == null ? null : amount.stripTrailingZeros(),
        pointRedemptionAmount == null ? null : pointRedemptionAmount.stripTrailingZeros());
  }

  public static final class Builder {
    private String poiTransactionId;
    private Instant poiTransactionTimestamp;
    private BigDecimal amount;
    private BigDecimal pointRedemptionAmount;

    private Builder() {}

    public Builder poiTransactionId(String poiTransactionId) {
      this.poiTransactionId = poiTransactionId;
      return this;
    }

    public Builder poiTransactionTimestamp(Instant poiTransactionTimestamp) {
      this.poiTransactionTimestamp = poiTransactionTimestamp;
      return this;
    }

    public Builder amount(BigDecimal amount) {
      this.amount = amount;
      return this;
    }

    public Builder pointRedemptionAmount(BigDecimal pointRedemptionAmount) {
      this.pointRedemptionAmount = pointRedemptionAmount;
      return this;
    }

    public CardPaymentRecord build() {
      return new CardPaymentRecord(this);
    }
  }
}
