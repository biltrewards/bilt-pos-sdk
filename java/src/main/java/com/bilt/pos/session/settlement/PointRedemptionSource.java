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

/** How a point redemption was made, which decides the terminal request that returns it. */
public enum PointRedemptionSource {

  /**
   * The settlement's own loyalty redemption (explicit loyalty, Nexo {@code LoyaltyRequest} {@code
   * Redemption}). A void reverses it whole, and a refund asks for an amount, both with a {@code
   * LoyaltyRequest} {@code RedemptionRefund}; whether part of it can be returned is the terminal's
   * to decide.
   */
  LOYALTY,

  /**
   * Points the terminal spent as a payment of their own (implicit loyalty with multi-tender on: a
   * {@code Partial} Payment response whose {@code pointRedemptionAmount} is all of its authorized
   * amount). It is reversed with a {@code ReversalRequest} and refunded for an amount with a {@code
   * PaymentRequest(Refund)}, by the payment's POI reference.
   */
  PAYMENT
}
