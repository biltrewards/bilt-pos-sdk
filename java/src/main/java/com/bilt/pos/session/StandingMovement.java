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
 * A movement that a stopped reversal was meant to move back and that still stands: the leg a void
 * has not reversed yet, the card payment a full refund has not refunded yet, or a charge whose
 * rollback failed after a settlement aborted. The counterpart of {@link ReversedMovement}, which
 * lists what already moved back.
 *
 * <p>It carries what the register needs to finish the reversal later, in this session or another
 * one: the step and POI reference go into an {@code OriginalSaleRecord} for {@code
 * voidTransaction(originalSale)}, and a card payment's amount and reference into {@code
 * RefundAllocation.card(amount, poiTransactionId, timestamp)}.
 */
public final class StandingMovement {

  private final ReversalStep step;
  private final String poiTransactionId;
  private final Instant poiTransactionTimestamp;
  private final BigDecimal amount;
  private final TenderType tender;

  /**
   * @param step the kind of movement that stands
   * @param poiTransactionId the movement's POI transaction ID, or {@code null} when the terminal
   *     reported none
   * @param poiTransactionTimestamp the movement's POI transaction timestamp, or {@code null}
   * @param amount what the movement moved, or {@code null} when unknown
   * @param tender the tender a money movement returns to; {@code null} for loyalty movements and
   *     stored value load reversals
   */
  public StandingMovement(
      ReversalStep step,
      String poiTransactionId,
      Instant poiTransactionTimestamp,
      BigDecimal amount,
      TenderType tender) {
    this.step = Objects.requireNonNull(step, "step");
    this.poiTransactionId = poiTransactionId;
    this.poiTransactionTimestamp = poiTransactionTimestamp;
    this.amount = amount;
    this.tender = tender;
  }

  /** The kind of movement that still stands. */
  public ReversalStep getStep() {
    return step;
  }

  /** The movement's POI transaction ID, or {@code null} when the terminal reported none. */
  public String getPoiTransactionId() {
    return poiTransactionId;
  }

  /** The movement's POI transaction timestamp, or {@code null} when unknown. */
  public Instant getPoiTransactionTimestamp() {
    return poiTransactionTimestamp;
  }

  /** What the movement moved, or {@code null} when unknown (loyalty movements carry none). */
  public BigDecimal getAmount() {
    return amount;
  }

  /**
   * The tender a money movement returns to, or {@code null} for loyalty movements and stored value
   * load reversals.
   */
  public TenderType getTender() {
    return tender;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof StandingMovement)) {
      return false;
    }
    StandingMovement that = (StandingMovement) other;
    return step == that.step
        && Objects.equals(poiTransactionId, that.poiTransactionId)
        && Objects.equals(poiTransactionTimestamp, that.poiTransactionTimestamp)
        && (amount == null
            ? that.amount == null
            : that.amount != null && amount.compareTo(that.amount) == 0)
        && tender == that.tender;
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        step,
        poiTransactionId,
        poiTransactionTimestamp,
        amount == null ? null : amount.stripTrailingZeros(),
        tender);
  }

  @Override
  public String toString() {
    return "StandingMovement["
        + step
        + ": "
        + poiTransactionId
        + (amount == null ? "" : ", " + amount)
        + (tender == null ? "" : ", " + tender)
        + ']';
  }
}
