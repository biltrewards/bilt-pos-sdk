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
 * One point redemption a settlement made: points the member redeemed for money, whichever way the
 * sale took them ({@link #getSource()}). An explicit loyalty redemption ({@link
 * PointRedemptionSource#LOYALTY}) reduces the basket before the payments; points the terminal spent
 * as a payment of their own ({@link PointRedemptionSource#PAYMENT}, implicit loyalty) pay part of
 * it. Either way it is not a card payment, and {@code SettlementResult.getCardPayments()} leaves it
 * out. Points the terminal spent inside a card payment are that card payment's {@code
 * getPointRedemptionAmount()}, not a redemption of their own.
 *
 * <p>{@link PointRedemptionRecord#from(PointRedemption, String)} makes its persistable reference.
 */
public final class PointRedemption {

  private final PointRedemptionSource source;
  private final BigDecimal amount;
  private final Integer points;
  private final String poiTransactionId;
  private final Instant poiTransactionTimestamp;

  private PointRedemption(Builder builder) {
    this.source = Objects.requireNonNull(builder.source, "source");
    this.amount = Objects.requireNonNull(builder.amount, "amount");
    this.points = builder.points;
    this.poiTransactionId = builder.poiTransactionId;
    this.poiTransactionTimestamp = builder.poiTransactionTimestamp;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Whether the loyalty step or a payment redeemed the points. */
  public PointRedemptionSource getSource() {
    return source;
  }

  /** The money value of the points redeemed, in the sale's currency. */
  public BigDecimal getAmount() {
    return amount;
  }

  /**
   * How many points were redeemed, or {@code null} when the terminal did not say: a payment reports
   * only their money value.
   */
  public Integer getPoints() {
    return points;
  }

  /** Terminal reference of the redemption, for void and refund, or {@code null} if not reported. */
  public String getPoiTransactionId() {
    return poiTransactionId;
  }

  public Instant getPoiTransactionTimestamp() {
    return poiTransactionTimestamp;
  }

  @Override
  public String toString() {
    return "PointRedemption(" + source + " " + amount + ", " + poiTransactionId + ")";
  }

  /** Builder for {@link PointRedemption}. Intended for SDK use. */
  public static final class Builder {

    private PointRedemptionSource source;
    private BigDecimal amount;
    private Integer points;
    private String poiTransactionId;
    private Instant poiTransactionTimestamp;

    private Builder() {}

    public Builder source(PointRedemptionSource source) {
      this.source = source;
      return this;
    }

    public Builder amount(BigDecimal amount) {
      this.amount = amount;
      return this;
    }

    public Builder points(Integer points) {
      this.points = points;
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

    public PointRedemption build() {
      return new PointRedemption(this);
    }
  }
}
