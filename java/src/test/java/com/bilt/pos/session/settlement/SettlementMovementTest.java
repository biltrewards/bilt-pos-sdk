package com.bilt.pos.session.settlement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class SettlementMovementTest {

  @Test
  void toBuilderCopiesEveryField() {
    SettlementMovement reversed =
        SettlementMovement.builder().step(SettlementStep.CARD_CHARGE).build();
    SettlementMovement movement =
        SettlementMovement.builder()
            .step(SettlementStep.EXTERNAL_PAYMENT)
            .target(SettlementTarget.basketLine("REF-1"))
            .amount(new BigDecimal("12.34"))
            .saleTransactionId("SALE-1")
            .serviceId("SVC-1")
            .poiTransactionId("POI-1")
            .poiTransactionTimestamp(Instant.parse("2026-12-01T10:00:00Z"))
            .memberId("M-1")
            .points(5)
            .pointBalance(50)
            .externalTenderType("CASH")
            .externalReference("DRAWER-1")
            .reversedMovement(reversed)
            .pointRedemptionAmount(new BigDecimal("2.00"))
            .remainingRefundableAmount(new BigDecimal("1.50"))
            .build();

    SettlementMovement copy = movement.toBuilder().build();

    assertEquals(movement.getStep(), copy.getStep());
    assertEquals(movement.getTarget().getType(), copy.getTarget().getType());
    assertEquals("REF-1", copy.getTarget().getBasketReference());
    assertEquals(movement.getAmount(), copy.getAmount());
    assertEquals("SALE-1", copy.getSaleTransactionId());
    assertEquals("SVC-1", copy.getServiceId());
    assertEquals("POI-1", copy.getPoiTransactionId());
    assertEquals(movement.getPoiTransactionTimestamp(), copy.getPoiTransactionTimestamp());
    assertEquals("M-1", copy.getMemberId());
    assertEquals(5, copy.getPoints());
    assertEquals(50, copy.getPointBalance());
    assertEquals("CASH", copy.getExternalTenderType());
    assertEquals("DRAWER-1", copy.getExternalReference());
    assertSame(reversed, copy.getReversedMovement());
    assertEquals(new BigDecimal("2.00"), copy.getPointRedemptionAmount());
    assertEquals(new BigDecimal("1.50"), copy.getRemainingRefundableAmount());
  }
}
