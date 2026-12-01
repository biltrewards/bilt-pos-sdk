package com.bilt.pos.session.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bilt.pos.nexo.model.Response;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link BiltRewards#parse}: the terminal's {@code biltRewardsAmount} contract. */
class BiltRewardsTest {

  private static final BigDecimal TEN = new BigDecimal("10.00");

  private final List<String> warnings = new ArrayList<>();

  private static Response response(String additionalResponse) {
    return Response.builder().additionalResponse(additionalResponse).build();
  }

  private BigDecimal parse(String additionalResponse, BigDecimal amount) {
    return BiltRewards.parse(response(additionalResponse), amount, warnings::add);
  }

  private void assertIgnored(String additionalResponse, BigDecimal amount) {
    assertNull(parse(additionalResponse, amount));
    assertEquals(1, warnings.size(), warnings.toString());
    assertTrue(warnings.get(0).contains("biltRewardsAmount="), warnings.get(0));
  }

  @Test
  void aValidAmountIsTheRewardsPartAtTwoDecimals() {
    assertEquals(new BigDecimal("4.00"), parse("biltRewardsAmount=4", TEN));
    assertEquals(new BigDecimal("10.00"), parse("biltRewardsAmount=10.00", TEN));
    assertTrue(warnings.isEmpty());
  }

  @Test
  void theKeyIsFoundAmongOtherKeys() {
    assertEquals(
        new BigDecimal("4.00"),
        parse("tidUsed=T-1&currentBalance=0.00&biltRewardsAmount=4.00&accountType=CREDIT", TEN));
  }

  @Test
  void aUrlEncodedValueIsDecoded() {
    assertEquals(new BigDecimal("4.00"), parse("biltRewardsAmount=%34.00", TEN));
  }

  @Test
  void noKeyOrNoResponseIsNoRewardsWithoutAWarning() {
    assertNull(parse("currentBalance=0.00", TEN));
    assertNull(parse(null, TEN));
    assertNull(BiltRewards.parse(null, TEN, warnings::add));
    assertTrue(warnings.isEmpty());
  }

  @Test
  void anUnknownAmountChecksEverythingButTheUpperBound() {
    assertEquals(new BigDecimal("40.00"), parse("biltRewardsAmount=40.00", null));
  }

  @Test
  void aNonDecimalValueIsIgnored() {
    assertIgnored("biltRewardsAmount=four", TEN);
  }

  @Test
  void aNegativeValueIsIgnored() {
    assertIgnored("biltRewardsAmount=-1.00", TEN);
  }

  @Test
  void aValueWithMoreThanTwoDecimalsIsIgnored() {
    assertIgnored("biltRewardsAmount=1.005", TEN);
  }

  @Test
  void zeroIsIgnoredBecauseTheKeyIsSentOnlyForRewards() {
    assertIgnored("biltRewardsAmount=0.00", TEN);
  }

  @Test
  void aValueAboveTheAmountIsIgnored() {
    assertIgnored("biltRewardsAmount=10.01", TEN);
  }
}
