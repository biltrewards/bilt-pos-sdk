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

import com.bilt.pos.nexo.model.Response;
import java.math.BigDecimal;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Reads {@code pointRedemptionAmount}, the part of a payment, refund or reversal the terminal paid
 * or returned as redeemed points (implicit loyalty), from the response's {@code
 * AdditionalResponse}. nexo has no field for points spent inside a payment, so the terminal reports
 * them under this key of its usual URL-encoded {@code key=value&key=value} string; the response's
 * amount still includes them. A response without the key is all card, as before terminals sent it.
 */
public final class PointRedemptionAmount {

  private static final Logger LOGGER = Logger.getLogger(PointRedemptionAmount.class.getName());

  /** The {@code AdditionalResponse} key. */
  public static final String KEY = "pointRedemptionAmount";

  private PointRedemptionAmount() {}

  /**
   * The points part of {@code amount}, or {@code null} when the response reports none. The terminal
   * sends the key only when points paid part of the response's amount, so a value that is not a
   * whole-cent decimal above zero and at most {@code amount} is outside the contract: it is
   * ignored, so the movement counts as card money as before the key, and {@code warn} is told why.
   * A zero is read as no points spent, which it says either way.
   *
   * @param amount what the response moved, points included, or {@code null} when unknown
   */
  public static BigDecimal parse(Response response, BigDecimal amount, Consumer<String> warn) {
    String raw =
        AdditionalResponse.value(response == null ? null : response.getAdditionalResponse(), KEY);
    if (raw == null) {
      return null;
    }
    BigDecimal points;
    try {
      points = new BigDecimal(raw.trim());
    } catch (NumberFormatException e) {
      return ignore(raw, "it is not a decimal amount", warn);
    }
    if (points.signum() < 0) {
      return ignore(raw, "it is negative", warn);
    }
    if (points.signum() == 0) {
      return ignore(raw, "the key is sent only when points paid part of the amount", warn);
    }
    if (points.stripTrailingZeros().scale() > 2) {
      return ignore(raw, "it is not in whole cents", warn);
    }
    if (amount != null && points.compareTo(amount) > 0) {
      return ignore(raw, "it is more than the response's amount " + amount, warn);
    }
    return points.setScale(2);
  }

  /**
   * {@link #parse(Response, BigDecimal, Consumer)} without a result to carry the warning; an
   * ignored value is only logged.
   */
  public static BigDecimal parse(Response response, BigDecimal amount) {
    return parse(response, amount, warning -> {});
  }

  private static BigDecimal ignore(String raw, String why, Consumer<String> warn) {
    String warning =
        "the terminal's " + KEY + "=" + raw + " was ignored and counted as card money: " + why;
    LOGGER.warning(warning);
    warn.accept(warning);
    return null;
  }
}
