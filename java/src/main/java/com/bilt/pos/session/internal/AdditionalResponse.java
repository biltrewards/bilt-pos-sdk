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

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * Reads the terminal's {@code AdditionalResponse}: URL-encoded {@code key=value&key=value} pairs.
 */
public final class AdditionalResponse {

  private AdditionalResponse() {}

  /**
   * The URL-decoded value of {@code key} in {@code raw}, or {@code null} when it is absent. A value
   * whose escapes are malformed is returned as it was sent.
   */
  public static String value(String raw, String key) {
    if (raw == null || raw.isEmpty()) {
      return null;
    }
    for (String pair : raw.split("&")) {
      int eq = pair.indexOf('=');
      if (eq > 0 && pair.substring(0, eq).equals(key)) {
        String encoded = pair.substring(eq + 1);
        try {
          return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedEscape) {
          return encoded;
        }
      }
    }
    return null;
  }
}
