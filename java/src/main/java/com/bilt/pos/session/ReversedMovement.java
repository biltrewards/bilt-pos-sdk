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

import com.bilt.pos.session.settlement.PointRedemptionSource;
import java.util.Objects;

/**
 * A movement that completed before a whole-sale void, or a refund of several card payments,
 * stopped. For a refund, each entry is a card payment (step {@code CARD}) or a point redemption the
 * terminal took as a payment (step {@code REDEMPTION}, source {@code PAYMENT}) already refunded in
 * full.
 *
 * <p>Use the step and POI transaction ID to persist cross-session reversal progress. A later void
 * can omit these references from its {@code OriginalSaleRecord}, avoiding a second reversal of
 * money that has already moved.
 */
public final class ReversedMovement {

  private final ReversalStep step;
  private final String poiTransactionId;
  private final String serviceId;
  private final PointRedemptionSource pointRedemptionSource;

  public ReversedMovement(ReversalStep step, String poiTransactionId, String serviceId) {
    this(
        step,
        poiTransactionId,
        serviceId,
        step == ReversalStep.REDEMPTION ? PointRedemptionSource.LOYALTY : null);
  }

  /** A reversed movement of {@code step}, with a {@link ReversalStep#REDEMPTION}'s source. */
  public ReversedMovement(
      ReversalStep step,
      String poiTransactionId,
      String serviceId,
      PointRedemptionSource pointRedemptionSource) {
    this.pointRedemptionSource =
        step == ReversalStep.REDEMPTION
            ? Objects.requireNonNull(pointRedemptionSource, "pointRedemptionSource")
            : null;
    this.step = Objects.requireNonNull(step, "step");
    this.poiTransactionId = Objects.requireNonNull(poiTransactionId, "poiTransactionId");
    this.serviceId = Objects.requireNonNull(serviceId, "serviceId");
  }

  /** The kind of sale movement that was reversed. */
  public ReversalStep getStep() {
    return step;
  }

  /** The original movement's POI transaction ID. */
  public String getPoiTransactionId() {
    return poiTransactionId;
  }

  /**
   * The Nexo {@code ServiceID} of the reversal request that reversed the movement — the id the
   * {@link ReversalFlow#beforeStep} context reported for that attempt.
   */
  public String getServiceId() {
    return serviceId;
  }

  /**
   * How a reversed {@link ReversalStep#REDEMPTION} was made: {@code LOYALTY} for the explicit
   * redemption, {@code PAYMENT} for points the terminal spent as a payment. {@code null} for every
   * other step. Persist it with the step and POI reference to tell the two apart.
   */
  public PointRedemptionSource getPointRedemptionSource() {
    return pointRedemptionSource;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof ReversedMovement)) {
      return false;
    }
    ReversedMovement that = (ReversedMovement) other;
    return step == that.step
        && poiTransactionId.equals(that.poiTransactionId)
        && serviceId.equals(that.serviceId)
        && pointRedemptionSource == that.pointRedemptionSource;
  }

  @Override
  public int hashCode() {
    return Objects.hash(step, poiTransactionId, serviceId, pointRedemptionSource);
  }

  @Override
  public String toString() {
    return "ReversedMovement[" + step + ": " + poiTransactionId + ", " + serviceId + ']';
  }
}
