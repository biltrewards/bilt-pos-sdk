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

import com.bilt.pos.session.storedvalue.StoredValueCard;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Register-selected refund/restoration movement for a settlement with returns.
 *
 * <p>The SDK does not infer tender allocation policy. For a mixed card/gift card/points/cash sale,
 * the register supplies one allocation per movement it wants recorded or executed, including split
 * refunds for a single return item.
 */
public final class RefundAllocation {

  private final RefundAllocationType type;
  private final BigDecimal amount;
  private final String originalPoiTransactionId;
  private final Instant originalPoiTransactionTimestamp;
  private final StoredValueCard storedValueCard;
  private final String memberId;
  private final PointRedemptionSource pointRedemptionSource;
  private final BigDecimal pointRedemptionAmount;

  private RefundAllocation(Builder builder) {
    this.type = Objects.requireNonNull(builder.type, "type");
    this.amount = builder.amount == null ? BigDecimal.ZERO : builder.amount;
    this.originalPoiTransactionId = builder.originalPoiTransactionId;
    this.originalPoiTransactionTimestamp = builder.originalPoiTransactionTimestamp;
    this.storedValueCard = builder.storedValueCard;
    this.memberId = builder.memberId;
    // an allocation built without a source is the explicit loyalty redemption it always was
    this.pointRedemptionSource =
        type != RefundAllocationType.POINT_REDEMPTION
            ? null
            : builder.pointRedemptionSource == null
                ? PointRedemptionSource.LOYALTY
                : builder.pointRedemptionSource;
    this.pointRedemptionAmount =
        type == RefundAllocationType.POINT_REDEMPTION ? builder.pointRedemptionAmount : null;
    validate();
  }

  /**
   * Linked card refund. Requires an original POI transaction ID; use {@link
   * #cardUnlinked(BigDecimal)} when the refund should be issued against a card presented at the
   * terminal.
   */
  public static RefundAllocation card(
      BigDecimal amount, String originalPoiTransactionId, Instant originalPoiTransactionTimestamp) {
    return builder()
        .type(RefundAllocationType.CARD)
        .amount(amount)
        .originalPoiTransactionId(
            Objects.requireNonNull(originalPoiTransactionId, "originalPoiTransactionId"))
        .originalPoiTransactionTimestamp(originalPoiTransactionTimestamp)
        .build();
  }

  /**
   * Linked card refund against a persisted original sale record. The record must contain exactly
   * one card payment (its point redemptions are not card payments, so they do not count, and a sale
   * paid only with points has no card leg: use {@link #pointRedemption(BigDecimal,
   * OriginalSaleRecord)}): with several, the refund cannot tell which one to return to, so pick one
   * of {@link OriginalSaleRecord#getCardPayments()} and use {@link #card(BigDecimal, String,
   * Instant)}, one allocation per card payment. Use {@link #cardUnlinked(BigDecimal)} when the
   * refund should be issued against a card presented at the terminal.
   *
   * @throws IllegalArgumentException if the record holds more than one card payment
   */
  public static RefundAllocation card(BigDecimal amount, OriginalSaleRecord originalSale) {
    Objects.requireNonNull(originalSale, "originalSale");
    int cardPayments = originalSale.getCardPayments().size();
    if (cardPayments > 1) {
      throw new IllegalArgumentException(
          "originalSale has "
              + cardPayments
              + " card payments; refund each with RefundAllocation.card(amount, "
              + "poiTransactionId, timestamp) from originalSale.getCardPayments()");
    }
    return card(
        amount,
        Objects.requireNonNull(
            originalSale.getCardPoiTransactionId(),
            "originalSale has no card leg; use cardUnlinked() " + "for an unlinked refund"),
        originalSale.getCardPoiTransactionTimestamp());
  }

  /** Unlinked card refund. */
  public static RefundAllocation cardUnlinked(BigDecimal amount) {
    return builder().type(RefundAllocationType.CARD).amount(amount).build();
  }

  /** Linked stored value refund using a Nexo PaymentRequest(Refund). */
  public static RefundAllocation storedValue(
      BigDecimal amount, String originalPoiTransactionId, Instant originalPoiTransactionTimestamp) {
    return builder()
        .type(RefundAllocationType.STORED_VALUE)
        .amount(amount)
        .originalPoiTransactionId(originalPoiTransactionId)
        .originalPoiTransactionTimestamp(originalPoiTransactionTimestamp)
        .build();
  }

  /** Linked stored value refund against a persisted original sale record. */
  public static RefundAllocation storedValue(BigDecimal amount, OriginalSaleRecord originalSale) {
    Objects.requireNonNull(originalSale, "originalSale");
    return storedValue(
        amount,
        originalSale.getStoredValuePoiTransactionId(),
        originalSale.getStoredValuePoiTransactionTimestamp());
  }

  /** Store-credit refund/restoration as a load onto the supplied stored value card. */
  public static RefundAllocation storeCredit(StoredValueCard card, BigDecimal amount) {
    return builder()
        .type(RefundAllocationType.STORE_CREDIT)
        .storedValueCard(card)
        .amount(amount)
        .build();
  }

  /**
   * Register-managed refund/restoration outside the terminal, such as cash paid from the drawer.
   * Counts toward the return allocation total but sends no Nexo movement.
   */
  public static RefundAllocation external(BigDecimal amount) {
    return builder().type(RefundAllocationType.EXTERNAL).amount(amount).build();
  }

  /**
   * Refund of a point redemption of the original sale, the main entry point for both kinds: the
   * record says how the sale took the points, and so which terminal request returns them.
   *
   * <ul>
   *   <li>{@link PointRedemptionSource#LOYALTY}: a {@code LoyaltyRequest} {@code RedemptionRefund}
   *       for the record's member, asking for {@code amount} ({@code TotalAmount}).
   *   <li>{@link PointRedemptionSource#PAYMENT}: a {@code PaymentRequest(Refund)} of {@code amount}
   *       by the payment's POI reference.
   * </ul>
   *
   * The terminal decides whether it can return part of a redemption: it may refuse, which fails the
   * allocation with nothing counted. When it answers for another amount than {@code amount} (a
   * terminal that reverses the whole redemption, or returns all the points left), the points have
   * moved: the settlement fails with {@code INVALID_STATE}, with the refund committed for what the
   * terminal reported. Either way the settlement reports it as a point redemption refund ({@code
   * SettlementResult.getPointRedemptionRefundedAmount()}), not as card money.
   */
  public static RefundAllocation pointRedemption(
      BigDecimal amount, PointRedemptionRecord redemption) {
    Objects.requireNonNull(redemption, "redemption");
    return builder()
        .type(RefundAllocationType.POINT_REDEMPTION)
        .pointRedemptionSource(redemption.getSource())
        .pointRedemptionAmount(redemption.getAmount())
        .amount(amount)
        .originalPoiTransactionId(redemption.getPoiTransactionId())
        .originalPoiTransactionTimestamp(redemption.getPoiTransactionTimestamp())
        .memberId(redemption.getMemberId())
        .build();
  }

  /**
   * {@link #pointRedemption(BigDecimal, PointRedemptionRecord)} against a persisted original sale
   * record, which must hold exactly one point redemption of either kind ({@link
   * OriginalSaleRecord#getPointRedemptions()}); with several, pick one and use the per-record
   * overload. Points the terminal spent inside a card payment are not a redemption of their own:
   * refund that card payment with {@link #card(BigDecimal, OriginalSaleRecord)}, which reports the
   * points part the terminal returns.
   *
   * @throws IllegalArgumentException if the record holds no point redemption or several
   */
  public static RefundAllocation pointRedemption(
      BigDecimal amount, OriginalSaleRecord originalSale) {
    Objects.requireNonNull(originalSale, "originalSale");
    List<PointRedemptionRecord> redemptions = originalSale.getPointRedemptions();
    if (redemptions.size() == 1) {
      return pointRedemption(amount, redemptions.get(0));
    }
    if (redemptions.isEmpty()) {
      boolean insideCard =
          originalSale.getCardPayments().stream()
              .anyMatch(
                  card ->
                      card.getPointRedemptionAmount() != null
                          && card.getPointRedemptionAmount().signum() > 0);
      throw new IllegalArgumentException(
          insideCard
              ? "originalSale's points were spent inside a card payment, not as a redemption of"
                  + " their own; refund that card payment with RefundAllocation.card(amount,"
                  + " originalSale), which reports the points part the terminal returns"
              : "originalSale has no point redemption");
    }
    throw new IllegalArgumentException(
        "originalSale has "
            + redemptions.size()
            + " point redemptions; refund each with RefundAllocation.pointRedemption(amount,"
            + " redemption) from originalSale.getPointRedemptions()");
  }

  /**
   * Refund of an explicit loyalty redemption by its POI reference, as {@link
   * #pointRedemption(BigDecimal, PointRedemptionRecord)} does for a {@link
   * PointRedemptionRecord#loyalty} record of unknown amount.
   */
  public static RefundAllocation pointRedemption(
      BigDecimal amount,
      String originalPoiTransactionId,
      Instant originalPoiTransactionTimestamp,
      String memberId) {
    return builder()
        .type(RefundAllocationType.POINT_REDEMPTION)
        .pointRedemptionSource(PointRedemptionSource.LOYALTY)
        .amount(amount)
        .originalPoiTransactionId(originalPoiTransactionId)
        .originalPoiTransactionTimestamp(originalPoiTransactionTimestamp)
        .memberId(memberId)
        .build();
  }

  /** Refund a prior rebate/coupon redemption by original POI transaction reference. */
  public static RefundAllocation rebate(
      BigDecimal amount,
      String originalPoiTransactionId,
      Instant originalPoiTransactionTimestamp,
      String memberId) {
    return builder()
        .type(RefundAllocationType.REBATE)
        .amount(amount)
        .originalPoiTransactionId(originalPoiTransactionId)
        .originalPoiTransactionTimestamp(originalPoiTransactionTimestamp)
        .memberId(memberId)
        .build();
  }

  /** Refund a prior rebate/coupon redemption from a persisted original sale record. */
  public static RefundAllocation rebate(BigDecimal amount, OriginalSaleRecord originalSale) {
    Objects.requireNonNull(originalSale, "originalSale");
    return rebate(
        amount,
        originalSale.getRebatePoiTransactionId(),
        originalSale.getRebatePoiTransactionTimestamp(),
        originalSale.getMemberId());
  }

  /** Reverse a prior loyalty award by original POI transaction reference. */
  public static RefundAllocation award(
      String originalPoiTransactionId, Instant originalPoiTransactionTimestamp, String memberId) {
    return builder()
        .type(RefundAllocationType.AWARD)
        .amount(BigDecimal.ZERO)
        .originalPoiTransactionId(originalPoiTransactionId)
        .originalPoiTransactionTimestamp(originalPoiTransactionTimestamp)
        .memberId(memberId)
        .build();
  }

  /** Reverse a prior loyalty award from a persisted original sale record. */
  public static RefundAllocation award(OriginalSaleRecord originalSale) {
    Objects.requireNonNull(originalSale, "originalSale");
    return award(
        originalSale.getAwardPoiTransactionId(),
        originalSale.getAwardPoiTransactionTimestamp(),
        originalSale.getMemberId());
  }

  public static Builder builder() {
    return new Builder();
  }

  public RefundAllocationType getType() {
    return type;
  }

  /** Every refund allocation resolves the basket's aggregate return target. */
  public SettlementTarget getTarget() {
    return SettlementTarget.refunds();
  }

  /**
   * Monetary value this movement contributes to the merchandise return allocation. Award reversals
   * are bookkeeping and use zero.
   */
  public BigDecimal getAmount() {
    return amount;
  }

  public String getOriginalPoiTransactionId() {
    return originalPoiTransactionId;
  }

  public Instant getOriginalPoiTransactionTimestamp() {
    return originalPoiTransactionTimestamp;
  }

  public StoredValueCard getStoredValueCard() {
    return storedValueCard;
  }

  public String getMemberId() {
    return memberId;
  }

  /**
   * How the sale took the points a {@link RefundAllocationType#POINT_REDEMPTION} allocation
   * returns, which decides the terminal request; {@code null} for every other type.
   */
  public PointRedemptionSource getPointRedemptionSource() {
    return pointRedemptionSource;
  }

  /**
   * The whole amount of the point redemption this allocation returns, when its record knew it;
   * {@code null} otherwise and for every other type.
   */
  public BigDecimal getPointRedemptionAmount() {
    return pointRedemptionAmount;
  }

  /** Whether this allocation counts toward the monetary value of return items. */
  public boolean countsTowardRefundTotal() {
    return type != RefundAllocationType.AWARD;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof RefundAllocation)) {
      return false;
    }
    RefundAllocation that = (RefundAllocation) other;
    return type == that.type
        && amount.compareTo(that.amount) == 0
        && Objects.equals(originalPoiTransactionId, that.originalPoiTransactionId)
        && Objects.equals(originalPoiTransactionTimestamp, that.originalPoiTransactionTimestamp)
        && Objects.equals(storedValueCard, that.storedValueCard)
        && Objects.equals(memberId, that.memberId)
        && pointRedemptionSource == that.pointRedemptionSource
        && (pointRedemptionAmount == null
            ? that.pointRedemptionAmount == null
            : that.pointRedemptionAmount != null
                && pointRedemptionAmount.compareTo(that.pointRedemptionAmount) == 0);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        type,
        normalizedAmount(amount),
        originalPoiTransactionId,
        originalPoiTransactionTimestamp,
        storedValueCard,
        memberId,
        pointRedemptionSource,
        pointRedemptionAmount == null ? null : normalizedAmount(pointRedemptionAmount));
  }

  private static BigDecimal normalizedAmount(BigDecimal value) {
    return value.stripTrailingZeros();
  }

  private void validate() {
    if (amount.signum() < 0 || (countsTowardRefundTotal() && amount.signum() == 0)) {
      throw new IllegalArgumentException(type + " refund allocation amount must be positive");
    }
    if (type == RefundAllocationType.STORED_VALUE
        || type == RefundAllocationType.POINT_REDEMPTION) {
      Objects.requireNonNull(originalPoiTransactionId, "originalPoiTransactionId");
    }
    if (type == RefundAllocationType.STORE_CREDIT) {
      Objects.requireNonNull(storedValueCard, "storedValueCard");
    }
    // a payment's points are refunded by the payment's reference alone; loyalty refunds need the
    // member
    if ((type == RefundAllocationType.POINT_REDEMPTION
            && pointRedemptionSource == PointRedemptionSource.LOYALTY)
        || type == RefundAllocationType.REBATE
        || type == RefundAllocationType.AWARD) {
      Objects.requireNonNull(originalPoiTransactionId, "originalPoiTransactionId");
      Objects.requireNonNull(memberId, "memberId");
    }
  }

  /** Builder for {@link RefundAllocation}. */
  public static final class Builder {

    private RefundAllocationType type;
    private BigDecimal amount;
    private String originalPoiTransactionId;
    private Instant originalPoiTransactionTimestamp;
    private StoredValueCard storedValueCard;
    private String memberId;
    private PointRedemptionSource pointRedemptionSource;
    private BigDecimal pointRedemptionAmount;

    private Builder() {}

    public Builder type(RefundAllocationType type) {
      this.type = type;
      return this;
    }

    public Builder amount(BigDecimal amount) {
      this.amount = amount;
      return this;
    }

    public Builder originalPoiTransactionId(String originalPoiTransactionId) {
      this.originalPoiTransactionId = originalPoiTransactionId;
      return this;
    }

    public Builder originalPoiTransactionTimestamp(Instant originalPoiTransactionTimestamp) {
      this.originalPoiTransactionTimestamp = originalPoiTransactionTimestamp;
      return this;
    }

    public Builder storedValueCard(StoredValueCard storedValueCard) {
      this.storedValueCard = storedValueCard;
      return this;
    }

    public Builder memberId(String memberId) {
      this.memberId = memberId;
      return this;
    }

    /**
     * How the sale took the points of a {@link RefundAllocationType#POINT_REDEMPTION} allocation;
     * {@link PointRedemptionSource#LOYALTY} when not set.
     */
    public Builder pointRedemptionSource(PointRedemptionSource pointRedemptionSource) {
      this.pointRedemptionSource = pointRedemptionSource;
      return this;
    }

    /** The whole amount of the point redemption, when known. */
    public Builder pointRedemptionAmount(BigDecimal pointRedemptionAmount) {
      this.pointRedemptionAmount = pointRedemptionAmount;
      return this;
    }

    public RefundAllocation build() {
      return new RefundAllocation(this);
    }
  }
}
