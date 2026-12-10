package com.bilt.pos.session;

import static org.junit.jupiter.api.Assertions.*;

import com.bilt.pos.nexo.client.BiltNexoTerminalClient;
import com.bilt.pos.nexo.model.AmountsReq;
import com.bilt.pos.nexo.model.NexoTerminalAPI;
import com.bilt.pos.nexo.model.PaymentData;
import com.bilt.pos.nexo.model.SaleToPOIRequest;
import com.bilt.pos.session.basket.BasketItem;
import com.bilt.pos.session.payment.CardPaymentResult;
import com.bilt.pos.session.settlement.CardPaymentRecord;
import com.bilt.pos.session.settlement.OriginalSaleRecord;
import com.bilt.pos.session.settlement.PartialApprovalDecision;
import com.bilt.pos.session.settlement.PartialCardApproval;
import com.bilt.pos.session.settlement.PointRedemptionRecord;
import com.bilt.pos.session.settlement.PointRedemptionSource;
import com.bilt.pos.session.settlement.RefundAllocation;
import com.bilt.pos.session.settlement.SettlementFailure;
import com.bilt.pos.session.settlement.SettlementMovement;
import com.bilt.pos.session.settlement.SettlementOptions;
import com.bilt.pos.session.settlement.SettlementRecovery;
import com.bilt.pos.session.settlement.SettlementResult;
import com.bilt.pos.session.settlement.SettlementStep;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Bilt rewards spent inside a payment (implicit loyalty): the terminal's {@code
 * pointRedemptionAmount} in a payment, reversal or refund response's {@code AdditionalResponse}.
 */
class TerminalShopperSessionPointRedemptionTest {

  private final ObjectMapper mapper =
      new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

  private MockWebServer server;
  private TerminalShopperSession session;

  @BeforeEach
  void setUp() throws Exception {
    server = new MockWebServer();
    server.start();
    session = start(sessionBuilder());
  }

  @AfterEach
  void tearDown() throws Exception {
    server.shutdown();
  }

  private TerminalShopperSession.Builder sessionBuilder() {
    return TerminalShopperSession.builder()
        .client(
            BiltNexoTerminalClient.builder()
                .endpoint(server.url("/nexo").toString())
                .disableRecoveryOnNetworkError()
                .build())
        .saleId("POS-LANE-3")
        .poiId("VictaLane-275839164")
        .currency("USD")
        .autoDisplay(false);
  }

  private TerminalShopperSession start(TerminalShopperSession.Builder builder) throws Exception {
    server.enqueue(new MockResponse().setBody(TerminalShopperSessionTest.ADMIN_OK));
    TerminalShopperSession started = builder.start().get();
    server.takeRequest(5, TimeUnit.SECONDS);
    return started;
  }

  private void addHundredDollarItem() {
    session.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, new BigDecimal("100.00")));
  }

  // ─── Terminal replies ───

  /**
   * The terminal's points leg with multi-tender on: a Partial for the rewards value, the
   * merchant-payment-svc attempt as its POI reference, no card, acquirer data or receipt.
   */
  private static String rewardsPartial(String attempt, String rewards) {
    return "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
        + "\"Response\":{\"Result\":\"Partial\",\"AdditionalResponse\":\"pointRedemptionAmount="
        + rewards
        + "\"},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + attempt
        + "\",\"TimeStamp\":\"2026-11-25T10:00:01Z\"}},"
        + "\"PaymentResult\":{\"AmountsResp\":{\"Currency\":\"USD\",\"AuthorizedAmount\":"
        + rewards
        + "}}}}}";
  }

  /** A card payment, with {@code additionalResponse} (may be empty) in its Response. */
  private static String card(
      String result, String poiTxn, double authorized, String additionalResponse) {
    return "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
        + cardBody(result, poiTxn, authorized, additionalResponse)
        + "}}}";
  }

  private static String cardBody(
      String result, String poiTxn, double authorized, String additionalResponse) {
    return "\"Response\":{\"Result\":\""
        + result
        + "\""
        + (additionalResponse.isEmpty()
            ? ""
            : ",\"AdditionalResponse\":\"" + additionalResponse + "\"")
        + "},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + poiTxn
        + "\",\"TimeStamp\":\"2026-11-25T10:00:03Z\"}},"
        + "\"PaymentResult\":{"
        + "\"AmountsResp\":{\"Currency\":\"USD\",\"AuthorizedAmount\":"
        + authorized
        + "},"
        + "\"PaymentAcquirerData\":{\"ApprovalCode\":\"A-"
        + poiTxn
        + "\"},"
        + "\"PaymentInstrumentData\":{\"CardData\":{\"PaymentBrand\":\"Visa\"}}}";
  }

  private static String cardOk(String poiTxn, double authorized) {
    return card("Success", poiTxn, authorized, "");
  }

  private static String transactionStatus(String paymentBody) {
    return "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
        + "\"Response\":{\"Result\":\"Success\"},"
        + "\"RepeatedMessageResponse\":{"
        + "\"MessageHeader\":{\"MessageCategory\":\"Payment\"},"
        + "\"RepeatedResponseMessageBody\":{\"PaymentResponse\":{"
        + paymentBody
        + "}}}}}}";
  }

  private static String reversalOk(String poiTxn, double reversed) {
    return "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
        + "\"Response\":{\"Result\":\"Success\"},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + poiTxn
        + "\",\"TimeStamp\":\"2026-11-25T11:00:00Z\"}},"
        + "\"ReversedAmount\":"
        + reversed
        + "}}}";
  }

  private static String refundOk(String poiTxn, double authorized, String additionalResponse) {
    return "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
        + "\"Response\":{\"Result\":\"Success\""
        + (additionalResponse.isEmpty()
            ? ""
            : ",\"AdditionalResponse\":\"" + additionalResponse + "\"")
        + "},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + poiTxn
        + "\",\"TimeStamp\":\"2026-11-25T11:00:00Z\"}},"
        + "\"PaymentResult\":{\"AmountsResp\":{\"Currency\":\"USD\","
        + "\"AuthorizedAmount\":"
        + authorized
        + "}}}}}";
  }

  private void enqueue(String... bodies) {
    for (String body : bodies) {
      server.enqueue(new MockResponse().setBody(body));
    }
  }

  private List<SaleToPOIRequest> drainRequests() throws Exception {
    List<SaleToPOIRequest> requests = new ArrayList<>();
    RecordedRequest recorded;
    while ((recorded = server.takeRequest(200, TimeUnit.MILLISECONDS)) != null) {
      requests.add(
          mapper
              .readValue(recorded.getBody().readUtf8(), NexoTerminalAPI.class)
              .getSaleToPOIRequest());
    }
    return requests;
  }

  private static List<SaleToPOIRequest> payments(List<SaleToPOIRequest> requests) {
    return requests.stream()
        .filter(request -> request.getPaymentRequest() != null)
        .collect(Collectors.toList());
  }

  private static AmountsReq amounts(SaleToPOIRequest request) {
    return request.getPaymentRequest().getPaymentTransaction().getAmountsReq();
  }

  private static List<String> reversed(List<SaleToPOIRequest> requests) {
    return requests.stream()
        .filter(request -> request.getReversalRequest() != null)
        .map(
            request ->
                request
                    .getReversalRequest()
                    .getOriginalPOITransaction()
                    .getPoiTransactionID()
                    .getTransactionID())
        .collect(Collectors.toList());
  }

  private static List<String> refunded(List<SaleToPOIRequest> requests) {
    return payments(requests).stream()
        .map(
            request ->
                request
                    .getPaymentRequest()
                    .getPaymentTransaction()
                    .getOriginalPOITransaction()
                    .getPoiTransactionID()
                    .getTransactionID())
        .collect(Collectors.toList());
  }

  private static void assertMoney(String expected, BigDecimal actual) {
    assertNotNull(actual, "expected " + expected);
    assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected);
  }

  private static void assertMoney(String expected, Double actual) {
    assertNotNull(actual, "expected " + expected);
    assertEquals(new BigDecimal(expected).doubleValue(), actual, 0.0001);
  }

  private static void assertMoney(String expected, Double actual, String message) {
    assertNotNull(actual, message);
    assertEquals(new BigDecimal(expected).doubleValue(), actual, 0.0001, message);
  }

  private static void assertTender(
      TenderAmount leg, TenderType tender, String poiTxn, String amount) {
    assertEquals(tender, leg.getTender());
    assertEquals(poiTxn, leg.getPoiTransactionId());
    assertMoney(amount, leg.getAmount());
  }

  /** A $100 sale whose points leg paid $40 and a card the remaining $60. */
  private SettlementResult settleRewardsThenCard() {
    addHundredDollarItem();
    enqueue(rewardsPartial("ATT-1", "40.00"), cardOk("POI-PAY-1", 60.00));
    return session.settle().get();
  }

  // ─── A rewards-only Partial, then a card ───

  @Test
  void aRewardsPartialIsNotACardPaymentAndTheCardPaysTheRest() throws Exception {
    List<SettlementMovement> charged = new ArrayList<>();
    addHundredDollarItem();
    enqueue(rewardsPartial("ATT-1", "40.00"), cardOk("POI-PAY-1", 60.00));

    SettlementResult result = session.settle().onCardCharged(charged::add).get();

    assertEquals(1, result.getCardPayments().size(), "the card list holds only the card");
    CardPaymentResult card = result.getCardPayments().get(0);
    assertEquals("POI-PAY-1", card.getPoiTransactionId());
    assertMoney("60.00", card.getAmount());
    assertMoney("0", card.getPointRedemptionAmount());
    assertMoney("60.00", card.getCardAmount());
    assertEquals(1, result.getPointRedemptions().size());
    assertEquals("ATT-1", result.getPointRedemptions().get(0).getPoiTransactionId());
    assertMoney("40.00", result.getPointRedemptions().get(0).getAmount());
    assertMoney("40.00", result.getPointRedemptionAmount());
    assertMoney("60.00", result.getCardAmountCharged());
    assertMoney("100.00", result.getAuthorizedAmount());
    assertMoney("60.00", result.getFinalBasket().getCardPaymentTotal());
    assertMoney("40.00", result.getFinalBasket().getPointRedemptionTotal());
    assertMoney("100.00", result.getFinalBasket().getGrandTotal());
    assertEquals("POI-PAY-1", result.getPoiTransactionId(), "the card's, not the rewards'");
    assertEquals("A-POI-PAY-1", result.getApprovalCode());

    // onCardCharged fires for both; the movement tells them apart
    assertEquals(2, charged.size());
    assertMoney("40.00", charged.get(0).getPointRedemptionAmount());
    assertNull(charged.get(1).getPointRedemptionAmount());

    List<SaleToPOIRequest> requests = payments(drainRequests());
    assertEquals(2, requests.size());
    assertMoney("100.00", amounts(requests.get(0)).getRequestedAmount());
    assertMoney("60.00", amounts(requests.get(1)).getRequestedAmount());
    assertMoney("40.00", amounts(requests.get(1)).getPaidAmount());
    PaymentData data = requests.get(1).getPaymentRequest().getPaymentData();
    assertEquals(Boolean.TRUE, data.getSplitPaymentFlag());
    assertEquals(
        requests.get(0).getPaymentRequest().getSaleData().getSaleTransactionID().getTransactionID(),
        requests.get(1).getPaymentRequest().getSaleData().getSaleTransactionID().getTransactionID(),
        "the card continues the rewards leg's sale");

    OriginalSaleRecord record = result.toOriginalSaleRecord(null);
    assertEquals(1, record.getCardPayments().size());
    assertEquals("POI-PAY-1", record.getCardPoiTransactionId());
    assertEquals(
        List.of(
            PointRedemptionRecord.payment(
                "ATT-1", Instant.parse("2026-11-25T10:00:01Z"), new BigDecimal("40.00"))),
        record.getPointRedemptions());
  }

  @Test
  void voidReversesTheCardThenTheRewardsAndBreaksTheTotalDownByTender() throws Exception {
    settleRewardsThenCard();
    drainRequests();
    enqueue(reversalOk("POI-REV-1", 60.00), reversalOk("POI-REV-2", 40.00));

    VoidResult result = session.voidTransaction().get();

    assertEquals(List.of("POI-PAY-1", "ATT-1"), reversed(drainRequests()));
    assertEquals(1, result.getCardReversals().size());
    assertEquals("POI-PAY-1", result.getCardReversals().get(0).getOriginalPoiTransactionId());
    assertMoney("0", result.getCardReversals().get(0).getPointRedemptionAmount());
    assertEquals(1, result.getPointRedemptionReversals().size());
    TenderMovement rewards = result.getPointRedemptionReversals().get(0);
    assertEquals(TenderType.POINT_REDEMPTION, rewards.getTenderType());
    assertEquals("ATT-1", rewards.getOriginalPoiTransactionId());
    assertMoney("40.00", rewards.getAmount());
    assertEquals(2, result.getReversedAmountByTender().size());
    assertTender(result.getReversedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "60.00");
    assertTender(
        result.getReversedAmountByTender().get(1), TenderType.POINT_REDEMPTION, "ATT-1", "40.00");
    assertMoney("100.00", result.getReversedAmount());
  }

  @Test
  void aVoidThatFailsOnTheRewardsNamesThemAndResumesThere() throws Exception {
    settleRewardsThenCard();
    drainRequests();
    enqueue(
        reversalOk("POI-REV-1", 60.00),
        "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
            + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnreachableHost\"}}}}");
    List<ReversalStep> failedSteps = new ArrayList<>();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .voidTransaction()
                    .onError(
                        (step, error) -> {
                          failedSteps.add(step);
                          return ReversalDecision.ABORT;
                        })
                    .get());

    assertEquals(List.of(ReversalStep.REDEMPTION), failedSteps);
    assertTrue(
        failure.getError().getMessage().contains("the point redemption payment ATT-1"),
        failure.getError().getMessage());
    drainRequests();

    enqueue(reversalOk("POI-REV-2", 40.00));
    VoidResult retry = session.voidTransaction().get();
    assertEquals(List.of("ATT-1"), reversed(drainRequests()));
    assertTrue(retry.getCardReversals().isEmpty());
    assertEquals(1, retry.getPointRedemptionReversals().size());
  }

  @Test
  void fullRefundReturnsTheCardThenTheRewards() throws Exception {
    settleRewardsThenCard();
    drainRequests();
    enqueue(refundOk("POI-REF-1", 60.00, ""), refundOk("POI-REF-2", 40.00, ""));

    RefundResult result = session.refund().get();

    assertEquals(List.of("POI-PAY-1", "ATT-1"), refunded(drainRequests()));
    assertEquals(1, result.getCardRefunds().size());
    assertEquals(1, result.getPointRedemptionRefunds().size());
    assertEquals(
        TenderType.POINT_REDEMPTION, result.getPointRedemptionRefunds().get(0).getTenderType());
    assertTender(result.getRefundedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "60.00");
    assertTender(
        result.getRefundedAmountByTender().get(1), TenderType.POINT_REDEMPTION, "ATT-1", "40.00");
    assertMoney("100.00", result.getRefundedAmount());
  }

  @Test
  void refundOfAnAmountCannotChooseBetweenTheCardAndTheRewards() {
    settleRewardsThenCard();

    SessionException refused =
        assertThrows(SessionException.class, () -> session.refund(new BigDecimal("10.00")).get());

    assertEquals(SessionErrorCode.INVALID_STATE, refused.getError().getCode());
    assertTrue(refused.getError().getMessage().contains("card payments and point redemptions"));
  }

  @Test
  void theRegistersHandlerHearsThePartialWasRewards() throws Exception {
    addHundredDollarItem();
    enqueue(rewardsPartial("ATT-1", "40.00"), cardOk("POI-PAY-1", 60.00));
    List<PartialCardApproval> asked = new ArrayList<>();

    SettlementResult result =
        session
            .settle()
            .onPartialCardApproval(
                partial -> {
                  asked.add(partial);
                  return PartialApprovalDecision.anotherCard();
                })
            .get();

    assertEquals(1, asked.size());
    PartialCardApproval partial = asked.get(0);
    assertTrue(partial.isPointRedemption());
    assertEquals("ATT-1", partial.getPointRedemption().getPoiTransactionId());
    assertMoney("40.00", partial.getPointRedemptionAmount());
    assertMoney("40.00", partial.getApproved());
    assertMoney("60.00", partial.getShortfall());
    assertTrue(partial.getCardPayments().isEmpty(), "a rewards payment is not a card payment");
    assertEquals(1, result.getCardPayments().size());
    assertMoney("40.00", amounts(payments(drainRequests()).get(1)).getPaidAmount());
  }

  @Test
  void aCardPartialAfterTheRewardsIsNotRewards() throws Exception {
    addHundredDollarItem();
    enqueue(
        rewardsPartial("ATT-1", "40.00"),
        card("Partial", "POI-PAY-1", 25.00, ""),
        cardOk("POI-PAY-2", 35.00));
    List<PartialCardApproval> asked = new ArrayList<>();

    session
        .settle()
        .onPartialCardApproval(
            partial -> {
              asked.add(partial);
              return PartialApprovalDecision.anotherCard();
            })
        .get();

    assertEquals(2, asked.size());
    assertFalse(asked.get(1).isPointRedemption());
    assertNull(asked.get(1).getPointRedemption());
    assertMoney("0", asked.get(1).getPointRedemptionAmount());
    assertEquals(1, asked.get(1).getCardPayments().size());
    List<SaleToPOIRequest> requests = payments(drainRequests());
    assertMoney("65.00", amounts(requests.get(2)).getPaidAmount(), "rewards plus the first card");
  }

  @Test
  void theRewardsPartialCountsTowardTheAutomaticCardRequests() throws Exception {
    addHundredDollarItem();
    // the rewards leg, then two card partials: the third request is the last one allowed
    enqueue(
        rewardsPartial("ATT-1", "40.00"),
        card("Partial", "POI-PAY-1", 25.00, ""),
        card("Partial", "POI-PAY-2", 15.00, ""),
        reversalOk("POI-REV-3", 15.00),
        reversalOk("POI-REV-2", 25.00),
        reversalOk("POI-REV-1", 40.00));
    List<SettlementFailure> failures = new ArrayList<>();

    assertThrows(
        SessionException.class,
        () ->
            session
                .settle()
                .onError(
                    failure -> {
                      failures.add(failure);
                      return SettlementRecovery.abort();
                    })
                .get());

    assertEquals(1, failures.size());
    assertEquals(SettlementStep.CARD_CHARGE, failures.get(0).getStep());
    assertEquals(SessionErrorCode.DECLINED, failures.get(0).getError().getCode());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        SettlementFlow.MAX_AUTOMATIC_CARD_REQUESTS,
        payments(requests).size(),
        "the rewards leg is one of the automatic requests");
    assertEquals(List.of("POI-PAY-2", "POI-PAY-1", "ATT-1"), reversed(requests));
  }

  // ─── A mixed payment (multi-tender off) ───

  @Test
  void aMixedPaymentSplitsItsCardAndRewardsParts() throws Exception {
    addHundredDollarItem();
    enqueue(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=25.00"));

    SettlementResult result = session.settle().get();

    assertEquals(1, result.getCardPayments().size());
    CardPaymentResult card = result.getCardPayments().get(0);
    assertMoney("100.00", card.getAmount());
    assertMoney("25.00", card.getPointRedemptionAmount());
    assertMoney("75.00", card.getCardAmount());
    assertTrue(result.getPointRedemptions().isEmpty());
    assertMoney("75.00", result.getCardAmountCharged());
    assertMoney("25.00", result.getPointRedemptionAmount());
    assertMoney("100.00", result.getAuthorizedAmount());
    assertMoney("75.00", result.getFinalBasket().getCardPaymentTotal());
    assertMoney("25.00", result.getFinalBasket().getPointRedemptionTotal());
    assertMoney("25.00", result.getMovements().get(0).getPointRedemptionAmount());
    CardPaymentRecord record = result.toOriginalSaleRecord(null).getCardPayments().get(0);
    assertMoney("25.00", record.getPointRedemptionAmount());
  }

  @Test
  void aMixedPaymentsVoidSplitsTheReversalByTender() throws Exception {
    addHundredDollarItem();
    enqueue(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=25.00"));
    session.settle().get();
    drainRequests();
    enqueue(reversalOk("POI-REV-1", 100.00));

    VoidResult result = session.voidTransaction().get();

    assertEquals(1, result.getCardReversals().size());
    assertMoney("100.00", result.getCardReversals().get(0).getAmount());
    assertMoney("25.00", result.getCardReversals().get(0).getPointRedemptionAmount());
    assertTrue(result.getPointRedemptionReversals().isEmpty());
    assertEquals(2, result.getReversedAmountByTender().size());
    assertTender(result.getReversedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "75.00");
    assertTender(
        result.getReversedAmountByTender().get(1),
        TenderType.POINT_REDEMPTION,
        "POI-PAY-1",
        "25.00");
    assertMoney("100.00", result.getReversedAmount());
  }

  @Test
  void aMixedPaymentsFullRefundSplitsByTheRecord() throws Exception {
    addHundredDollarItem();
    enqueue(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=25.00"));
    session.settle().get();
    drainRequests();
    enqueue(refundOk("POI-REF-1", 100.00, ""));

    RefundResult result = session.refund().get();

    assertTender(result.getRefundedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "75.00");
    assertTender(
        result.getRefundedAmountByTender().get(1),
        TenderType.POINT_REDEMPTION,
        "POI-PAY-1",
        "25.00");
    assertMoney("25.00", result.getCardRefunds().get(0).getPointRedemptionAmount());
  }

  @Test
  void aMixedPaymentsPartialRefundSplitsOnlyByWhatTheTerminalReports() throws Exception {
    addHundredDollarItem();
    enqueue(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=25.00"));
    session.settle().get();
    drainRequests();
    enqueue(
        refundOk("POI-REF-1", 10.00, ""),
        refundOk("POI-REF-2", 10.00, "pointRedemptionAmount=4.00"));

    RefundResult unreported = session.refund(new BigDecimal("10.00")).get();
    RefundResult reported = session.refund(new BigDecimal("10.00")).get();

    assertEquals(1, unreported.getRefundedAmountByTender().size(), "the split is unknown");
    assertTender(
        unreported.getRefundedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "10.00");
    assertNull(unreported.getCardRefunds().get(0).getPointRedemptionAmount());
    assertTender(reported.getRefundedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "6.00");
    assertTender(
        reported.getRefundedAmountByTender().get(1),
        TenderType.POINT_REDEMPTION,
        "POI-PAY-1",
        "4.00");
  }

  @Test
  void aMixedPaymentsRefundOfItsWholeAmountSplitsByTheRecord() throws Exception {
    addHundredDollarItem();
    enqueue(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=25.00"));
    session.settle().get();
    drainRequests();
    enqueue(refundOk("POI-REF-1", 100.00, ""));

    RefundResult result = session.refund(new BigDecimal("100.00")).get();

    assertEquals(2, result.getRefundedAmountByTender().size());
    assertTender(result.getRefundedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "75.00");
    assertTender(
        result.getRefundedAmountByTender().get(1),
        TenderType.POINT_REDEMPTION,
        "POI-PAY-1",
        "25.00");
    assertMoney("25.00", result.getCardRefunds().get(0).getPointRedemptionAmount());
  }

  @Test
  void aMixedPaymentsVoidTakesTheSplitTheReversalReports() throws Exception {
    addHundredDollarItem();
    enqueue(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=25.00"));
    session.settle().get();
    drainRequests();
    // the terminal's answer wins over the split the sale recorded
    enqueue(
        "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
            + "\"Response\":{\"Result\":\"Success\",\"AdditionalResponse\":\"pointRedemptionAmount=20.00\"},"
            + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-REV-1\"}},"
            + "\"ReversedAmount\":100.00}}}");

    VoidResult result = session.voidTransaction().get();

    assertMoney("20.00", result.getCardReversals().get(0).getPointRedemptionAmount());
    assertTender(result.getReversedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "80.00");
    assertTender(
        result.getReversedAmountByTender().get(1),
        TenderType.POINT_REDEMPTION,
        "POI-PAY-1",
        "20.00");
  }

  @Test
  void aPartialRefundOfACardOnlyPaymentReturnsNoRewards() throws Exception {
    addHundredDollarItem();
    enqueue(cardOk("POI-PAY-1", 100.00));
    session.settle().get();
    drainRequests();
    enqueue(refundOk("POI-REF-1", 10.00, ""));

    RefundResult result = session.refund(new BigDecimal("10.00")).get();

    assertMoney("0", result.getCardRefunds().get(0).getPointRedemptionAmount());
    assertEquals(1, result.getRefundedAmountByTender().size());
    assertTender(result.getRefundedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "10.00");
  }

  // ─── Without the key, or with a bad one ───

  @Test
  void withoutTheKeyEveryPaymentIsCardMoneyAsBefore() throws Exception {
    addHundredDollarItem();
    enqueue(card("Partial", "POI-PAY-1", 40.00, "currentBalance=0.00"), cardOk("POI-PAY-2", 60.00));

    SettlementResult result = session.settle().get();

    assertEquals(2, result.getCardPayments().size());
    assertTrue(result.getPointRedemptions().isEmpty());
    assertMoney("0", result.getPointRedemptionAmount());
    assertMoney("100.00", result.getCardAmountCharged());
    assertMoney("100.00", result.getFinalBasket().getCardPaymentTotal());
    assertMoney("0", result.getFinalBasket().getPointRedemptionTotal());
    assertNull(result.getMovements().get(0).getPointRedemptionAmount());
    assertTrue(result.toOriginalSaleRecord(null).getPointRedemptions().isEmpty());
  }

  @Test
  void aKeyAboveTheAuthorizedAmountIsIgnoredWithAWarning() throws Exception {
    addHundredDollarItem();
    enqueue(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=120.00"));

    SettlementResult result = session.settle().get();

    assertEquals(1, result.getCardPayments().size());
    assertMoney("0", result.getPointRedemptionAmount());
    assertMoney("100.00", result.getCardAmountCharged());
    assertTrue(
        result.getWarnings().stream()
            .anyMatch(warning -> warning.contains("pointRedemptionAmount")),
        result.getWarnings().toString());
  }

  @Test
  void aZeroKeyMeansNoRewardsWithAWarning() throws Exception {
    addHundredDollarItem();
    enqueue(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=0.00"));

    SettlementResult result = session.settle().get();

    assertMoney("0", result.getPointRedemptionAmount());
    assertMoney("100.00", result.getCardAmountCharged());
    assertNull(result.getMovements().get(0).getPointRedemptionAmount());
    assertEquals(1, result.getWarnings().size(), result.getWarnings().toString());
    assertTrue(result.getWarnings().get(0).contains("pointRedemptionAmount=0.00"));
  }

  // ─── Recovered through TransactionStatus ───

  @Test
  void aPaymentRecoveredThroughTransactionStatusKeepsItsRewards() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(300))
                        .disableRecoveryOnNetworkError()
                        .build()));
    drainRequests();
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(1000, TimeUnit.MILLISECONDS)
            .setBody(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=30.00")));
    enqueue(
        transactionStatus(cardBody("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=30.00")));

    SettlementResult result = session.settle().get();

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(1, payments(requests).size(), "status recovery must not resend the payment");
    assertNotNull(requests.get(1).getTransactionStatusRequest());
    assertMoney("30.00", result.getPointRedemptionAmount());
    assertMoney("70.00", result.getCardAmountCharged());
    assertMoney("30.00", result.getCardPayments().get(0).getPointRedemptionAmount());
  }

  // ─── A sale the rewards covered whole ───

  @Test
  void aSaleTheRewardsCoveredHasNoCardPayment() throws Exception {
    addHundredDollarItem();
    enqueue(rewardsPartial("ATT-1", "100.00").replace("Partial", "Success"));

    SettlementResult result = session.settle().get();

    assertTrue(result.getCardPayments().isEmpty());
    assertEquals(1, result.getPointRedemptions().size());
    assertMoney("0", result.getCardAmountCharged());
    assertMoney("100.00", result.getPointRedemptionAmount());
    assertEquals("ATT-1", result.getPoiTransactionId(), "its single reference is the rewards'");
    OriginalSaleRecord record = result.toOriginalSaleRecord(null);
    assertTrue(record.getCardPayments().isEmpty());
    assertNull(record.getCardPoiTransactionId());
    assertEquals(1, record.getPointRedemptions().size());
    assertThrows(
        NullPointerException.class,
        () -> RefundAllocation.card(new BigDecimal("10.00"), record),
        "a card refund helper must not refund the rewards");
    RefundAllocation rewards = RefundAllocation.pointRedemption(new BigDecimal("10.00"), record);
    assertEquals("ATT-1", rewards.getOriginalPoiTransactionId());
  }

  @Test
  void aCardReferenceEqualToARewardsPaymentIsReadAsTheRewards() {
    OriginalSaleRecord record =
        OriginalSaleRecord.builder()
            .cardPoiTransactionId("ATT-1")
            .addPointRedemption(PointRedemptionRecord.payment("ATT-1", null, null))
            .build();

    assertTrue(record.getCardPayments().isEmpty());
    assertNull(record.getCardPoiTransactionId());
    assertTrue(record.hasMovement());
    assertTrue(
        record.sharesMovementWith(
            OriginalSaleRecord.builder().cardPoiTransactionId("ATT-1").build()));
  }

  @Test
  void aPriorSalesVoidReversesItsRewardsPayment() throws Exception {
    OriginalSaleRecord record =
        OriginalSaleRecord.builder()
            .addCardPayment(
                CardPaymentRecord.builder()
                    .poiTransactionId("POI-PAY-1")
                    .amount(new BigDecimal("60.00"))
                    .build())
            .addPointRedemption(
                PointRedemptionRecord.payment("ATT-1", null, new BigDecimal("40.00")))
            .build();
    enqueue(reversalOk("POI-REV-1", 60.00), TerminalShopperSessionTest.REVERSAL_OK);

    VoidResult result = session.voidTransaction(record).get();

    assertEquals(List.of("POI-PAY-1", "ATT-1"), reversed(drainRequests()));
    assertTender(
        result.getReversedAmountByTender().get(1),
        TenderType.POINT_REDEMPTION,
        "ATT-1",
        "40.00"); // the reversal echoed no amount: the record's
  }

  // ─── Unified point redemption: the explicit redemption and points taken as payments ───

  private static String loyaltyRefundOk(String poiTxn, String monetary) {
    return "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
        + "\"Response\":{\"Result\":\"Success\"},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + poiTxn
        + "\",\"TimeStamp\":\"2026-11-25T11:00:00Z\"}}"
        + (monetary == null
            ? ""
            : ",\"LoyaltyResult\":[{\"LoyaltyAmount\":{\"AmountValue\":"
                + monetary
                + ",\"LoyaltyUnit\":\"Monetary\"}}]")
        + "}}}";
  }

  /**
   * A RedemptionRefund's answer with the terminal's detail: {@code detailJson} Base64-encoded in
   * the AdditionalResponse, as the terminal sends {@code pointsRestored} and {@code
   * remainingRefundableAmount}.
   */
  private static String loyaltyRefundOk(String poiTxn, String monetary, String detailJson) {
    String additional =
        Base64.getEncoder().encodeToString(detailJson.getBytes(StandardCharsets.UTF_8));
    return loyaltyRefundOk(poiTxn, monetary)
        .replace(
            "\"Response\":{\"Result\":\"Success\"}",
            "\"Response\":{\"Result\":\"Success\",\"AdditionalResponse\":\"" + additional + "\"}");
  }

  private static List<String> loyaltyRefundTypes(List<SaleToPOIRequest> requests) {
    return requests.stream()
        .filter(request -> request.getLoyaltyRequest() != null)
        .map(
            request ->
                request
                    .getLoyaltyRequest()
                    .getLoyaltyTransaction()
                    .getLoyaltyTransactionType()
                    .toValue())
        .collect(Collectors.toList());
  }

  private static OriginalSaleRecord cardAndRedemption(BigDecimal redemptionAmount) {
    return OriginalSaleRecord.builder()
        .addCardPayment(
            CardPaymentRecord.builder()
                .poiTransactionId("POI-PAY-1")
                .amount(new BigDecimal("60.00"))
                .build())
        .redemptionPoiTransactionId("RD-1")
        .redemptionAmount(redemptionAmount)
        .memberId("M-1")
        .build();
  }

  @Test
  void theExplicitRedemptionIsAPointRedemptionTenderInAVoid() throws Exception {
    enqueue(reversalOk("POI-REV-1", 60.00), loyaltyRefundOk("POI-LR-1", "10.00"));

    VoidResult result = session.voidTransaction(cardAndRedemption(null)).get();

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(List.of("POI-PAY-1"), reversed(requests));
    assertEquals(List.of("RedemptionRefund"), loyaltyRefundTypes(requests));
    assertNull(
        loyaltyTotalAmount(
            requests.stream()
                .filter(request -> request.getLoyaltyRequest() != null)
                .findFirst()
                .get()),
        "a void reverses the whole redemption and sends no amount");
    assertEquals(2, result.getReversedAmountByTender().size());
    assertTender(result.getReversedAmountByTender().get(0), TenderType.CARD, "POI-PAY-1", "60.00");
    assertTender(
        result.getReversedAmountByTender().get(1), TenderType.POINT_REDEMPTION, "RD-1", "10.00");
    assertMoney("70.00", result.getReversedAmount());
    assertEquals(1, result.getPointRedemptionReversals().size());
    TenderMovement redemption = result.getPointRedemptionReversals().get(0);
    assertEquals("RD-1", redemption.getOriginalPoiTransactionId());
    assertEquals("POI-LR-1", redemption.getPoiTransactionId());
    assertMoney("10.00", redemption.getAmount());
  }

  @Test
  void aVoidReportsThePointsTheRedemptionRefundRestored() throws Exception {
    enqueue(
        reversalOk("POI-REV-1", 60.00),
        loyaltyRefundOk(
            "POI-LR-1", "10.00", "{\"pointsRestored\":1000,\"remainingRefundableAmount\":0.00}"));

    VoidResult result = session.voidTransaction(cardAndRedemption(null)).get();

    TenderMovement redemption = result.getPointRedemptionReversals().get(0);
    assertEquals(Integer.valueOf(1000), redemption.getPointsRestored());
    assertMoney("0.00", redemption.getRemainingRefundableAmount());
    assertEquals(0, result.getPointsReversed(), "the void's points are the award's, not these");
    assertNull(result.getCardReversals().get(0).getPointsRestored());
  }

  @Test
  void anUnreportedLoyaltyReversalCountsTheRecordedAmount() throws Exception {
    enqueue(reversalOk("POI-REV-1", 60.00), loyaltyRefundOk("POI-LR-1", null));

    VoidResult result = session.voidTransaction(cardAndRedemption(new BigDecimal("12.50"))).get();

    assertTender(
        result.getReversedAmountByTender().get(1), TenderType.POINT_REDEMPTION, "RD-1", "12.50");
    assertMoney("72.50", result.getReversedAmount());
  }

  @Test
  void theSourceReachesBeforeStepAndAPaymentRedemptionAbortsByDefault() throws Exception {
    OriginalSaleRecord record =
        OriginalSaleRecord.builder()
            .addPointRedemption(
                PointRedemptionRecord.payment("ATT-1", null, new BigDecimal("40.00")))
            .redemptionPoiTransactionId("RD-1")
            .memberId("M-1")
            .build();
    // the payment redemption's reversal fails: no handler, so the void aborts and the loyalty
    // redemption is never sent
    enqueue(
        "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
            + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnreachableHost\"}}}}");
    List<String> contexts = new ArrayList<>();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .voidTransaction(record)
                    .beforeStep(
                        ctx -> contexts.add(ctx.getStep() + " " + ctx.getPointRedemptionSource()))
                    .get());

    assertEquals(List.of("REDEMPTION PAYMENT"), contexts);
    assertTrue(
        failure.getError().getMessage().contains("Reversal"), failure.getError().getMessage());
    assertTrue(loyaltyRefundTypes(drainRequests()).isEmpty(), "aborted before the loyalty leg");
  }

  @Test
  void aReversedPaymentRedemptionNamesItsSource() throws Exception {
    settleRewardsThenCard();
    drainRequests();
    enqueue(
        reversalOk("POI-REV-1", 60.00),
        "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
            + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnreachableHost\"}}}}");

    SessionException failure =
        assertThrows(SessionException.class, () -> session.voidTransaction().get());

    // the card was reversed; the payment redemption is the money leg still standing
    assertEquals(
        List.of(ReversalStep.CARD),
        failure.getError().getReversedMovements().stream()
            .map(ReversedMovement::getStep)
            .collect(Collectors.toList()));
    assertNull(failure.getError().getReversedMovements().get(0).getPointRedemptionSource());
    drainRequests();
    // a half-reversed sale refuses a refund
    assertThrows(SessionException.class, () -> session.refund().get());
  }

  private static Double loyaltyTotalAmount(SaleToPOIRequest request) {
    return request.getLoyaltyRequest().getLoyaltyTransaction().getTotalAmount();
  }

  private SettlementResult settleReturnOf(String amount, RefundAllocation allocation) {
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal(amount)));
    return session.settle(SettlementOptions.builder().addRefund(allocation).build()).get();
  }

  @Test
  void aPartialLoyaltyRedemptionRefundSendsItsAmountAndTheTerminalDecides() throws Exception {
    // the record knows the redemption is 40.00; the SDK no longer refuses 20.00 of it
    RefundAllocation allocation =
        RefundAllocation.pointRedemption(
            new BigDecimal("20.00"),
            PointRedemptionRecord.loyalty("RD-1", null, new BigDecimal("40.00"), "M-1"));
    enqueue(loyaltyRefundOk("POI-LR-1", "20.00"));

    SettlementResult result = settleReturnOf("20.00", allocation);

    SaleToPOIRequest request = drainRequests().get(0);
    assertMoney("20.00", loyaltyTotalAmount(request));
    assertEquals("USD", request.getLoyaltyRequest().getLoyaltyTransaction().getCurrency());
    assertMoney("20.00", result.getPointRedemptionRefundedAmount());
    SettlementMovement movement = result.getMovements().get(0);
    assertNull(movement.getPoints(), "the terminal reported no points restored: not known, not 0");
    assertNull(
        movement.getRemainingRefundableAmount(), "the terminal reported no remaining amount");
  }

  @Test
  void aMalformedRedemptionRefundDetailIsNotKnown() throws Exception {
    RefundAllocation allocation =
        RefundAllocation.pointRedemption(
            new BigDecimal("2.00"),
            PointRedemptionRecord.loyalty("RD-1", null, new BigDecimal("3.50"), "M-1"));
    enqueue(
        loyaltyRefundOk(
            "POI-LR-1", "2.00", "{\"pointsRestored\":2.5,\"remainingRefundableAmount\":\"1.50\"}"));

    SettlementMovement movement = settleReturnOf("2.00", allocation).getMovements().get(0);

    assertNull(movement.getPoints());
    assertNull(movement.getRemainingRefundableAmount());
    assertMoney("2.00", movement.getAmount());
  }

  @Test
  void aPartialLoyaltyRedemptionRefundReportsThePointsRestoredAndWhatIsLeft() throws Exception {
    RefundAllocation allocation =
        RefundAllocation.pointRedemption(
            new BigDecimal("2.00"),
            PointRedemptionRecord.loyalty("RD-1", null, new BigDecimal("3.50"), "M-1"));
    enqueue(
        loyaltyRefundOk(
            "POI-LR-1", "2.00", "{\"pointsRestored\":200,\"remainingRefundableAmount\":1.50}"));

    SettlementResult result = settleReturnOf("2.00", allocation);

    SettlementMovement movement = result.getMovements().get(0);
    assertEquals(SettlementStep.POINT_REDEMPTION_REFUND, movement.getStep());
    assertMoney("2.00", movement.getAmount());
    assertEquals(Integer.valueOf(200), movement.getPoints());
    assertMoney("1.50", movement.getRemainingRefundableAmount());
  }

  @Test
  void aTerminalRefusingAPartialLoyaltyRefundFailsItWithNothingCounted() {
    enqueue(
        "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
            + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"NotAllowed\"}}}}");
    List<SettlementMovement> committed = new ArrayList<>();
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal("20.00")));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(
                        SettlementOptions.builder()
                            .addRefund(
                                RefundAllocation.pointRedemption(
                                    new BigDecimal("20.00"),
                                    PointRedemptionRecord.loyalty(
                                        "RD-1", null, new BigDecimal("40.00"), "M-1")))
                            .build())
                    .onMovement(committed::add)
                    .get());

    assertTrue(committed.isEmpty(), "a refused refund moved nothing");
    assertNotEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
  }

  @Test
  void aPointsPaymentRefundReturningMoreThanAllocatedFailsWithTheRefundCommitted() {
    // the BILT program returns every point left once a refund passes the card part: $1 asked,
    // $25 back
    enqueue(refundOk("POI-REF-1", 25.00, ""));
    List<SettlementMovement> committed = new ArrayList<>();
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal("1.00")));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(
                        SettlementOptions.builder()
                            .addRefund(
                                RefundAllocation.pointRedemption(
                                    new BigDecimal("1.00"),
                                    PointRedemptionRecord.payment(
                                        "ATT-1", null, new BigDecimal("25.00"))))
                            .build())
                    .onMovement(committed::add)
                    .get());

    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertEquals(1, committed.size());
    assertEquals(SettlementStep.POINT_REDEMPTION_REFUND, committed.get(0).getStep());
    assertMoney("25.00", committed.get(0).getAmount());
  }

  @Test
  void aLoyaltyRedemptionAllocationSendsARedemptionRefund() throws Exception {
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal("40.00")));
    enqueue(loyaltyRefundOk("POI-LR-1", "40.00"));

    SettlementResult result =
        session
            .settle(
                SettlementOptions.builder()
                    .addRefund(
                        RefundAllocation.pointRedemption(
                            new BigDecimal("40.00"),
                            PointRedemptionRecord.loyalty(
                                "RD-1", null, new BigDecimal("40.00"), "M-1")))
                    .build())
            .get();

    assertEquals(List.of("RedemptionRefund"), loyaltyRefundTypes(drainRequests()));
    assertEquals(SettlementStep.POINT_REDEMPTION_REFUND, result.getMovements().get(0).getStep());
    assertMoney("40.00", result.getPointRedemptionRefundedAmount());
    assertMoney("40.00", result.getLoyaltyRefundedAmount());
    assertMoney("0", result.getCardRefundedAmount());
  }

  @Test
  void anOlderTerminalReversingTheWholeRedemptionFailsWithTheReversalCommitted() throws Exception {
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal("20.00")));
    // the raw overload does not know the redemption's amount; the terminal reverses all 40
    enqueue(loyaltyRefundOk("POI-LR-1", "40.00"));
    List<SettlementMovement> committed = new ArrayList<>();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(
                        SettlementOptions.builder()
                            .addRefund(
                                RefundAllocation.pointRedemption(
                                    new BigDecimal("20.00"), "RD-1", null, "M-1"))
                            .build())
                    .onMovement(committed::add)
                    .get());

    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertEquals(1, committed.size(), "the reversal moved points and stays committed");
    assertMoney("40.00", committed.get(0).getAmount());
    assertMoney("20.00", loyaltyTotalAmount(drainRequests().get(0)));
  }

  @Test
  void anUnreportedLoyaltyRedemptionRefundCountsTheAllocationWithAWarning() throws Exception {
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal("20.00")));
    enqueue(loyaltyRefundOk("POI-LR-1", null));

    SettlementResult result =
        session
            .settle(
                SettlementOptions.builder()
                    .addRefund(
                        RefundAllocation.pointRedemption(
                            new BigDecimal("20.00"), "RD-1", null, "M-1"))
                    .build())
            .get();

    assertMoney("20.00", result.getPointRedemptionRefundedAmount());
    assertTrue(
        result.getWarnings().stream().anyMatch(warning -> warning.contains("RD-1")),
        result.getWarnings().toString());
  }

  @Test
  void aDeclinedRedemptionRefundFailsTheAllocationAndCountsNothing() throws Exception {
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal("15.00")));
    // a payment redemption refunded against a reference the terminal does not know as one
    enqueue(
        "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
            + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"NotFound\"}}}}");
    List<SettlementMovement> committed = new ArrayList<>();

    assertThrows(
        SessionException.class,
        () ->
            session
                .settle(
                    SettlementOptions.builder()
                        .addRefund(
                            RefundAllocation.pointRedemption(
                                new BigDecimal("15.00"),
                                PointRedemptionRecord.payment("RD-1", null, null)))
                        .build())
                .onMovement(committed::add)
                .get());

    assertTrue(committed.isEmpty());
  }

  @Test
  void pointsInsideACardPaymentAreRefundedWithTheCard() throws Exception {
    addHundredDollarItem();
    enqueue(card("Success", "POI-PAY-1", 100.00, "pointRedemptionAmount=25.00"));
    OriginalSaleRecord record = session.settle().get().toOriginalSaleRecord("M-1");
    drainRequests();

    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () -> RefundAllocation.pointRedemption(new BigDecimal("10.00"), record));
    assertTrue(refused.getMessage().contains("RefundAllocation.card"), refused.getMessage());

    session.basket().clear();
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal("10.00")));
    enqueue(refundOk("POI-REF-1", 10.00, "pointRedemptionAmount=4.00"));
    SettlementResult refund =
        session
            .settle(
                SettlementOptions.builder()
                    .addRefund(RefundAllocation.card(new BigDecimal("10.00"), record))
                    .build())
            .get();

    assertMoney("6.00", refund.getCardRefundedAmount());
    assertMoney("4.00", refund.getPointRedemptionRefundedAmount());
    assertMoney("4.00", refund.getLoyaltyRefundedAmount());
  }

  @Test
  void aRecordBuiltFromTheOldRedemptionFieldsListsALoyaltyRedemption() {
    OriginalSaleRecord record =
        OriginalSaleRecord.builder()
            .redemptionPoiTransactionId("RD-1")
            .redemptionPoiTransactionTimestamp(Instant.parse("2026-11-25T10:00:00Z"))
            .memberId("M-1")
            .build();

    assertEquals(
        List.of(
            PointRedemptionRecord.loyalty(
                "RD-1", Instant.parse("2026-11-25T10:00:00Z"), null, "M-1")),
        record.getPointRedemptions());
    RefundAllocation allocation = RefundAllocation.pointRedemption(new BigDecimal("5.00"), record);
    assertEquals(PointRedemptionSource.LOYALTY, allocation.getPointRedemptionSource());
    assertNull(allocation.getPointRedemptionAmount(), "unknown: checked after sending");

    // added as a record, a loyalty redemption fills the same fields
    OriginalSaleRecord rebuilt =
        OriginalSaleRecord.builder()
            .addPointRedemption(
                PointRedemptionRecord.loyalty("RD-1", null, new BigDecimal("8.00"), "M-1"))
            .build();
    assertEquals("RD-1", rebuilt.getRedemptionPoiTransactionId());
    assertMoney("8.00", rebuilt.getRedemptionAmount());
    assertEquals("M-1", rebuilt.getMemberId());
  }

  @Test
  void twoRefundsOfTheSameRedemptionInOneSettlementAreRefused() {
    PointRedemptionRecord redemption = PointRedemptionRecord.payment("ATT-1", null, null);

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                SettlementOptions.builder()
                    .addRefund(RefundAllocation.pointRedemption(new BigDecimal("5.00"), redemption))
                    .addRefund(RefundAllocation.pointRedemption(new BigDecimal("3.00"), redemption))
                    .build());

    assertTrue(refused.getMessage().contains("ATT-1"), refused.getMessage());
  }

  @Test
  void onErrorSeesWhichKindOfRedemptionFailed() throws Exception {
    OriginalSaleRecord record =
        OriginalSaleRecord.builder()
            .addPointRedemption(
                PointRedemptionRecord.payment("ATT-1", null, new BigDecimal("40.00")))
            .redemptionPoiTransactionId("RD-1")
            .memberId("M-1")
            .build();
    enqueue(
        "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
            + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnreachableHost\"}}}}",
        "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
            + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnreachableHost\"}}}}");
    List<String> seen = new ArrayList<>();

    // skipping a money leg leaves the void incomplete, so it ends in an error
    assertThrows(
        SessionException.class,
        () ->
            session
                .voidTransaction(record)
                .onError(
                    (step, error) -> {
                      // the final notice of the incomplete void has no step
                      if (step != null) {
                        seen.add(step + " " + error.getPointRedemptionSource());
                      }
                      return ReversalDecision.SKIP;
                    })
                .get());

    assertEquals(List.of("REDEMPTION PAYMENT", "REDEMPTION LOYALTY"), seen);
  }

  @Test
  void aRefundWarningSurvivesARetriedSettlement() throws Exception {
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal("30.00")));
    SettlementOptions options =
        SettlementOptions.builder()
            .addRefund(
                RefundAllocation.pointRedemption(new BigDecimal("20.00"), "RD-1", null, "M-1"))
            .addRefund(RefundAllocation.card(new BigDecimal("10.00"), "POI-PAY-1", null))
            .build();
    // the loyalty refund commits with no amount reported; the card refund then fails
    enqueue(
        loyaltyRefundOk("POI-LR-1", null),
        "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
            + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnreachableHost\"}}}}");
    assertThrows(SessionException.class, () -> session.settle(options).get());
    drainRequests();

    enqueue(refundOk("POI-REF-1", 10.00, ""));
    SettlementResult result = session.settle(options).get();

    assertEquals(1, payments(drainRequests()).size(), "the committed loyalty refund is not resent");
    assertTrue(
        result.getWarnings().stream().anyMatch(warning -> warning.contains("RD-1")),
        result.getWarnings().toString());
    assertMoney("20.00", result.getPointRedemptionRefundedAmount());
  }

  // ─── Return settlements ───

  @Test
  void aPaymentRedemptionAllocationIsAPaymentRefundReportedAsPoints() throws Exception {
    session
        .basket()
        .addItem(BasketItem.returnItem("RET-1", "Returned item", 1, new BigDecimal("40.00")));
    enqueue(refundOk("POI-REF-1", 25.00, ""), refundOk("POI-REF-2", 15.00, ""));

    SettlementResult result =
        session
            .settle(
                SettlementOptions.builder()
                    .addRefund(RefundAllocation.card(new BigDecimal("25.00"), "POI-PAY-1", null))
                    .addRefund(
                        RefundAllocation.pointRedemption(
                            new BigDecimal("15.00"),
                            PointRedemptionRecord.payment("ATT-1", null, new BigDecimal("40.00"))))
                    .build())
            .get();

    assertMoney("25.00", result.getCardRefundedAmount());
    assertMoney("15.00", result.getPointRedemptionRefundedAmount());
    assertMoney("15.00", result.getLoyaltyRefundedAmount());
    assertEquals(SettlementStep.POINT_REDEMPTION_REFUND, result.getMovements().get(1).getStep());
    assertNull(result.getMovements().get(0).getPointRedemptionAmount());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(List.of("POI-PAY-1", "ATT-1"), refunded(requests));
    assertEquals(
        "Refund", requests.get(1).getPaymentRequest().getPaymentData().getPaymentType().toValue());
    assertMoney("15.00", amounts(requests.get(1)).getRequestedAmount());
  }

  @Test
  void aPointRedemptionRecordNeedsItsReferenceAndALoyaltyOneItsMember() {
    assertThrows(NullPointerException.class, () -> PointRedemptionRecord.payment(null, null, null));
    assertThrows(
        NullPointerException.class, () -> PointRedemptionRecord.loyalty("RD-1", null, null, null));
    assertNull(PointRedemptionRecord.payment("ATT-1", null, null).getMemberId());
    assertThrows(
        NullPointerException.class,
        () -> RefundAllocation.pointRedemption(new BigDecimal("1.00"), (String) null, null, "M-1"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RefundAllocation.pointRedemption(
                new BigDecimal("1.00"), OriginalSaleRecord.builder().build()));
  }
}
