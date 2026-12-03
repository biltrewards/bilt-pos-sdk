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

/** Context handed to the {@link ReversalFlow#beforeStep} handler before each reversal leg. */
public final class ReversalContext {

  private final ReversalStep step;
  private final String serviceId;
  private final PointRedemptionSource pointRedemptionSource;

  public ReversalContext(ReversalStep step, String serviceId) {
    this(step, serviceId, step == ReversalStep.REDEMPTION ? PointRedemptionSource.LOYALTY : null);
  }

  /** The context of a leg of {@code step}, with a {@link ReversalStep#REDEMPTION}'s source. */
  public ReversalContext(
      ReversalStep step, String serviceId, PointRedemptionSource pointRedemptionSource) {
    this.step = Objects.requireNonNull(step, "step");
    this.serviceId = Objects.requireNonNull(serviceId, "serviceId");
    this.pointRedemptionSource =
        step == ReversalStep.REDEMPTION
            ? Objects.requireNonNull(pointRedemptionSource, "pointRedemptionSource")
            : null;
  }

  /** The leg about to be sent. */
  public ReversalStep getStep() {
    return step;
  }

  /**
   * The Nexo {@code ServiceID} this leg's terminal request will be sent with — minted for this
   * attempt before the handler runs, so the register can record it before anything is sent and
   * resolve the request with Transaction Status after a crash. Each retry of a leg mints a new id
   * and calls the handler again.
   */
  public String getServiceId() {
    return serviceId;
  }

  /**
   * How the {@link ReversalStep#REDEMPTION} about to be sent was made: {@code LOYALTY} for the
   * explicit redemption ({@code LoyaltyRequest} {@code RedemptionRefund}), {@code PAYMENT} for
   * points the terminal spent as a payment ({@code ReversalRequest} or {@code
   * PaymentRequest(Refund)}). {@code null} for every other step.
   */
  public PointRedemptionSource getPointRedemptionSource() {
    return pointRedemptionSource;
  }
}
