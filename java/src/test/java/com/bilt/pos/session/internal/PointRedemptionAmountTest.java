package com.bilt.pos.session.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bilt.pos.nexo.model.Response;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link PointRedemptionAmount#parse}: the terminal's {@code pointRedemptionAmount} contract. */
class PointRedemptionAmountTest {

  private static final BigDecimal TEN = new BigDecimal("10.00");

  private final List<String> warnings = new ArrayList<>();

  private static Response response(String additionalResponse) {
    return Response.builder().additionalResponse(additionalResponse).build();
  }

  private BigDecimal parse(String additionalResponse, BigDecimal amount) {
    return PointRedemptionAmount.parse(response(additionalResponse), amount, warnings::add);
  }

  private void assertIgnored(String additionalResponse, BigDecimal amount) {
    assertNull(parse(additionalResponse, amount));
    assertEquals(1, warnings.size(), warnings.toString());
    assertTrue(warnings.get(0).contains("pointRedemptionAmount="), warnings.get(0));
  }

  @Test
  void aValidAmountIsTheRewardsPartAtTwoDecimals() {
    assertEquals(new BigDecimal("4.00"), parse("pointRedemptionAmount=4", TEN));
    assertEquals(new BigDecimal("10.00"), parse("pointRedemptionAmount=10.00", TEN));
    assertTrue(warnings.isEmpty());
  }

  @Test
  void theKeyIsFoundAmongOtherKeys() {
    assertEquals(
        new BigDecimal("4.00"),
        parse(
            "tidUsed=T-1&currentBalance=0.00&pointRedemptionAmount=4.00&accountType=CREDIT", TEN));
  }

  @Test
  void aUrlEncodedValueIsDecoded() {
    assertEquals(new BigDecimal("4.00"), parse("pointRedemptionAmount=%34.00", TEN));
  }

  @Test
  void noKeyOrNoResponseIsNoRewardsWithoutAWarning() {
    assertNull(parse("currentBalance=0.00", TEN));
    assertNull(parse(null, TEN));
    assertNull(PointRedemptionAmount.parse(null, TEN, warnings::add));
    assertTrue(warnings.isEmpty());
  }

  @Test
  void anUnknownAmountChecksEverythingButTheUpperBound() {
    assertEquals(new BigDecimal("40.00"), parse("pointRedemptionAmount=40.00", null));
  }

  @Test
  void aNonDecimalValueIsIgnored() {
    assertIgnored("pointRedemptionAmount=four", TEN);
  }

  @Test
  void aNegativeValueIsIgnored() {
    assertIgnored("pointRedemptionAmount=-1.00", TEN);
  }

  @Test
  void aValueWithMoreThanTwoDecimalsIsIgnored() {
    assertIgnored("pointRedemptionAmount=1.005", TEN);
  }

  @Test
  void zeroIsIgnoredBecauseTheKeyIsSentOnlyForRewards() {
    assertIgnored("pointRedemptionAmount=0.00", TEN);
  }

  @Test
  void aValueAboveTheAmountIsIgnored() {
    assertIgnored("pointRedemptionAmount=10.01", TEN);
  }
}
