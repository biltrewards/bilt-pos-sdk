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

import static org.junit.jupiter.api.Assertions.*;

import com.bilt.pos.nexo.client.BiltNexoTerminalClient;
import com.bilt.pos.nexo.model.NexoTerminalAPI;
import com.bilt.pos.nexo.model.SaleToPOIRequest;
import com.bilt.pos.session.basket.BasketItem;
import com.bilt.pos.session.settlement.OriginalSaleRecord;
import com.bilt.pos.session.storedvalue.StoredValueCard;
import com.bilt.pos.session.storedvalue.StoredValueOperationResult;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Refunds, voids and stored value operations whose answer is lost after the request was sent are
 * resolved by TransactionStatus (nexo §4.7.5.4) and never sent again under a new ServiceID before
 * the terminal reports the original not found.
 */
@Timeout(30)
class ReversalStatusRecoveryTest {

  private static final Instant ORIGINAL_TIME = Instant.parse("2026-07-20T10:00:00Z");

  private static final String REFUND_OK =
      "{\"PaymentResponse\":{\"Response\":{\"Result\":\"Success\"},"
          + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-REF-1\","
          + "\"TimeStamp\":\"2026-07-20T10:00:05Z\"}},"
          + "\"PaymentResult\":{\"AmountsResp\":{\"Currency\":\"USD\","
          + "\"AuthorizedAmount\":15.0}}}}";
  private static final String REVERSAL_OK =
      "{\"ReversalResponse\":{\"Response\":{\"Result\":\"Success\"},"
          + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-REV-1\","
          + "\"TimeStamp\":\"2026-07-20T10:00:05Z\"}}}}";
  private static final String LOYALTY_REFUND_OK =
      "{\"LoyaltyResponse\":{\"Response\":{\"Result\":\"Success\"},"
          + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-AWD-REF-1\","
          + "\"TimeStamp\":\"2026-07-20T10:00:05Z\"}}}}";
  private static final String STORED_VALUE_LOAD_OK =
      "{\"StoredValueResponse\":{\"Response\":{\"Result\":\"Success\"},"
          + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-SV-LOAD-1\","
          + "\"TimeStamp\":\"2026-07-20T10:00:05Z\"}},"
          + "\"StoredValueResult\":[{\"StoredValueTransactionType\":\"Load\","
          + "\"ItemAmount\":10.0,\"Currency\":\"USD\"}]}}";
  private static final String STATUS_IN_PROGRESS =
      "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"InProgress\"}}}}";
  private static final String STATUS_NOT_FOUND =
      "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"NotFound\"}}}}";

  private final ObjectMapper mapper =
      new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

  private MockWebServer server;

  @BeforeEach
  void setUp() throws Exception {
    server = new MockWebServer();
    server.setDispatcher(TerminalShopperSessionTest.adminAnsweringDispatcher());
    server.start();
  }

  @AfterEach
  void tearDown() throws Exception {
    server.shutdown();
  }

  private TerminalShopperSession session() throws Exception {
    TerminalShopperSession session =
        TerminalShopperSession.builder()
            .client(
                BiltNexoTerminalClient.builder()
                    .endpoint(server.url("/nexo").toString())
                    .readTimeout(Duration.ofSeconds(1))
                    .disableRecoveryOnNetworkError()
                    .build())
            .saleId("POS-LANE-3")
            .poiId("VictaLane-275839164")
            .currency("USD")
            .autoDisplay(false)
            .start()
            .get();
    server.takeRequest(5, TimeUnit.SECONDS); // the session-start Admin request
    return session;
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

  /** The terminal reads the request but answers after the read timeout: the answer is lost. */
  private void loseTheAnswer() {
    server.enqueue(new MockResponse().setBodyDelay(3, TimeUnit.SECONDS).setBody("{}"));
  }

  private void answer(String body) {
    server.enqueue(new MockResponse().setBody("{\"SaleToPOIResponse\":" + body + "}"));
  }

  private void answerStatus(String category, String repeatedBody) {
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
                    + "\"Response\":{\"Result\":\"Success\"},"
                    + "\"RepeatedMessageResponse\":{"
                    + "\"MessageHeader\":{\"MessageCategory\":\""
                    + category
                    + "\"},"
                    + "\"RepeatedResponseMessageBody\":"
                    + repeatedBody
                    + "}}}}"));
  }

  private static String serviceId(SaleToPOIRequest request) {
    return request.getMessageHeader().getServiceID();
  }

  private static void assertStatusOf(SaleToPOIRequest original, SaleToPOIRequest status) {
    assertNotNull(status.getTransactionStatusRequest(), "expected a TransactionStatus request");
    assertEquals(
        serviceId(original),
        status.getTransactionStatusRequest().getMessageReference().getServiceID());
    assertEquals(
        original.getMessageHeader().getMessageCategory(),
        status.getTransactionStatusRequest().getMessageReference().getMessageCategory());
    assertEquals(
        "POS-LANE-3", status.getTransactionStatusRequest().getMessageReference().getSaleID());
  }

  @Test
  void aLinkedCardRefundWhoseAnswerIsLostIsRecoveredWithoutASecondRefund() throws Exception {
    TerminalShopperSession session = session();
    session.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, new BigDecimal("100.00")));
    answer(REFUND_OK.replace("POI-REF-1", "POI-PAY-1").replace("15.0", "100.0"));
    session.settle().get();
    drainRequests();
    loseTheAnswer();
    answerStatus("Payment", REFUND_OK);
    List<SessionError> errors = new ArrayList<>();

    RefundResult result =
        session
            .refund(new BigDecimal("15.00"))
            .onError(
                (step, error) -> {
                  errors.add(error);
                  return ReversalDecision.RETRY;
                })
            .get();

    assertEquals("POI-REF-1", result.getPoiTransactionId());
    assertEquals(List.of(), errors, "a recovered refund is not a failure");
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size(), "no second refund request: " + requests);
    assertNotNull(requests.get(0).getPaymentRequest());
    assertStatusOf(requests.get(0), requests.get(1));
  }

  @Test
  void anUnlinkedRefundNotFoundGoesToTheDeciderAndOnlyItsRetrySendsANewRefund() throws Exception {
    TerminalShopperSession session = session();
    loseTheAnswer();
    server.enqueue(new MockResponse().setBody(STATUS_NOT_FOUND));
    answer(REFUND_OK);
    List<SessionError> errors = new ArrayList<>();
    List<String> beforeStepIds = new ArrayList<>();

    RefundResult result =
        session
            .refundUnlinked(new BigDecimal("15.00"))
            .beforeStep(context -> beforeStepIds.add(context.getServiceId()))
            .onError(
                (step, error) -> {
                  errors.add(error);
                  return ReversalDecision.RETRY;
                })
            .get();

    assertTrue(result.isSuccess());
    assertEquals(1, errors.size());
    assertEquals(SessionErrorCode.TIMEOUT, errors.get(0).getCode());
    assertTrue(errors.get(0).getMessage().contains("not found"), errors.get(0).getMessage());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size());
    assertNotNull(requests.get(0).getPaymentRequest());
    assertStatusOf(requests.get(0), requests.get(1));
    assertNotNull(requests.get(2).getPaymentRequest());
    assertNotEquals(serviceId(requests.get(0)), serviceId(requests.get(2)));
    assertEquals(List.of(serviceId(requests.get(0)), serviceId(requests.get(2))), beforeStepIds);
  }

  @Test
  void aRefundRefusedAsARepeatedMessageIsRecoveredWithoutASecondRefund() throws Exception {
    TerminalShopperSession session = session();
    answer(
        "{\"PaymentResponse\":{\"Response\":{\"Result\":\"Failure\","
            + "\"ErrorCondition\":\"MessageFormat\","
            + "\"AdditionalResponse\":\"Repeated Message: ServiceID - X\"}}}");
    answerStatus("Payment", REFUND_OK);
    List<SessionError> errors = new ArrayList<>();

    RefundResult result =
        session
            .refundUnlinked(new BigDecimal("15.00"))
            .onError(
                (step, error) -> {
                  errors.add(error);
                  return ReversalDecision.RETRY;
                })
            .get();

    assertEquals("POI-REF-1", result.getPoiTransactionId());
    assertEquals(List.of(), errors);
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size(), "no second refund request: " + requests);
    assertNotNull(requests.get(0).getPaymentRequest());
    assertStatusOf(requests.get(0), requests.get(1));
  }

  @Test
  void anUnlinkedRefundNotFoundAbortsUnderTheDefaultPolicyWithoutASecondRefund() throws Exception {
    TerminalShopperSession session = session();
    loseTheAnswer();
    server.enqueue(new MockResponse().setBody(STATUS_NOT_FOUND));

    SessionException failure =
        assertThrows(
            SessionException.class, () -> session.refundUnlinked(new BigDecimal("15.00")).get());

    assertEquals(SessionErrorCode.TIMEOUT, failure.getError().getCode());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size());
    assertNotNull(requests.get(0).getPaymentRequest());
    assertStatusOf(requests.get(0), requests.get(1));
  }

  @Test
  void aVoidReversalInProgressIsPolledUntilTheTerminalAnswers() throws Exception {
    TerminalShopperSession session = session();
    loseTheAnswer();
    server.enqueue(new MockResponse().setBody(STATUS_IN_PROGRESS));
    answerStatus("Reversal", REVERSAL_OK);
    List<SessionError> errors = new ArrayList<>();

    VoidResult result =
        session
            .voidTransaction(
                OriginalSaleRecord.builder()
                    .cardPoiTransactionId("POI-CARD-9")
                    .cardPoiTransactionTimestamp(ORIGINAL_TIME)
                    .build())
            .onError(
                (step, error) -> {
                  errors.add(error);
                  return ReversalDecision.RETRY;
                })
            .get();

    assertEquals("POI-REV-1", result.getPoiTransactionId());
    assertEquals(List.of(), errors);
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size(), "no second reversal request: " + requests);
    assertNotNull(requests.get(0).getReversalRequest());
    assertStatusOf(requests.get(0), requests.get(1));
    assertStatusOf(requests.get(0), requests.get(2));
    assertEquals(serviceId(requests.get(0)), result.getServiceId());
  }

  @Test
  void aLoyaltyRefundLeftUnresolvedIsRetriedByStatusNotResent() throws Exception {
    TerminalShopperSession session = session();
    loseTheAnswer();
    loseTheAnswer(); // the status exchange fails too
    answerStatus("Loyalty", LOYALTY_REFUND_OK);
    List<SessionError> errors = new ArrayList<>();
    List<String> beforeStepIds = new ArrayList<>();

    VoidResult result =
        session
            .voidTransaction(
                OriginalSaleRecord.builder()
                    .awardPoiTransactionId("POI-AWD-9")
                    .awardPoiTransactionTimestamp(ORIGINAL_TIME)
                    .memberId("M-1")
                    .build())
            .beforeStep(context -> beforeStepIds.add(context.getServiceId()))
            .onError(
                (step, error) -> {
                  errors.add(error);
                  return ReversalDecision.RETRY;
                })
            .get();

    assertTrue(result.isSuccess());
    assertEquals(1, errors.size());
    assertTrue(
        errors.get(0).getMessage().contains("outcome is unknown"), errors.get(0).getMessage());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size(), "no second loyalty request: " + requests);
    assertNotNull(requests.get(0).getLoyaltyRequest());
    assertStatusOf(requests.get(0), requests.get(1));
    assertStatusOf(requests.get(0), requests.get(2));
    assertEquals(
        List.of(serviceId(requests.get(0))), beforeStepIds, "the retry sends no new request");
  }

  @Test
  void aLoyaltyLegWhoseOutcomeIsUnknownIsNeverSkipped() throws Exception {
    TerminalShopperSession session = session();
    answer(REVERSAL_OK);
    loseTheAnswer();
    loseTheAnswer(); // the status exchange fails too
    List<ReversalStep> failedSteps = new ArrayList<>();

    // the register asks to skip, as the default policy does for a loyalty leg beside a money leg
    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .voidTransaction(
                        OriginalSaleRecord.builder()
                            .cardPoiTransactionId("POI-CARD-9")
                            .cardPoiTransactionTimestamp(ORIGINAL_TIME)
                            .awardPoiTransactionId("POI-AWD-9")
                            .awardPoiTransactionTimestamp(ORIGINAL_TIME)
                            .memberId("M-1")
                            .build())
                    .onError(
                        (step, error) -> {
                          if (step != null) { // null is the flow's final failure
                            failedSteps.add(step);
                          }
                          return ReversalDecision.SKIP;
                        })
                    .get());

    assertEquals(List.of(ReversalStep.AWARD), failedSteps);
    assertTrue(
        failure.getError().getMessage().contains("outcome is unknown"),
        failure.getError().getMessage());
    assertEquals(
        1, failure.getError().getReversedMovements().size(), "the card leg stands reversed");
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size());
    assertNotNull(requests.get(0).getReversalRequest());
    assertNotNull(requests.get(1).getLoyaltyRequest());
    assertStatusOf(requests.get(1), requests.get(2));
  }

  @Test
  void aStoredValueLoadWhoseAnswerIsLostIsRecoveredWithoutASecondLoad() throws Exception {
    TerminalShopperSession session = session();
    loseTheAnswer();
    answerStatus("StoredValue", STORED_VALUE_LOAD_OK);

    StoredValueOperationResult result =
        session.storedValueLoad(StoredValueCard.number("GC-1"), new BigDecimal("10.00")).get();

    assertEquals("POI-SV-LOAD-1", result.getPoiTransactionId());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size(), "no second stored value request: " + requests);
    assertNotNull(requests.get(0).getStoredValueRequest());
    assertStatusOf(requests.get(0), requests.get(1));
  }

  @Test
  void aStoredValueLoadNotFoundFailsWithoutASecondLoad() throws Exception {
    TerminalShopperSession session = session();
    loseTheAnswer();
    server.enqueue(new MockResponse().setBody(STATUS_NOT_FOUND));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .storedValueLoad(StoredValueCard.number("GC-1"), new BigDecimal("10.00"))
                    .get());

    assertEquals(SessionErrorCode.TIMEOUT, failure.getError().getCode());
    assertEquals(2, drainRequests().size());
  }

  @Test
  void aRefusedRefundIsNotResolvedByStatus() throws Exception {
    TerminalShopperSession session = session();
    answer(
        "{\"PaymentResponse\":{\"Response\":{\"Result\":\"Failure\","
            + "\"ErrorCondition\":\"Refusal\"}}}");

    assertThrows(
        SessionException.class, () -> session.refundUnlinked(new BigDecimal("15.00")).get());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(1, requests.size(), "an answered request needs no TransactionStatus");
  }
}
