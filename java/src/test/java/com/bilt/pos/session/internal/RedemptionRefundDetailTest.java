package com.bilt.pos.session.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class RedemptionRefundDetailTest {

  private static RedemptionRefundDetail of(String json) {
    return RedemptionRefundDetail.of(
        Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void readsThePointsRestoredAndWhatIsLeft() {
    RedemptionRefundDetail detail =
        of("{\"pointsRestored\":200,\"remainingRefundableAmount\":1.50}");

    assertEquals(Integer.valueOf(200), detail.pointsRestored);
    assertEquals(new BigDecimal("1.50"), detail.remainingRefundableAmount);
  }

  @Test
  void aWholeNumberWrittenWithADecimalPointIsPoints() {
    assertEquals(Integer.valueOf(200), of("{\"pointsRestored\":200.0}").pointsRestored);
    assertEquals(Integer.valueOf(0), of("{\"pointsRestored\":0}").pointsRestored);
  }

  @Test
  void zeroLeftIsFullyRefunded() {
    assertEquals(
        new BigDecimal("0.00"),
        of("{\"remainingRefundableAmount\":0.00}").remainingRefundableAmount);
  }

  @Test
  void anAbsentFieldIsNotKnown() {
    RedemptionRefundDetail detail = of("{\"pointsUsed\":500}");

    assertNull(detail.pointsRestored);
    assertNull(detail.remainingRefundableAmount);
  }

  @Test
  void aMalformedFieldIsIgnored() {
    RedemptionRefundDetail detail =
        of("{\"pointsRestored\":2.5,\"remainingRefundableAmount\":\"1.50\"}");
    assertNull(detail.pointsRestored);
    assertNull(detail.remainingRefundableAmount);

    detail = of("{\"pointsRestored\":-1,\"remainingRefundableAmount\":1.505}");
    assertNull(detail.pointsRestored);
    assertNull(detail.remainingRefundableAmount);

    assertNull(of("{\"remainingRefundableAmount\":-0.01}").remainingRefundableAmount);
    assertNull(of("{\"pointsRestored\":3000000000}").pointsRestored);
  }

  @Test
  void aPlainReasonOrNothingHasNoDetail() {
    assertSame(RedemptionRefundDetail.NONE, RedemptionRefundDetail.of("Refused by issuer"));
    assertSame(RedemptionRefundDetail.NONE, RedemptionRefundDetail.of((String) null));
    assertSame(RedemptionRefundDetail.NONE, RedemptionRefundDetail.of(""));
  }
}
