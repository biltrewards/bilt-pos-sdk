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

/** The money tender a reversal or refund returned funds to. Loyalty movements are not tenders. */
public enum TenderType {
  /** A card payment, reversed or refunded on the terminal. */
  CARD,
  /** A stored value (gift card) payment, reversed or refunded on the terminal. */
  STORED_VALUE,
  /**
   * Points the member redeemed for money, returned on the terminal: an explicit redemption (the
   * settlement's own loyalty {@code Redemption} step) or points the terminal spent inside a payment
   * (implicit loyalty, reported as {@code pointRedemptionAmount}). It is not a card payment: a card
   * payment that points paid part of lists its points part under this tender and its card part
   * under {@link #CARD}. See {@code PointRedemption}.
   */
  POINT_REDEMPTION,
  /**
   * A register-managed tender such as cash. Voids and session refunds never return to it: the
   * terminal does not hold it. It is listed so a per-tender breakdown can name every tender.
   */
  EXTERNAL
}
