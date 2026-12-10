/*
 *    ____  _ _ _
 *   | __ )(_) | |_
 *   |  _ \| | | __|
 *   | |_) | | | |_
 *   |____/|_|_|\__|
 *
 *   Bilt POS SDK
 *
 *   Internal API — subject to change without notice.
 */
package com.bilt.pos.session.internal;

import com.bilt.pos.nexo.model.LoyaltyResponse;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.logging.Logger;

/**
 * What the terminal reports about a {@code RedemptionRefund} in the successful response's {@code
 * AdditionalResponse}, the Base64-JSON object a redemption's {@code pointsUsed} also rides in:
 * {@code pointsRestored}, the points it gave back to the member, and {@code
 * remainingRefundableAmount}, what is still refundable on the redemption after it. Either is {@code
 * null} when absent or malformed: absent means the terminal does not know.
 */
final class RedemptionRefundDetail {

  private static final Logger LOGGER = Logger.getLogger(RedemptionRefundDetail.class.getName());

  static final RedemptionRefundDetail NONE = new RedemptionRefundDetail(null, null);

  final Integer pointsRestored;
  final BigDecimal remainingRefundableAmount;

  private RedemptionRefundDetail(Integer pointsRestored, BigDecimal remainingRefundableAmount) {
    this.pointsRestored = pointsRestored;
    this.remainingRefundableAmount = remainingRefundableAmount;
  }

  static RedemptionRefundDetail of(LoyaltyResponse body) {
    return of(
        body == null || body.getResponse() == null
            ? null
            : body.getResponse().getAdditionalResponse());
  }

  /** From a raw {@code AdditionalResponse}. */
  static RedemptionRefundDetail of(String additionalResponse) {
    JsonNode root = LoyaltyPayloadCodec.decode(additionalResponse);
    if (root == null || !root.isObject()) {
      return NONE;
    }
    return new RedemptionRefundDetail(
        points(root.get("pointsRestored")), amount(root.get("remainingRefundableAmount")));
  }

  /** A whole, non-negative number of points, {@code 200} or {@code 200.0}; else ignored. */
  private static Integer points(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    BigDecimal points = node.isNumber() ? node.decimalValue().stripTrailingZeros() : null;
    if (points == null
        || points.signum() < 0
        || points.scale() > 0
        || points.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
      LOGGER.warning("ignoring pointsRestored that is not a whole number of points: " + node);
      return null;
    }
    return points.intValue();
  }

  /** A non-negative amount in whole cents, to 2 decimals; anything else is ignored. */
  private static BigDecimal amount(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    BigDecimal amount = node.isNumber() ? node.decimalValue() : null;
    if (amount == null || amount.signum() < 0 || amount.stripTrailingZeros().scale() > 2) {
      LOGGER.warning("ignoring remainingRefundableAmount that is not an amount: " + node);
      return null;
    }
    return amount.setScale(2);
  }
}
