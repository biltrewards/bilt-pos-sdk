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

/**
 * One reversible leg of a sale, as reported to {@link ReversalFlow#onError} when a reversal step
 * fails. The step names the leg, not the wire verb — which operation was running is already known
 * from the flow the handler is registered on.
 *
 * <p>A void reverses the known legs in this order: {@link #STORED_VALUE_LOAD}, {@link #CARD}, the
 * point redemptions the terminal took inside payments ({@link #REDEMPTION}), {@link #STORED_VALUE},
 * the explicit redemption ({@link #REDEMPTION}), {@link #REBATE}, {@link #AWARD}. A refund flow has
 * at most three: {@link #CARD} (the tender refund), {@link #REDEMPTION} (point redemptions taken
 * inside payments) and {@link #AWARD}.
 */
public enum ReversalStep {

  /** A stored value activation or load fulfilled for a purchased basket line. */
  STORED_VALUE_LOAD,

  /**
   * The card payment leg. A void reverses it (Nexo {@code ReversalRequest} — full, pre-settlement);
   * a refund returns money against it (Nexo {@code PaymentRequest} of type {@code Refund} —
   * amount-based and repeatable, and the leg an unlinked refund's money goes back to).
   */
  CARD,

  /** The stored value (gift card) leg of a split tender (Nexo {@code ReversalRequest}). */
  STORED_VALUE,

  /**
   * A point redemption, of either kind ({@link ReversalContext#getPointRedemptionSource()} and
   * {@link ReversedMovement#getPointRedemptionSource()} tell them apart):
   *
   * <ul>
   *   <li>{@code LOYALTY}: the settlement's own loyalty redemption, reversed with a Nexo {@code
   *       LoyaltyRequest} {@code RedemptionRefund}. When a money leg anchors the void, a failed one
   *       is skipped by default: the terminal retries it through store-and-forward.
   *   <li>{@code PAYMENT}: points the terminal spent as a payment of their own (implicit loyalty),
   *       reversed with a Nexo {@code ReversalRequest} and refunded with a {@code
   *       PaymentRequest(Refund)} by the payment's POI reference. It is a money leg: a failed one
   *       aborts by default, and once reversed it blocks a refund until the void is finished.
   * </ul>
   */
  REDEMPTION,

  /** The committed rebate redemption (Nexo {@code LoyaltyRequest} {@code RebateRefund}). */
  REBATE,

  /** The loyalty award (Nexo {@code LoyaltyRequest} {@code AwardRefund}). */
  AWARD
}
