package com.bilt.pos.session.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class AdditionalResponseTest {

  @Test
  void findsTheKeyAndDecodesItsValue() {
    assertEquals("a b", AdditionalResponse.value("x=1&key=a%20b&y=2", "key"));
  }

  @Test
  void aKeyThatOnlyStartsTheSameDoesNotMatch() {
    assertNull(AdditionalResponse.value("keyed=1&=2&key", "key"));
  }

  @Test
  void aMalformedEscapeIsReturnedAsSent() {
    assertEquals("100%", AdditionalResponse.value("key=100%", "key"));
  }

  @Test
  void nothingToReadIsNull() {
    assertNull(AdditionalResponse.value(null, "key"));
    assertNull(AdditionalResponse.value("", "key"));
  }
}
