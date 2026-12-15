package com.bilt.pos.session;

import static org.junit.jupiter.api.Assertions.*;

import com.bilt.pos.nexo.client.BiltNexoTerminalClient;
import com.bilt.pos.nexo.model.LoyaltyHandlingEnum;
import com.bilt.pos.nexo.model.MessageCategoryType;
import com.bilt.pos.nexo.model.MessageReference;
import com.bilt.pos.nexo.model.NexoTerminalAPI;
import com.bilt.pos.nexo.model.SaleToPOIRequest;
import com.bilt.pos.nexo.model.TransactionConditions;
import com.bilt.pos.nexo.model.TransactionIdentificationType;
import com.bilt.pos.session.basket.Basket;
import com.bilt.pos.session.basket.BasketItem;
import com.bilt.pos.session.identity.Member;
import com.bilt.pos.session.settlement.AbandonedSettlementRecord;
import com.bilt.pos.session.settlement.ExternalPayment;
import com.bilt.pos.session.settlement.OriginalSaleRecord;
import com.bilt.pos.session.settlement.RefundAllocation;
import com.bilt.pos.session.settlement.SettlementFailure;
import com.bilt.pos.session.settlement.SettlementLoyalty;
import com.bilt.pos.session.settlement.SettlementMovement;
import com.bilt.pos.session.settlement.SettlementOptions;
import com.bilt.pos.session.settlement.SettlementRecovery;
import com.bilt.pos.session.settlement.SettlementResult;
import com.bilt.pos.session.settlement.SettlementStep;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TerminalShopperSessionPaymentTest {

  private static final java.time.Instant ORIGINAL_TIME =
      java.time.Instant.parse("2026-07-20T10:00:00Z");
  private static final String PRIOR_CARD_POI_TXN = "POI-CARD-9";
  private static final String PRIOR_STORED_VALUE_POI_TXN = "POI-SV-9";
  private static final String PRIOR_REBATE_POI_TXN = "POI-RB-9";
  private static final String PRIOR_REDEMPTION_POI_TXN = "POI-RD-9";

  private static final String REWARDS_B64 =
      java.util.Base64.getEncoder()
          .encodeToString(
              ("{\"rewards\":[{\"rewardRef\":\"rwd:RWD-44021\",\"type\":\"reward\","
                      + "\"name\":\"$10 Off Purchase\"}],\"rewardCount\":1}")
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8));

  private static final String IDENTIFY_OK =
      "{\"SaleToPOIResponse\":{\"CardAcquisitionResponse\":{"
          + "\"Response\":{\"Result\":\"Success\",\"AdditionalResponse\":\""
          + REWARDS_B64
          + "\"},"
          + "\"LoyaltyAccount\":[{\"LoyaltyAccountID\":{\"LoyaltyID\":\"98234\"},"
          + "\"LoyaltyBrand\":\"K-Club\"}]}}}";

  private static final String REBATE_OK =
      "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
          + "\"Response\":{\"Result\":\"Success\"},"
          + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-RB-1\","
          + "\"TimeStamp\":\"2026-07-20T10:00:01Z\"}},"
          + "\"LoyaltyResult\":[{\"Rebates\":{\"TotalRebate\":10.00,"
          + "\"RebateLabel\":\"Gold Member\","
          + "\"SaleItemRebate\":[{\"ItemID\":1,\"ProductCode\":\"SKU-1\","
          + "\"ItemAmount\":10.00,\"RebateLabel\":\"Gold: $10 off\"}]}}]}}}";

  private static final String REDEEM_OK =
      "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
          + "\"Response\":{\"Result\":\"Success\"},"
          + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-RD-1\","
          + "\"TimeStamp\":\"2026-07-20T10:00:02Z\"}},"
          + "\"LoyaltyResult\":[{\"CurrentBalance\":700,"
          + "\"LoyaltyAmount\":{\"AmountValue\":5.00,\"LoyaltyUnit\":\"Monetary\"}}]}}}";

  private static final String LOYALTY_REFUND_OK = TerminalShopperSessionTest.LOYALTY_REFUND_OK;

  private static final String AWARD_OK =
      "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
          + "\"Response\":{\"Result\":\"Success\","
          + "\"AdditionalResponse\":\"promotionalMessage=60+points+to+your+next+reward\"},"
          + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-AW-1\"}},"
          + "\"LoyaltyResult\":[{\"CurrentBalance\":789,"
          + "\"LoyaltyAmount\":{\"AmountValue\":89,\"LoyaltyUnit\":\"Point\"}}]}}}";

  private static String paymentOk(String poiTxn, double authorized) {
    return "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
        + "\"Response\":{\"Result\":\"Success\"},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + poiTxn
        + "\","
        + "\"TimeStamp\":\"2026-07-20T10:00:03Z\"}},"
        + "\"PaymentResult\":{"
        + "\"AmountsResp\":{\"Currency\":\"USD\",\"AuthorizedAmount\":"
        + authorized
        + "},"
        + "\"PaymentAcquirerData\":{\"ApprovalCode\":\"APPR7\","
        + "\"AcquirerTransactionID\":{\"TransactionID\":\"ACQ-1\"}},"
        + "\"PaymentInstrumentData\":{\"CardData\":{\"PaymentBrand\":\"Visa\"}}}}}}";
  }

  private static String transactionStatusPaymentOk(String poiTxn, double authorized) {
    return "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
        + "\"Response\":{\"Result\":\"Success\"},"
        + "\"RepeatedMessageResponse\":{"
        + "\"MessageHeader\":{\"MessageCategory\":\"Payment\"},"
        + "\"RepeatedResponseMessageBody\":{\"PaymentResponse\":{"
        + "\"Response\":{\"Result\":\"Success\"},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + poiTxn
        + "\","
        + "\"TimeStamp\":\"2026-07-20T10:00:03Z\"}},"
        + "\"PaymentResult\":{\"AmountsResp\":{"
        + "\"Currency\":\"USD\",\"AuthorizedAmount\":"
        + authorized
        + "}}"
        + "}}}}}}}";
  }

  private static final String TRANSACTION_STATUS_PAYMENT_DECLINED =
      "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
          + "\"Response\":{\"Result\":\"Success\"},"
          + "\"RepeatedMessageResponse\":{"
          + "\"MessageHeader\":{\"MessageCategory\":\"Payment\"},"
          + "\"RepeatedResponseMessageBody\":{\"PaymentResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\","
          + "\"ErrorCondition\":\"Refusal\"}}}}}}}}";

  private static final String TRANSACTION_STATUS_PAYMENT_ABORTED =
      "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
          + "\"Response\":{\"Result\":\"Success\"},"
          + "\"RepeatedMessageResponse\":{"
          + "\"MessageHeader\":{\"MessageCategory\":\"Payment\"},"
          + "\"RepeatedResponseMessageBody\":{\"PaymentResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\","
          + "\"ErrorCondition\":\"Aborted\"}}}}}}}}";

  private static final String TRANSACTION_STATUS_PAYMENT_WITHOUT_RESULT =
      "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
          + "\"Response\":{\"Result\":\"Success\"},"
          + "\"RepeatedMessageResponse\":{"
          + "\"MessageHeader\":{\"MessageCategory\":\"Payment\"},"
          + "\"RepeatedResponseMessageBody\":{\"PaymentResponse\":{}}}}}}";

  private static final String PAYMENT_DECLINED =
      "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"Refusal\"}}}}";

  private static final String TRANSACTION_STATUS_IN_PROGRESS =
      "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\","
          + "\"ErrorCondition\":\"InProgress\"}}}}";

  private static final String TRANSACTION_STATUS_NOT_FOUND =
      "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\","
          + "\"ErrorCondition\":\"NotFound\"}}}}";

  private static final String TRANSACTION_STATUS_WITHOUT_REPEATED_RESPONSE =
      "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
          + "\"Response\":{\"Result\":\"Success\"}}}}";

  private static final String REVERSAL_OK = TerminalShopperSessionTest.REVERSAL_OK;
  private static final String REVERSAL_UNREACHABLE =
      "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\","
          + "\"ErrorCondition\":\"UnreachableHost\"}}}}";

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

  /** Starts a session, answering and draining the session-start Admin exchange. */
  private TerminalShopperSession start(TerminalShopperSession.Builder builder) throws Exception {
    server.enqueue(new MockResponse().setBody(TerminalShopperSessionTest.ADMIN_OK));
    TerminalShopperSession started = builder.start().get();
    server.takeRequest(5, TimeUnit.SECONDS); // drain the session-start Admin request
    return started;
  }

  @AfterEach
  void tearDown() throws Exception {
    server.shutdown();
  }

  /** Identifies the member (consumes one enqueued response + one request). */
  private void identifyMember() throws Exception {
    identifyMember("98234");
  }

  /** Identifies a specific member from the reusable terminal fixture. */
  private void identifyMember(String memberId) throws Exception {
    server.enqueue(new MockResponse().setBody(IDENTIFY_OK.replace("98234", memberId)));
    session.identifyMember().executeSync();
    server.takeRequest(5, TimeUnit.SECONDS);
  }

  private void addHundredDollarItem() {
    session.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, new BigDecimal("100.00")));
  }

  private SaleToPOIRequest nextRequest() throws Exception {
    RecordedRequest recorded = server.takeRequest(5, TimeUnit.SECONDS);
    assertNotNull(recorded, "expected another terminal request");
    return mapper
        .readValue(recorded.getBody().readUtf8(), NexoTerminalAPI.class)
        .getSaleToPOIRequest();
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

  // ─── Laziness ───

  @Test
  void unexpectedFlowExceptionIsNotMaskedAsSuccess() {
    SettlementFlow flow =
        new SettlementFlow(
            f -> {
              throw new IllegalStateException("boom");
            });

    IllegalStateException first = assertThrows(IllegalStateException.class, flow::executeSync);

    // later accessors must rethrow the failure, never report success
    assertSame(first, assertThrows(IllegalStateException.class, flow::get));
    assertSame(first, assertThrows(IllegalStateException.class, flow::getOrNull));
  }

  @Test
  void throwingSuccessHandlerStaysLoudOnLaterAccessors() {
    SettlementFlow flow =
        new SettlementFlow(f -> SettlementResult.builder().success(true).build())
            .onSuccess(
                result -> {
                  throw new NullPointerException("register bug");
                });

    NullPointerException first = assertThrows(NullPointerException.class, flow::executeSync);

    // a throwing success handler is a bug like any other: later
    // accessors rethrow it instead of reporting a clean success
    assertSame(first, assertThrows(NullPointerException.class, flow::get));
    assertSame(first, assertThrows(NullPointerException.class, flow::getOrNull));
  }

  @Test
  void executeDeliversPreOrchestrationFailuresToOnError() {
    addHundredDollarItem();
    SettlementFlow flow = session.settle();
    AtomicReference<SessionError> seen = new AtomicReference<>();
    flow.onError(
        error -> {
          seen.set(error.getError());
          return SettlementRecovery.abort();
        });

    server.enqueue(new MockResponse().setBody(TerminalShopperSessionTest.ADMIN_OK));
    session.end().get(); // the session ends before the flow executes
    flow.executeSync(); // must not return silently

    assertNotNull(seen.get(), "a failure before the sequence starts must reach onError");
    assertEquals(SessionErrorCode.INVALID_STATE, seen.get().getCode());
    assertEquals(2, server.getRequestCount(), "only the session start and end may hit the wire");
  }

  @Test
  void executeDeliversAFailedStandingDrainToOnError() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED));
    assertThrows(SessionException.class, () -> session.settle().get());
    drainRequests();

    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // drain still fails
    AtomicReference<SessionError> seen = new AtomicReference<>();
    session
        .settle()
        .onError(
            error -> {
              seen.set(error.getError());
              return SettlementRecovery.abort();
            })
        .executeSync();

    assertNotNull(seen.get(), "a failed standing-movement drain must reach onError");
    assertTrue(seen.get().getMessage().contains("retry did not start"), seen.get().getMessage());
  }

  @Test
  void payIsInertUntilExecuted() throws Exception {
    addHundredDollarItem();

    SettlementFlow flow =
        session.settle().onSuccess(r -> {}).onError(e -> SettlementRecovery.abort());

    assertEquals(1, server.getRequestCount(), "only the session start may hit the wire");

    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    flow.executeSync();
    assertThrows(IllegalStateException.class, flow::executeSync);
    assertThrows(IllegalStateException.class, () -> flow.onSuccess(r -> {}));
  }

  @Test
  void payRequiresItems() {
    // verified at execute time, not at settle(): a violation must reach
    // the flow's onError handler, which does not exist yet when settle()
    // itself runs
    AtomicReference<SessionError> error = new AtomicReference<>();
    session
        .settle()
        .onError(
            e -> {
              error.set(e.getError());
              return SettlementRecovery.abort();
            })
        .executeSync();

    assertNotNull(error.get());
    assertEquals(SessionErrorCode.INVALID_STATE, error.get().getCode());
    assertEquals(
        1, server.getRequestCount(), "nothing beyond the session start may reach the wire");
  }

  @Test
  void settlementAllowsAZeroTotalBasket() {
    // Free and fully discounted items are still completed commercial lines,
    // even though settlement has no external movement to execute.
    addHundredDollarItem();
    SettlementFlow flow = session.settle(); // created while the total is positive
    session
        .basket()
        .mutate(
            m ->
                m.removeItemBySku("SKU-1")
                    .addItem(
                        BasketItem.sale("SKU-FREE", "Comped Item", 1, new BigDecimal("0.00"))));

    assertTrue(flow.get().isSuccess());
    assertEquals(
        1, server.getRequestCount(), "nothing beyond the session start may reach the wire");
  }

  @Test
  void storeLocationIsSentAsTotalsGroupId() throws Exception {
    server.enqueue(new MockResponse().setBody(TerminalShopperSessionTest.ADMIN_OK));
    TerminalShopperSession storeSession =
        TerminalShopperSession.builder()
            .client(
                BiltNexoTerminalClient.builder()
                    .endpoint(server.url("/nexo").toString())
                    .disableRecoveryOnNetworkError()
                    .build())
            .saleId("POS-LANE-3")
            .poiId("VictaLane-275839164")
            .currency("USD")
            .storeLocation("STR-0142")
            .autoDisplay(false)
            .start()
            .get();
    server.takeRequest(5, TimeUnit.SECONDS); // drain the session-start Admin request
    storeSession.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, new BigDecimal("10.00")));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 10.00)));

    storeSession.settle().executeSync();

    SaleToPOIRequest sent = nextRequest();
    assertEquals(
        "STR-0142",
        sent.getPaymentRequest().getSaleData().getSaleTerminalData().getTotalsGroupID(),
        "the store location must reach the wire as TotalsGroupID");
  }

  // ─── Guest checkout ───

  @Test
  void guestCheckoutIsCardOnly() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));

    SettlementResult result = session.settle().get();

    assertTrue(result.isSuccess());
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getCardAmountCharged()));
    assertEquals("APPR7", result.getApprovalCode());
    assertEquals("Visa", result.getPaymentBrand());
    assertEquals("POI-PAY-1", result.getPoiTransactionId());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(1, requests.size(), "guest checkout must send only the card payment");
    assertEquals("Payment", requests.get(0).getMessageHeader().getMessageCategory().toValue());
    assertEquals(
        100.00,
        requests
            .get(0)
            .getPaymentRequest()
            .getPaymentTransaction()
            .getAmountsReq()
            .getRequestedAmount());
    assertEquals(
        1, requests.get(0).getPaymentRequest().getPaymentTransaction().getSaleItem().length);
  }

  @Test
  void settledBasketCannotBeChargedTwice() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    session.settle().get();
    drainRequests();
    int requestsBeforeRetry = server.getRequestCount();

    SessionException failure = assertThrows(SessionException.class, () -> session.settle().get());

    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertTrue(failure.getError().getMessage().contains("basket().clear()"));
    assertEquals(
        requestsBeforeRetry,
        server.getRequestCount(),
        "the second settlement must fail before another payment request");
  }

  @Test
  void clearingSettledBasketAllowsAnotherSettlementInTheSameSession() throws Exception {
    addHundredDollarItem();
    String firstCartId = session.basket().snapshot().getCartId();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    SettlementResult first = session.settle().get();
    drainRequests();

    assertEquals("POI-PAY-1", first.getPoiTransactionId());
    assertThrows(
        IllegalStateException.class,
        () ->
            session.basket().addItem(BasketItem.sale("SKU-2", "Item", 1, new BigDecimal("25.00"))));

    assertTrue(session.basket().clear().isEmpty());
    assertNotEquals(firstCartId, session.basket().snapshot().getCartId());
    session.basket().addItem(BasketItem.sale("SKU-2", "Item", 1, new BigDecimal("25.00")));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 25.00)));

    SettlementResult second = session.settle().get();

    assertEquals("POI-PAY-2", second.getPoiTransactionId());
    SaleToPOIRequest request = nextRequest();
    assertEquals(
        25.00,
        request.getPaymentRequest().getPaymentTransaction().getAmountsReq().getRequestedAmount());
  }

  @Test
  void replacingASettledBasketStartsAFreshCartForAnotherSettlement() throws Exception {
    addHundredDollarItem();
    String firstCartId = session.basket().snapshot().getCartId();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    session.settle().get();
    drainRequests();
    assertThrows(
        IllegalStateException.class,
        () ->
            session.basket().addItem(BasketItem.sale("SKU-2", "Item", 1, new BigDecimal("25.00"))));

    Basket next =
        session
            .basket()
            .replace(List.of(BasketItem.sale("SKU-2", "Item", 1, new BigDecimal("25.00"))));

    assertNotEquals(firstCartId, next.getCartId(), "replace() on a consumed basket is a new cart");
    assertEquals(1, next.getItemCount());
    assertEquals("1", next.getItemBySku("SKU-2").getItemId(), "fresh cart, fresh ids");
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 25.00)));

    SettlementResult second = session.settle().get();

    assertEquals("POI-PAY-2", second.getPoiTransactionId());
    assertEquals(
        25.00,
        nextRequest()
            .getPaymentRequest()
            .getPaymentTransaction()
            .getAmountsReq()
            .getRequestedAmount());
  }

  @Test
  void clearingBasketClearsTheSelectedStoredValueTender() throws Exception {
    session.setStoredValueCard("GC-1234");
    session.basket().addItem(BasketItem.sale("DRAFT", "Draft", 1, new BigDecimal("1.00")));

    session.basket().clear();
    session.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, new BigDecimal("10.00")));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 10.00)));

    session.settle().get();

    assertNotNull(
        nextRequest().getPaymentRequest(),
        "a stored-value tender selected for the cleared basket must not leak");
  }

  @Test
  void aLaterSettlementReplacesTheSameSessionVoidTarget() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    session.settle().get();
    drainRequests();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    session.voidTransaction().get();
    drainRequests();

    session.basket().clear();
    session.basket().addItem(BasketItem.sale("SKU-2", "Item", 1, new BigDecimal("25.00")));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 25.00)));
    session.settle().get();
    drainRequests();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    assertTrue(session.voidTransaction().get().isSuccess());

    SaleToPOIRequest reversal = nextRequest();
    assertEquals(
        "POI-PAY-2",
        reversal
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void completedVoidStatusIsOwnedByTheTerminal() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    session.settle().get();
    drainRequests();
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    session.voidTransaction().get();
    drainRequests();
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));

    assertThrows(SessionException.class, () -> session.voidTransaction().get());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(1, requests.size());
    assertEquals(
        "POI-PAY-1",
        requests
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());

    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    assertThrows(SessionException.class, () -> session.refund(new BigDecimal("10.00")).get());

    SaleToPOIRequest refund = nextRequest();
    assertEquals("Refund", refund.getPaymentRequest().getPaymentData().getPaymentType().toValue());
    assertEquals(
        "POI-PAY-1",
        refund
            .getPaymentRequest()
            .getPaymentTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void settleChargesBasketLevelTaxTotalOverride() throws Exception {
    addHundredDollarItem();
    session.basket().setTaxTotal(new BigDecimal("8.88"));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 108.88)));

    SettlementResult result = session.settle().get();

    assertTrue(result.isSuccess());
    assertEquals(0, new BigDecimal("108.88").compareTo(result.getCardAmountCharged()));
    assertEquals(0, new BigDecimal("8.88").compareTo(result.getFinalBasket().getTaxTotal()));

    SaleToPOIRequest sent = nextRequest();
    assertEquals(
        108.88,
        sent.getPaymentRequest().getPaymentTransaction().getAmountsReq().getRequestedAmount(),
        "basket-level tax overrides must be included in the charge amount");
  }

  @Test
  void earnedRewardsFromTheAwardResponseReachTheResult() throws Exception {
    String earnedB64 =
        java.util.Base64.getEncoder()
            .encodeToString(
                ("{\"pointsEarned\":89,\"earnedRewards\":[{\"rewardRef\":\"rwd:RWD-90001\","
                        + "\"type\":\"reward\",\"name\":\"$5 Off Next Visit\",\"quantity\":2}]}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    String awardWithRewards =
        "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
            + "\"Response\":{\"Result\":\"Success\","
            + "\"AdditionalResponse\":\""
            + earnedB64
            + "\"},"
            + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-AW-1\"}},"
            + "\"LoyaltyResult\":[{\"CurrentBalance\":789,"
            + "\"LoyaltyAmount\":{\"AmountValue\":89,\"LoyaltyUnit\":\"Point\"}}]}}}";

    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));
    server.enqueue(new MockResponse().setBody(awardWithRewards));

    SettlementResult result = session.settle().get();

    assertEquals(
        1, result.getEarnedRewards().size(), "rewards earned by the award must reach the result");
    assertEquals("$5 Off Next Visit", result.getEarnedRewards().get(0).getDescription());
    assertEquals("rwd:RWD-90001", result.getEarnedRewards().get(0).getRewardRef());
    assertEquals(2, result.getEarnedRewards().get(0).getQuantity());
    assertEquals(89, result.getTotalPointsEarned());
  }

  // ─── Cashback ───

  @Test
  void nonPositiveCashbackIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> SettlementOptions.builder().cashback(new BigDecimal("-20.00")));
    assertThrows(
        IllegalArgumentException.class,
        () -> SettlementOptions.builder().cashback(BigDecimal.ZERO));
  }

  @Test
  void cashbackIsIncludedInTheRequestedAmount() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 120.00)));

    SettlementResult result =
        session.settle(SettlementOptions.builder().cashback(new BigDecimal("20.00")).build()).get();

    assertTrue(result.isSuccess());
    assertEquals(0, new BigDecimal("120.00").compareTo(result.getCardAmountCharged()));

    SaleToPOIRequest sent = nextRequest();
    assertEquals(
        120.00,
        sent.getPaymentRequest().getPaymentTransaction().getAmountsReq().getRequestedAmount(),
        "RequestedAmount is the total INCLUDING cashback per the nexo contract");
    assertEquals(
        20.00,
        sent.getPaymentRequest().getPaymentTransaction().getAmountsReq().getCashBackAmount());
  }

  @Test
  void cashbackUnderAuthorizationFailsAndReverses() throws Exception {
    addHundredDollarItem();
    // terminal authorizes only the sale portion, not sale + cashback
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(SettlementOptions.builder().cashback(new BigDecimal("20.00")).build())
                    .get());

    assertEquals(SessionErrorCode.DECLINED, failure.getError().getCode());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size());
    assertEquals(
        "Reversal",
        requests.get(1).getMessageHeader().getMessageCategory().toValue(),
        "the short authorization must be reversed, not kept");
  }

  // ─── Full loyalty flow ───

  @Test
  void fullFlowThreadsHandlerTotalsThroughSteps() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 84.50)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    AtomicReference<BigDecimal> rebateSuggested = new AtomicReference<>();
    SettlementResult result =
        session
            .settle()
            .onRebatesRedeemed(
                rebates -> {
                  rebateSuggested.set(rebates.getSuggestedTotal());
                  assertEquals(0, new BigDecimal("100.00").compareTo(rebates.getPreviousTotal()));
                  assertEquals(
                      0, new BigDecimal("10.00").compareTo(rebates.getTotalRebateAmount()));
                  assertEquals("Gold: $10 off", rebates.getRebates().get(0).getLabel());
                  assertEquals(
                      0,
                      new BigDecimal("90.00")
                          .compareTo(rebates.getUpdatedBasket().getItem("1").getAdjustedTotal()));
                  // register recomputed tax on the discounted amount
                  return new BigDecimal("89.50");
                })
            .onPointsRedeemed(
                points -> {
                  assertEquals(0, new BigDecimal("89.50").compareTo(points.getPreviousTotal()));
                  assertEquals(0, new BigDecimal("5.00").compareTo(points.getMonetaryValue()));
                  assertEquals(700, points.getRemainingPointBalance());
                  return points.getSuggestedTotal(); // 84.50
                })
            .get();

    assertEquals(0, new BigDecimal("90.00").compareTo(rebateSuggested.get()));
    assertEquals(0, new BigDecimal("84.50").compareTo(result.getCardAmountCharged()));
    assertEquals(0, new BigDecimal("10.00").compareTo(result.getTotalRebateAmount()));
    assertEquals(0, new BigDecimal("5.00").compareTo(result.getPointsMonetaryValue()));
    assertEquals(89, result.getTotalPointsEarned());
    assertEquals(789, result.getPointsBalance());
    assertEquals(List.of("60 points to your next reward"), result.getPromotionMessages());
    assertEquals(0, new BigDecimal("10.00").compareTo(result.getFinalBasket().getRebateTotal()));
    assertEquals(
        0, new BigDecimal("84.50").compareTo(result.getFinalBasket().getCardPaymentTotal()));

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(4, requests.size());
    assertEquals(
        "Rebate",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        100.00, requests.get(0).getLoyaltyRequest().getLoyaltyTransaction().getTotalAmount());
    assertEquals(
        "Redemption",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        90.00,
        requests.get(1).getLoyaltyRequest().getLoyaltyTransaction().getTotalAmount(),
        "loyalty TotalAmount is the item sum (rebate-adjusted), not the running total");
    assertNotNull(
        requests.get(1).getLoyaltyRequest().getSaleData().getSaleToPOIData(),
        "redemption must carry the rewardRefs payload");
    assertEquals(
        "Monetary",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyData()[0]
            .getLoyaltyAmount()
            .getLoyaltyUnit()
            .toValue(),
        "redemption requires a Monetary LoyaltyAmount of 0.00");
    assertEquals(
        0.0,
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyData()[0]
            .getLoyaltyAmount()
            .getAmountValue());
    assertEquals(
        "USD",
        requests.get(1).getLoyaltyRequest().getLoyaltyData()[0].getLoyaltyAmount().getCurrency());
    assertNull(
        requests.get(0).getLoyaltyRequest().getLoyaltyData()[0].getLoyaltyAmount(),
        "the rebate request carries no LoyaltyAmount");
    assertEquals(
        84.50,
        requests
            .get(2)
            .getPaymentRequest()
            .getPaymentTransaction()
            .getAmountsReq()
            .getRequestedAmount());
    assertEquals(
        90.00,
        requests
            .get(2)
            .getPaymentRequest()
            .getPaymentTransaction()
            .getSaleItem()[0]
            .getItemAmount(),
        "card step sends rebate-adjusted items");
    assertEquals(
        "Award",
        requests
            .get(3)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());

    // contract: every loyalty request's TotalAmount equals its item sum
    for (int i : new int[] {0, 1, 3}) {
      double itemSum = 0;
      for (com.bilt.pos.nexo.model.SaleItem item :
          requests.get(i).getLoyaltyRequest().getLoyaltyTransaction().getSaleItem()) {
        itemSum += item.getItemAmount();
      }
      assertEquals(
          itemSum,
          requests.get(i).getLoyaltyRequest().getLoyaltyTransaction().getTotalAmount(),
          0.001,
          "TotalAmount must equal the SaleItem sum (request " + i + ")");
    }
  }

  @Test
  void globalRebateWithoutItemEntriesIsProratedOntoLines() throws Exception {
    String globalRebate =
        "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
            + "\"Response\":{\"Result\":\"Success\"},"
            + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-RB-1\","
            + "\"TimeStamp\":\"2026-07-20T10:00:01Z\"}},"
            + "\"LoyaltyResult\":[{\"Rebates\":{\"TotalRebate\":10.00,"
            + "\"RebateLabel\":\"Fall Promo\"}}]}}}";

    identifyMember();
    session.basket().addItem(BasketItem.sale("SKU-1", "Item A", 1, new BigDecimal("50.00")));
    session.basket().addItem(BasketItem.sale("SKU-2", "Item B", 1, new BigDecimal("25.00")));

    server.enqueue(new MockResponse().setBody(globalRebate));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 60.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result =
        session
            .settle()
            .onRebatesRedeemed(
                rebates -> {
                  assertEquals(
                      0, new BigDecimal("10.00").compareTo(rebates.getTotalRebateAmount()));
                  assertEquals(1, rebates.getRebates().size());
                  assertNull(
                      rebates.getRebates().get(0).getItemId(),
                      "an unattributed rebate surfaces as a cart-level entry");
                  assertEquals(
                      0,
                      new BigDecimal("10.00").compareTo(rebates.getRebates().get(0).getAmount()));
                  assertEquals("Fall Promo", rebates.getRebates().get(0).getLabel());
                  // 10.00 prorated by weight: 50→6.67, 25 (last) absorbs 3.33
                  assertEquals(
                      0,
                      new BigDecimal("43.33")
                          .compareTo(rebates.getUpdatedBasket().getItem("1").getAdjustedTotal()));
                  assertEquals(
                      0,
                      new BigDecimal("21.67")
                          .compareTo(rebates.getUpdatedBasket().getItem("2").getAdjustedTotal()));
                  assertEquals(
                      "Fall Promo", rebates.getUpdatedBasket().getItem("1").getRebateLabel());
                  return rebates.getSuggestedTotal(); // 65.00
                })
            .get();

    assertTrue(result.isSuccess());
    assertEquals(0, new BigDecimal("60.00").compareTo(result.getCardAmountCharged()));
    assertEquals(0, new BigDecimal("10.00").compareTo(result.getFinalBasket().getRebateTotal()));

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(4, requests.size());
    assertEquals(
        65.00,
        requests.get(1).getLoyaltyRequest().getLoyaltyTransaction().getTotalAmount(),
        0.001,
        "redemption TotalAmount reflects the prorated global rebate");
    assertEquals(
        60.00,
        requests
            .get(2)
            .getPaymentRequest()
            .getPaymentTransaction()
            .getAmountsReq()
            .getRequestedAmount());
    assertEquals(
        43.33,
        requests
            .get(2)
            .getPaymentRequest()
            .getPaymentTransaction()
            .getSaleItem()[0]
            .getItemAmount(),
        0.001,
        "card step sale items carry the prorated discount");
    assertEquals(
        21.67,
        requests
            .get(2)
            .getPaymentRequest()
            .getPaymentTransaction()
            .getSaleItem()[1]
            .getItemAmount(),
        0.001);
  }

  // ─── Reward-only checkout (no payment legs) ───

  private static final String REBATE_FULL_50 =
      "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
          + "\"Response\":{\"Result\":\"Success\"},"
          + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-RB-1\","
          + "\"TimeStamp\":\"2026-07-20T10:00:01Z\"}},"
          + "\"LoyaltyResult\":[{\"Rebates\":{\"TotalRebate\":50.00,"
          + "\"RebateLabel\":\"Half Off\"}}]}}}";

  private static final String REDEEM_50 =
      "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
          + "\"Response\":{\"Result\":\"Success\"},"
          + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-RD-1\","
          + "\"TimeStamp\":\"2026-07-20T10:00:02Z\"}},"
          + "\"LoyaltyResult\":[{\"CurrentBalance\":100,"
          + "\"LoyaltyAmount\":{\"AmountValue\":50.00,\"LoyaltyUnit\":\"Monetary\"}}]}}}";

  private static final String LOYALTY_REFUND_FAILED =
      TerminalShopperSessionTest.LOYALTY_REFUND_FAILED;

  /** Rewards cover the whole basket: rebate 50 + redemption 50 on a 100 item. */
  private void completeRewardOnlyCheckout() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_FULL_50));
    server.enqueue(new MockResponse().setBody(REDEEM_50));
    server.enqueue(new MockResponse().setBody(AWARD_OK));
    SettlementResult result = session.settle().get();
    assertNull(result.getPoiTransactionId(), "no card payment was made");
    assertEquals(0, BigDecimal.ZERO.compareTo(result.getCardAmountCharged()));
    assertEquals("POI-RB-1", result.getRebatePoiTransactionId());
    assertEquals("POI-RD-1", result.getRedemptionPoiTransactionId());
    assertEquals(3, drainRequests().size(), "rebate, redemption, award — no payment");
  }

  @Test
  void throwingMutationDoesNotResumeAFailedSession() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    assertThrows(SessionException.class, () -> session.settle().get());

    assertThrows(
        IllegalArgumentException.class, () -> session.basket().removeItemBySku("NO-SUCH-SKU"));

    assertEquals(1, session.basket().snapshot().getItemCount());
  }

  @Test
  void incompleteRollbackBlocksRetryAndSurfacesUnreversedMovements() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK)); // rebate commits
    server.enqueue(new MockResponse().setBody(REDEEM_OK)); // redemption commits
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED)); // card fails
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund ok
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // rebate refund FAILS

    AtomicInteger errorCalls = new AtomicInteger();
    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle()
                    .onError(
                        error -> {
                          errorCalls.incrementAndGet();
                          return SettlementRecovery.abort();
                        })
                    .get());

    assertEquals(1, errorCalls.get());
    assertTrue(
        failure.getError().getMessage().contains("REBATE"),
        "the error must name the movement that is still standing: "
            + failure.getError().getMessage());
    assertTrue(failure.getError().getMessage().contains("manual reconciliation"));

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(5, requests.size(), "no retry may run on top of an incomplete unwind");
    assertEquals(
        "RebateRefund",
        requests
            .get(4)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  @Test
  void voidAfterIncompleteRollbackFinishesTheUnwind() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK)); // rebate commits
    server.enqueue(new MockResponse().setBody(REDEEM_OK)); // redemption commits
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED)); // card fails
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund ok
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // rebate refund FAILS
    assertThrows(SessionException.class, () -> session.settle().get());
    drainRequests();

    // voiding the failed session retries exactly the standing reversal
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(session.voidTransaction().get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(1, requests.size(), "only the movement still standing is reversed");
    assertEquals(
        "RebateRefund",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-RB-1",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void aRollbackWhoseOutcomeIsUnknownIsResolvedByStatusNotResent() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(300))
                        .disableRecoveryOnNetworkError()
                        .build()));
    identifyMember();
    addHundredDollarItem();
    MockResponse lostAnswer = new MockResponse().setBodyDelay(1, TimeUnit.SECONDS).setBody("{}");
    server.enqueue(new MockResponse().setBody(REBATE_OK)); // rebate commits
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED)); // card fails
    server.enqueue(lostAnswer); // the rebate refund's answer is lost
    server.enqueue(lostAnswer); // and so is the TransactionStatus answer
    assertThrows(SessionException.class, () -> session.settle().get());
    List<SaleToPOIRequest> settlement = drainRequests();
    assertEquals(4, settlement.size());
    SaleToPOIRequest rebateRefund = settlement.get(2);
    assertEquals(
        "RebateRefund",
        rebateRefund
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        rebateRefund.getMessageHeader().getServiceID(),
        settlement.get(3).getTransactionStatusRequest().getMessageReference().getServiceID());

    // finishing the unwind asks for the same refund's status instead of sending another
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
                    + "\"Response\":{\"Result\":\"Success\"},"
                    + "\"RepeatedMessageResponse\":{"
                    + "\"MessageHeader\":{\"MessageCategory\":\"Loyalty\"},"
                    + "\"RepeatedResponseMessageBody\":"
                    + LOYALTY_REFUND_OK
                        .replace("{\"SaleToPOIResponse\":", "")
                        .replaceFirst("}$", "")
                    + "}}}}"));
    assertTrue(session.voidTransaction().get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(1, requests.size(), "no second rebate refund: " + requests);
    assertEquals(
        rebateRefund.getMessageHeader().getServiceID(),
        requests.get(0).getTransactionStatusRequest().getMessageReference().getServiceID());
  }

  @Test
  void unwindResumeRetriesOnlyMovementsStillStanding() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // rebate refund
    assertThrows(SessionException.class, () -> session.settle().get());
    drainRequests();

    // first void attempt: redemption refund succeeds, rebate refund fails
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED));
    assertThrows(SessionException.class, () -> session.voidTransaction().get());
    assertEquals(2, drainRequests().size());

    // retry resumes at the rebate leg — the redemption is not re-credited
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(session.voidTransaction().get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(1, requests.size(), "the reversed movement must not run again");
    assertEquals(
        "RebateRefund",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  @Test
  void abortWithIncompleteRollbackSettlesFailedSoTheUnwindCanFinish() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK)); // rebate commits
    server.enqueue(new MockResponse().setBody(REDEEM_OK)); // redemption commits
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle()
                    .onPointsRedeemed(
                        points -> {
                          session.abort().executeSync(); // customer cancelled mid-payment
                          return points.getSuggestedTotal();
                        })
                    .get());

    assertEquals(SessionErrorCode.ABORTED, failure.getError().getCode());
    assertTrue(
        failure.getError().getMessage().contains("POINT_REDEMPTION"),
        failure.getError().getMessage());
    assertEquals(4, drainRequests().size());

    // the session remains available to finish the unwind
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
    assertEquals(
        "RedemptionRefund",
        drainRequests()
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  /** Fails a payment so that one rollback leg (the rebate refund) stands. */
  private void failPaymentWithStandingRebate() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // rebate refund FAILS
    assertThrows(SessionException.class, () -> session.settle().get());
    drainRequests();
  }

  @Test
  void emptyBasketCannotPayFromAFailedSessionWithStandingMovements() throws Exception {
    failPaymentWithStandingRebate();

    // Create the flow while items exist, then empty the basket. The
    // concrete rollback progress remains available independently.
    SettlementFlow flow = session.settle();
    session.basket().removeItemBySku("SKU-1");
    assertEquals(0, session.basket().snapshot().getItemCount());

    // execute-time: the lazy flow must not run a zero-amount checkout
    int requestsBefore = server.getRequestCount();
    SessionException failure = assertThrows(SessionException.class, flow::get);
    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertEquals(requestsBefore, server.getRequestCount(), "nothing may reach the wire");

    // the standing movement is untouched and the void still finishes it
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
  }

  @Test
  void refundDuringRecoveryDoesNotBlockVoidingANewPayment() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    assertThrows(SessionException.class, () -> session.settle().get());
    drainRequests();

    // a return processed while the checkout is in recovery
    server.enqueue(new MockResponse().setBody(paymentOk("POI-REF-1", 25.00)));
    assertTrue(session.refundUnlinked(new BigDecimal("25.00")).get().isSuccess());
    drainRequests();

    // the retry completes a NEW payment — the session-fallback void
    // target is replaced, so the earlier refund must not pin it
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 100.00)));
    assertTrue(session.settle().get().isSuccess());
    drainRequests();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
    assertEquals(
        "POI-PAY-2",
        drainRequests()
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID(),
        "the void reverses the new payment, which no refund has touched");
  }

  @Test
  void basketEditKeepsFailedWhileTheRollbackIsIncomplete() throws Exception {
    failPaymentWithStandingRebate();

    session.basket().updateItemQuantityBySku("SKU-1", 2);

    // the void still finishes the unwind
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
  }

  @Test
  void abortWithNoOperationInFlightLeavesStandingMovementsToTheVoid() throws Exception {
    failPaymentWithStandingRebate();

    int requestsBefore = server.getRequestCount();
    session.abort().executeSync();

    // Abort is operation-scoped: with nothing in flight it does not
    // drain recovery progress. Finishing the unwind is the job of
    // voidTransaction() (or a retried settle())
    assertEquals(
        requestsBefore, server.getRequestCount(), "an abort with nothing in flight sends nothing");

    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
  }

  @Test
  void retriedPayFinishesStandingReversalsBeforeCharging() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // rebate refund FAILS
    assertThrows(SessionException.class, () -> session.settle().get());
    drainRequests();

    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // standing rebate refund
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    assertTrue(session.settle().get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(5, requests.size());
    assertEquals(
        "RebateRefund",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue(),
        "the retry must finish the standing reversal before charging anew");
    assertEquals(
        "Rebate",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  @Test
  void retriedPayRefusesToStartOverAStillStandingMovement() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED));
    assertThrows(SessionException.class, () -> session.settle().get());
    drainRequests();

    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // still failing
    SessionException failure = assertThrows(SessionException.class, () -> session.settle().get());
    assertTrue(
        failure.getError().getMessage().contains("retry did not start"),
        failure.getError().getMessage());
    assertEquals(1, drainRequests().size(), "no new charge may start over a standing movement");

    // the standing movement is retained: the void can still finish it
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
  }

  @Test
  void pointRedemptionIsSkippedWhenRebatesCoverTheTotal() throws Exception {
    String rebateFull =
        "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
            + "\"Response\":{\"Result\":\"Success\"},"
            + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-RB-1\","
            + "\"TimeStamp\":\"2026-07-20T10:00:01Z\"}},"
            + "\"LoyaltyResult\":[{\"Rebates\":{\"TotalRebate\":100.00,"
            + "\"RebateLabel\":\"Full Cover\"}}]}}}";

    identifyMember(); // member HAS rewards
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(rebateFull));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result = session.settle().get();

    assertTrue(result.isSuccess());
    assertEquals(0, result.getPointsRedeemed());
    assertEquals(0, BigDecimal.ZERO.compareTo(result.getPointsMonetaryValue()));
    assertNull(result.getRedemptionPoiTransactionId());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        2, requests.size(), "rebate and award only — a zeroed total must not trigger a redemption");
    assertEquals(
        "Rebate",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "Award",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  @Test
  void cartLevelProrationNeverProducesANegativeLineRebate() throws Exception {
    // 7 equal lines sharing a 0.05 rebate: rounding each share against
    // the FULL amount yields 6 x 0.01 = 0.06 and a -0.01 final share
    String tinyGlobalRebate =
        "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
            + "\"Response\":{\"Result\":\"Success\"},"
            + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-RB-1\","
            + "\"TimeStamp\":\"2026-07-20T10:00:01Z\"}},"
            + "\"LoyaltyResult\":[{\"Rebates\":{\"TotalRebate\":0.05,"
            + "\"RebateLabel\":\"Nickel Off\"}}]}}}";

    identifyMember();
    for (int i = 1; i <= 7; i++) {
      session
          .basket()
          .addItem(BasketItem.sale("SKU-" + i, "Item " + i, 1, new BigDecimal("10.00")));
    }
    server.enqueue(new MockResponse().setBody(tinyGlobalRebate));
    server.enqueue(new MockResponse().setBody(REDEEM_OK)); // -5.00
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 64.95)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result =
        session
            .settle()
            .onRebatesRedeemed(
                rebates -> {
                  BigDecimal lineSum = BigDecimal.ZERO;
                  for (var line : rebates.getUpdatedBasket().getItems()) {
                    assertTrue(
                        line.getRebateAmount().signum() >= 0,
                        line.getItemId() + " got a negative rebate: " + line.getRebateAmount());
                    assertTrue(
                        line.getAdjustedTotal().compareTo(line.getOriginalTotal()) <= 0,
                        "a rebate must never raise a line's total");
                    lineSum = lineSum.add(line.getRebateAmount());
                  }
                  assertEquals(
                      0,
                      new BigDecimal("0.05").compareTo(lineSum),
                      "the line shares must sum exactly to the cart-level rebate");
                  return rebates.getSuggestedTotal(); // 69.95
                })
            .get();

    assertTrue(result.isSuccess());
    assertEquals(0, new BigDecimal("64.95").compareTo(result.getCardAmountCharged()));
  }

  @Test
  void voidOfLoyaltyPaidCheckoutRefundsRedemptionAndRebate() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK)); // -10.00
    server.enqueue(new MockResponse().setBody(REDEEM_OK)); // -5.00
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));
    session.settle().executeSync();
    drainRequests();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK)); // card leg
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // award refund

    assertTrue(session.voidTransaction().get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        4,
        requests.size(),
        "a void must return the redeemed points and rebates, not just the tender");
    assertEquals("Reversal", requests.get(0).getMessageHeader().getMessageCategory().toValue());
    assertEquals(
        "RedemptionRefund",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-RD-1",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertNull(
        requests.get(1).getLoyaltyRequest().getSaleData().getSaleToPOIData(),
        "per the reversal contract the original transaction reference suffices");
    assertEquals(
        "RebateRefund",
        requests
            .get(2)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-RB-1",
        requests
            .get(2)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(
        "AwardRefund",
        requests
            .get(3)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  @Test
  void failedLoyaltyRefundDoesNotFailThePaidVoid() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));
    session.settle().executeSync();
    drainRequests();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK)); // card leg
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // award refund

    assertTrue(
        session.voidTransaction().get().isSuccess(),
        "the tender was reversed; a loyalty refund failure is best-effort (SAF)");
    assertEquals(
        4, drainRequests().size(), "the remaining loyalty refunds still run after one fails");
  }

  @Test
  void rewardOnlyCheckoutVoidsViaLoyaltyRefunds() throws Exception {
    completeRewardOnlyCheckout();

    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // award refund

    assertTrue(session.voidTransaction().get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size());
    assertEquals(
        "RedemptionRefund",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-RD-1",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertNull(
        requests.get(0).getLoyaltyRequest().getSaleData().getSaleToPOIData(),
        "per the reversal contract the original transaction reference suffices");
    assertEquals(
        "98234",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyData()[0]
            .getLoyaltyAccountID()
            .getLoyaltyID());
    assertEquals(
        "RebateRefund",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-RB-1",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(
        "AwardRefund",
        requests
            .get(2)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-AW-1",
        requests
            .get(2)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void rewardOnlyVoidRetryResumesAtRebateLeg() throws Exception {
    completeRewardOnlyCheckout();

    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // rebate refund

    SessionException failure =
        assertThrows(SessionException.class, () -> session.voidTransaction().get());
    assertTrue(
        failure.getError().getMessage().contains("POI-RD-1"),
        "the error must say the redemption was already refunded");
    assertEquals(2, drainRequests().size());

    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // award refund

    assertTrue(session.voidTransaction().get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size(), "the redemption leg must not be re-credited");
    assertEquals(
        "RebateRefund",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "AwardRefund",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  // ─── Cross-session (referenced) reversal from a persisted result ───

  @Test
  void persistedResultVoidsEveryLegFromTerminalShopperSessionOriginalSaleRecord() throws Exception {
    // the original sale: rebate + redemption + card + award
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK)); // -10.00
    server.enqueue(new MockResponse().setBody(REDEEM_OK)); // -5.00
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));
    SettlementResult sale = session.settle().get();
    drainRequests();

    // a later process: a checkout session built only from what the POS
    // persisted
    TerminalShopperSession later = start(sessionBuilder());

    server.enqueue(new MockResponse().setBody(REVERSAL_OK)); // card leg
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // award refund
    assertTrue(later.voidTransaction(sale.toOriginalSaleRecord("98234")).get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        4,
        requests.size(),
        "every persisted movement must be reversed: tender, redemption, rebate, award");
    assertEquals(
        "POI-PAY-1",
        requests
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(
        "RedemptionRefund",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-RD-1",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(
        "RebateRefund",
        requests
            .get(2)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-RB-1",
        requests
            .get(2)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(
        "AwardRefund",
        requests
            .get(3)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-AW-1",
        requests
            .get(3)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void originalSaleRecordVoidRequiresAReference() {
    SessionException failure =
        assertThrows(
            SessionException.class,
            () -> session.voidTransaction(OriginalSaleRecord.builder().build()).get());

    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertTrue(
        failure.getError().getMessage().contains("at least one original transaction reference"));
    assertEquals(1, server.getRequestCount(), "only the session start may hit the wire");
  }

  @Test
  void originalSaleRecordVoidRejectsTheMostRecentSessionPayment() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    SettlementResult sale = session.settle().get();
    drainRequests();

    SessionException referencedVoid =
        assertThrows(
            SessionException.class,
            () -> session.voidTransaction(sale.toOriginalSaleRecord(null)).get());
    assertEquals(SessionErrorCode.INVALID_STATE, referencedVoid.getError().getCode());
    assertTrue(referencedVoid.getError().getMessage().contains("parameterless voidTransaction()"));
    assertEquals(
        0, drainRequests().size(), "a referenced void must not bypass the latest payment's guards");

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
    drainRequests();
  }

  @Test
  void originalSaleRecordVoidCanTargetAnOlderSettlementInTheSameSession() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    SettlementResult olderSale = session.settle().get();
    drainRequests();

    session.basket().clear();
    session.basket().addItem(BasketItem.sale("SKU-2", "Item", 1, new BigDecimal("25.00")));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 25.00)));
    session.settle().get();
    drainRequests();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    assertTrue(session.voidTransaction(olderSale.toOriginalSaleRecord(null)).get().isSuccess());

    SaleToPOIRequest reversal = nextRequest();
    assertEquals(
        "POI-PAY-1",
        reversal
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void originalSaleRecordVoidCanRunAlongsideAnUnsettledBasket() throws Exception {
    session.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, new BigDecimal("10.00")));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    VoidResult result =
        session
            .voidTransaction(
                OriginalSaleRecord.builder()
                    .cardPoiTransactionId(PRIOR_CARD_POI_TXN)
                    .cardPoiTransactionTimestamp(ORIGINAL_TIME)
                    .build())
            .get();

    assertTrue(result.isSuccess());
    assertEquals(
        1,
        session.basket().snapshot().getItemCount(),
        "a prior-sale void must not consume the current basket");
    assertEquals(
        PRIOR_CARD_POI_TXN,
        nextRequest()
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void originalSaleRecordStoredValueOnlyVoidReversesGiftCardLeg() throws Exception {
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    VoidResult result =
        session
            .voidTransaction(
                OriginalSaleRecord.builder()
                    .storedValuePoiTransactionId(PRIOR_STORED_VALUE_POI_TXN)
                    .storedValuePoiTransactionTimestamp(ORIGINAL_TIME)
                    .build())
            .get();

    assertTrue(result.isSuccess());

    SaleToPOIRequest reversal = nextRequest();
    assertEquals("Reversal", reversal.getMessageHeader().getMessageCategory().toValue());
    assertEquals(
        PRIOR_STORED_VALUE_POI_TXN,
        reversal
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(2, server.getRequestCount(), "the start plus the reversal");
  }

  @Test
  void originalSaleRecordRedemptionOnlyVoidOmitsLoyaltyDataWithoutMember() throws Exception {
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));

    VoidResult result =
        session
            .voidTransaction(
                OriginalSaleRecord.builder()
                    .redemptionPoiTransactionId(PRIOR_REDEMPTION_POI_TXN)
                    .redemptionPoiTransactionTimestamp(ORIGINAL_TIME)
                    .build())
            .get();

    assertTrue(result.isSuccess());
    SaleToPOIRequest redemptionRefund = nextRequest();
    assertEquals(
        "RedemptionRefund",
        redemptionRefund
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        PRIOR_REDEMPTION_POI_TXN,
        redemptionRefund
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertNull(
        redemptionRefund.getLoyaltyRequest().getLoyaltyData(),
        "without memberId the original transaction reference suffices");
  }

  @Test
  void originalSaleRecordRebateOnlyVoidIncludesMemberWhenKnown() throws Exception {
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));

    assertTrue(
        session
            .voidTransaction(
                OriginalSaleRecord.builder()
                    .rebatePoiTransactionId(PRIOR_REBATE_POI_TXN)
                    .rebatePoiTransactionTimestamp(ORIGINAL_TIME)
                    .memberId("98234")
                    .build())
            .get()
            .isSuccess());

    SaleToPOIRequest rebateRefund = nextRequest();
    assertEquals(
        "RebateRefund",
        rebateRefund
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "98234",
        rebateRefund.getLoyaltyRequest().getLoyaltyData()[0].getLoyaltyAccountID().getLoyaltyID());
  }

  @Test
  void originalSaleRecordGiftCardOnlySaleIsReversedOnce() throws Exception {
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    assertTrue(
        session
            .voidTransaction(
                OriginalSaleRecord.builder()
                    .cardPoiTransactionId(PRIOR_STORED_VALUE_POI_TXN)
                    .cardPoiTransactionTimestamp(ORIGINAL_TIME)
                    .storedValuePoiTransactionId(PRIOR_STORED_VALUE_POI_TXN)
                    .storedValuePoiTransactionTimestamp(ORIGINAL_TIME)
                    .build())
            .get()
            .isSuccess());

    assertEquals(
        2,
        server.getRequestCount(),
        "one original POI transaction, one reversal, plus session start");
    SaleToPOIRequest reversal = nextRequest();
    assertEquals(
        PRIOR_STORED_VALUE_POI_TXN,
        reversal
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void originalSaleRecordVoidRetryResumesAfterPartialFailure() throws Exception {
    OriginalSaleRecord originalSale =
        OriginalSaleRecord.builder()
            .cardPoiTransactionId(PRIOR_CARD_POI_TXN)
            .cardPoiTransactionTimestamp(ORIGINAL_TIME)
            .storedValuePoiTransactionId(PRIOR_STORED_VALUE_POI_TXN)
            .storedValuePoiTransactionTimestamp(ORIGINAL_TIME)
            .build();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));

    SessionException failure =
        assertThrows(SessionException.class, () -> session.voidTransaction(originalSale).get());
    assertTrue(failure.getError().getMessage().contains(PRIOR_CARD_POI_TXN + " was reversed"));
    assertTrue(failure.getError().getMessage().contains(PRIOR_STORED_VALUE_POI_TXN + " was not"));

    List<SaleToPOIRequest> firstAttempt = drainRequests();
    assertEquals(2, firstAttempt.size());
    assertEquals(
        PRIOR_CARD_POI_TXN,
        firstAttempt
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(
        PRIOR_STORED_VALUE_POI_TXN,
        firstAttempt
            .get(1)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());

    SessionException endRefused = assertThrows(SessionException.class, () -> session.end().get());
    assertEquals(SessionErrorCode.INVALID_STATE, endRefused.getError().getCode());
    assertTrue(endRefused.getError().getMessage().contains("voidTransaction(OriginalSaleRecord)"));
    assertEquals(0, drainRequests().size(), "end must not discard prior-sale void resume progress");

    assertDoesNotThrow(session::close, "best-effort close must leave the guarded session open");
    assertEquals(0, drainRequests().size(), "close must inherit end's prior-sale progress guard");

    SessionException wrongSale =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .voidTransaction(
                        OriginalSaleRecord.builder()
                            .cardPoiTransactionId("POI-CARD-OTHER")
                            .cardPoiTransactionTimestamp(ORIGINAL_TIME)
                            .build())
                    .get());
    assertEquals(SessionErrorCode.INVALID_STATE, wrongSale.getError().getCode());
    assertTrue(wrongSale.getError().getMessage().contains("another prior sale"));
    assertEquals(
        0,
        drainRequests().size(),
        "a different prior sale must not consume the saved retry progress");

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    VoidResult retried = session.voidTransaction(originalSale).get();

    assertTrue(retried.isSuccess());

    List<SaleToPOIRequest> retry = drainRequests();
    assertEquals(1, retry.size());
    assertEquals(
        PRIOR_STORED_VALUE_POI_TXN,
        retry
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID(),
        "retry must not reverse the already-completed card leg again");

    server.enqueue(new MockResponse().setBody(TerminalShopperSessionTest.ADMIN_OK));
    assertDoesNotThrow(
        () -> session.end().get(), "end is allowed after the prior-sale void finishes");
  }

  @Test
  void finalBasketReflectsHandlerRecalculatedTax() throws Exception {
    identifyMember();
    session.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, new BigDecimal("100.00")));
    session.basket().setTaxRateBySku("SKU-1", new BigDecimal("0.08")); // grand 108.00

    server.enqueue(new MockResponse().setBody(REBATE_OK)); // -10.00
    server.enqueue(new MockResponse().setBody(REDEEM_OK)); // -5.00
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 92.20)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result =
        session
            .settle()
            .onRebatesRedeemed(
                rebates -> {
                  // tax-on-discounted-price jurisdiction: 90.00 × 0.08 = 7.20
                  return new BigDecimal("90.00").add(new BigDecimal("7.20"));
                })
            .get();

    assertEquals(0, new BigDecimal("92.20").compareTo(result.getCardAmountCharged()));
    // the final basket must reconcile with the money actually moved
    assertEquals(
        0,
        new BigDecimal("7.20").compareTo(result.getFinalBasket().getTaxTotal()),
        "the recalculated tax must reach the final basket");
    assertEquals(0, new BigDecimal("107.20").compareTo(result.getFinalBasket().getGrandTotal()));
    // display identity: grand − rebates − points == amount charged
    assertEquals(
        0,
        result
            .getFinalBasket()
            .getGrandTotal()
            .subtract(result.getFinalBasket().getRebateTotal())
            .subtract(result.getFinalBasket().getPointDiscountTotal())
            .compareTo(result.getCardAmountCharged()));
  }

  @Test
  void saleTransactionIsSharedAcrossCheckoutStepsAndRetries() throws Exception {
    server.enqueue(new MockResponse().setBody(IDENTIFY_OK));
    session.identifyMember().get();
    SaleToPOIRequest acquisition = nextRequest();
    TransactionIdentificationType sale =
        acquisition.getCardAcquisitionRequest().getSaleData().getSaleTransactionID();
    assertNotNull(sale.getTransactionID());
    assertNotNull(sale.getTimeStamp());
    addHundredDollarItem();
    session.basket().addItem(BasketItem.returnItem("RET-1", "Return", 1, new BigDecimal("10.00")));
    session.setStoredValueCard("GC-1234-5678");

    server.enqueue(new MockResponse().setBody(paymentOk("POI-REFUND-1", 10.00)));
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-GIFT-1", 30.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-CARD-1", 55.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result =
        session
            .settle(
                SettlementOptions.builder()
                    .addRefund(
                        RefundAllocation.card(
                            new BigDecimal("10.00"), PRIOR_CARD_POI_TXN, ORIGINAL_TIME))
                    .build())
            .onError(failure -> SettlementRecovery.retry())
            .get();

    assertEquals(0, new BigDecimal("30.00").compareTo(result.getStoredValueAmountCharged()));
    assertEquals(0, new BigDecimal("55.00").compareTo(result.getCardAmountCharged()));
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(7, requests.size());
    Set<String> serviceIds = new HashSet<>();
    serviceIds.add(acquisition.getMessageHeader().getServiceID());
    for (SaleToPOIRequest request : requests) {
      TransactionIdentificationType transaction =
          (request.getPaymentRequest() != null
                  ? request.getPaymentRequest().getSaleData()
                  : request.getLoyaltyRequest().getSaleData())
              .getSaleTransactionID();
      assertAll(
          () -> assertEquals(sale.getTransactionID(), transaction.getTransactionID()),
          () -> assertEquals(sale.getTimeStamp(), transaction.getTimeStamp()));
      assertTrue(serviceIds.add(request.getMessageHeader().getServiceID()));
    }
    for (SettlementMovement movement : result.getMovements()) {
      assertEquals(sale.getTransactionID(), movement.getSaleTransactionId());
    }
  }

  @Test
  void overriddenSaleTransactionIdKeepsTheBasketTimestampOnEveryStep() throws Exception {
    server.enqueue(new MockResponse().setBody(IDENTIFY_OK));
    session.identifyMember().get();
    nextRequest();
    addHundredDollarItem();
    session.basket().addItem(BasketItem.returnItem("RET-1", "Return", 1, new BigDecimal("10.00")));
    session.setStoredValueCard("GC-1234-5678");
    String basketTimestamp = session.basket().snapshot().getSaleTransactionID().getTimeStamp();

    server.enqueue(new MockResponse().setBody(paymentOk("POI-REFUND-1", 10.00)));
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-GIFT-1", 30.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-CARD-1", 55.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    session
        .settle(
            SettlementOptions.builder()
                .addRefund(
                    RefundAllocation.card(
                        new BigDecimal("10.00"), PRIOR_CARD_POI_TXN, ORIGINAL_TIME))
                .build())
        .beforeStep(ctx -> "ORDER-42")
        .onError(failure -> SettlementRecovery.retry())
        .get();

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(7, requests.size());
    for (SaleToPOIRequest request : requests) {
      TransactionIdentificationType transaction =
          (request.getPaymentRequest() != null
                  ? request.getPaymentRequest().getSaleData()
                  : request.getLoyaltyRequest().getSaleData())
              .getSaleTransactionID();
      assertAll(
          () -> assertEquals("ORDER-42", transaction.getTransactionID()),
          () -> assertEquals(basketTimestamp, transaction.getTimeStamp()));
    }
  }

  @Test
  void newBasketAndSessionUseNewSaleTransactions() throws Exception {
    List<TransactionIdentificationType> sales = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      if (i == 1) {
        session.basket().clear();
      } else if (i == 2) {
        session = start(sessionBuilder());
      }
      addHundredDollarItem();
      server.enqueue(new MockResponse().setBody(paymentOk("POI-CARD-" + i, 100.00)));
      session.settle().get();
      sales.add(nextRequest().getPaymentRequest().getSaleData().getSaleTransactionID());
    }
    assertEquals(
        3, sales.stream().map(TransactionIdentificationType::getTransactionID).distinct().count());
    assertEquals(
        3, sales.stream().map(TransactionIdentificationType::getTimeStamp).distinct().count());
  }

  @Test
  void beforeStepControlsSaleTransactionIds() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    Set<String> defaultIds = new HashSet<>();
    session
        .settle()
        .beforeStep(
            ctx -> {
              defaultIds.add(ctx.getDefaultTransactionId());
              return "TXN-" + ctx.getStep();
            })
        .executeSync();

    assertEquals(1, defaultIds.size());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        "TXN-" + SettlementStep.REBATE_REDEMPTION,
        requests
            .get(0)
            .getLoyaltyRequest()
            .getSaleData()
            .getSaleTransactionID()
            .getTransactionID());
    assertEquals(
        "TXN-" + SettlementStep.CARD_CHARGE,
        requests
            .get(2)
            .getPaymentRequest()
            .getSaleData()
            .getSaleTransactionID()
            .getTransactionID());
  }

  @Test
  void pointUnitRedemptionIsNotSubtractedAsMoney() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    // off-contract response: the redemption reports a POINT count, not money
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
                    + "\"Response\":{\"Result\":\"Success\"},"
                    + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-RD-1\"}},"
                    + "\"LoyaltyResult\":[{\"CurrentBalance\":200,"
                    + "\"LoyaltyAmount\":{\"AmountValue\":500,\"LoyaltyUnit\":\"Point\"}}]}}}"));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 90.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result =
        session
            .settle()
            .onPointsRedeemed(
                points -> {
                  assertEquals(500, points.getPointsUsed());
                  assertEquals(
                      0,
                      BigDecimal.ZERO.compareTo(points.getMonetaryValue()),
                      "a point count must not become a dollar discount");
                  assertEquals(0, points.getPreviousTotal().compareTo(points.getSuggestedTotal()));
                  return points.getSuggestedTotal();
                })
            .get();

    assertEquals(500, result.getPointsRedeemed());
    assertEquals(0, BigDecimal.ZERO.compareTo(result.getPointsMonetaryValue()));

    List<SaleToPOIRequest> requests = drainRequests();
    // rebate (-10) leaves 90; the 500 points must not have reduced it
    assertEquals(
        90.00,
        requests
            .get(2)
            .getPaymentRequest()
            .getPaymentTransaction()
            .getAmountsReq()
            .getRequestedAmount());
  }

  // ─── Gift card split tender ───

  @Test
  void giftCardPartialAuthLeavesRemainderForCard() throws Exception {
    identifyMember();
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Partial\",\"AdditionalResponse\":\"currentBalance=0.00\"},"
                    + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-GC-1\"}},"
                    + "\"PaymentResult\":{\"AmountsResp\":{\"AuthorizedAmount\":35.00}}}}}"));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 50.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    AtomicReference<BigDecimal> gcBalance = new AtomicReference<>();
    SettlementResult result =
        session
            .settle()
            .onGiftCardPayment(
                gc -> {
                  gcBalance.set(gc.getRemainingCardBalance());
                  assertEquals(0, new BigDecimal("35.00").compareTo(gc.getAmountCharged()));
                  return gc.getSuggestedTotal(); // 85 - 35 = 50
                })
            .get();

    assertEquals(0, new BigDecimal("0.00").compareTo(gcBalance.get()));
    assertEquals(0, new BigDecimal("35.00").compareTo(result.getStoredValueAmountUsed()));
    assertEquals(0, new BigDecimal("50.00").compareTo(result.getCardAmountCharged()));
    assertEquals(0, new BigDecimal("85.00").compareTo(result.getAuthorizedAmount()));
    assertEquals(
        "POI-PAY-1",
        result.getPoiTransactionId(),
        "in a split tender the card payment's reference wins");
    assertEquals(1, result.getCardPayments().size(), "the gift card is not a card payment");
    assertEquals("POI-PAY-1", result.getCardPayments().get(0).getPoiTransactionId());
    assertEquals(0, new BigDecimal("50.00").compareTo(result.getCardPayments().get(0).getAmount()));
    assertEquals("POI-GC-1", result.getStoredValuePoiTransactionId());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(5, requests.size());
    assertEquals(
        "StoredValue",
        requests
            .get(2)
            .getPaymentRequest()
            .getPaymentData()
            .getPaymentInstrumentData()
            .getPaymentInstrumentType()
            .toValue());
    assertEquals(
        "GC-1234-5678",
        requests
            .get(2)
            .getPaymentRequest()
            .getPaymentData()
            .getPaymentInstrumentData()
            .getStoredValueAccountID()
            .getStoredValueID());
    assertEquals(
        50.00,
        requests
            .get(3)
            .getPaymentRequest()
            .getPaymentTransaction()
            .getAmountsReq()
            .getRequestedAmount());
  }

  @Test
  void giftCardCoveringFullAmountSkipsCardPayment() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");

    server.enqueue(new MockResponse().setBody(paymentOk("POI-GC-1", 100.00)));

    SettlementResult result = session.settle().get();

    assertEquals(0, new BigDecimal("100.00").compareTo(result.getStoredValueAmountUsed()));
    assertEquals(0, BigDecimal.ZERO.compareTo(result.getCardAmountCharged()));
    assertEquals(
        "POI-GC-1",
        result.getPoiTransactionId(),
        "the gift card payment's reference must reach the result");
    assertEquals("APPR7", result.getApprovalCode());
    assertTrue(result.getCardPayments().isEmpty(), "a gift card payment is not a card payment");
    assertEquals(
        "POI-GC-1",
        result.toOriginalSaleRecord(null).getCardPoiTransactionId(),
        "the record keeps the gift card payment as its single payment reference");
    assertEquals(1, drainRequests().size(), "no card payment when the gift card covers it");

    // and the checkout is voidable via that reference
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
    SaleToPOIRequest reversal = nextRequest();
    assertEquals(
        "POI-GC-1",
        reversal
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void storedValueDeclineWithLowBalanceIsLabelledInsufficient() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"Refusal\","
                    + "\"AdditionalResponse\":\"currentBalance=5.00\"}}}}"));

    AtomicReference<SessionError> seen = new AtomicReference<>();
    session
        .settle()
        .onError(
            error -> {
              seen.set(error.getError());
              return SettlementRecovery.abort();
            })
        .getOrNull();

    assertEquals(SessionErrorCode.STORED_VALUE_INSUFFICIENT, seen.get().getCode());
    assertTrue(seen.get().getMessage().contains("5.00"));
  }

  @Test
  void storedValueHardDeclineStaysDeclined() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"Refusal\","
                    + "\"AdditionalResponse\":\"Card+is+deactivated\"}}}}"));

    AtomicReference<SessionError> seen = new AtomicReference<>();
    session
        .settle()
        .onError(
            error -> {
              seen.set(error.getError());
              return SettlementRecovery.abort();
            })
        .getOrNull();

    assertEquals(
        SessionErrorCode.DECLINED,
        seen.get().getCode(),
        "a hard decline must not masquerade as low balance");
  }

  // ─── Rollback ───

  @Test
  void cardDeclineUnwindsCommittedLoyaltyStepsInReverseOrder() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund

    AtomicReference<SessionError> seen = new AtomicReference<>();
    SettlementFlow flow =
        session
            .settle()
            .onError(
                error -> {
                  seen.set(error.getError());
                  return SettlementRecovery.abort();
                });

    assertNull(flow.getOrNull());
    assertEquals(SessionErrorCode.DECLINED, seen.get().getCode());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(5, requests.size());
    assertEquals(
        "RedemptionRefund",
        requests
            .get(3)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-RD-1",
        requests
            .get(3)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertNull(
        requests.get(3).getLoyaltyRequest().getSaleData().getSaleToPOIData(),
        "per the reversal contract the original transaction reference suffices");
    assertEquals(
        "RebateRefund",
        requests
            .get(4)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-RB-1",
        requests
            .get(4)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void skipFailedRebateContinuesWithPayment() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnavailableService\"}}}}"));
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnavailableService\"}}}}"));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result =
        session
            .settle()
            .onError(
                error -> {
                  assertEquals(SessionErrorCode.LOYALTY_UNAVAILABLE, error.getCode());
                  return SettlementRecovery.skip();
                })
            .get();

    assertTrue(result.isSuccess());
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getCardAmountCharged()));

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(4, requests.size());
    assertNotNull(
        requests.get(2).getPaymentRequest(),
        "each failed optional loyalty step is skipped before card payment");
  }

  @Test
  void skippedCommittedRebateDoesNotLeaveAReversedReference() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));

    SettlementResult result =
        session
            .settle(
                SettlementOptions.builder()
                    .loyalty(SettlementLoyalty.explicit(EnumSet.of(SettlementLoyalty.Step.REBATES)))
                    .build())
            .onMovement(
                movement -> {
                  if (movement.getStep() == SettlementStep.REBATE_REDEMPTION) {
                    throw new IllegalStateException("register rejected rebate");
                  }
                })
            .onError(
                failure -> {
                  assertEquals(SettlementStep.REBATE_REDEMPTION, failure.getStep());
                  return SettlementRecovery.skip();
                })
            .get();

    assertNull(result.getRebatePoiTransactionId());
    assertNull(result.getRebatePoiTransactionTimestamp());
    assertNull(
        result.toOriginalSaleRecord("98234").getRebatePoiTransactionId(),
        "the completed sale must not reference the reversed rebate");
    assertEquals(1, result.getMovements().size());
    assertEquals(SettlementStep.CARD_CHARGE, result.getMovements().get(0).getStep());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size());
    assertEquals(
        "RebateRefund",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  @Test
  void retryResendsOnlyTheFailedCardStepAndPreservesLoyalty() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    AtomicInteger failures = new AtomicInteger();
    SettlementResult result =
        session
            .settle()
            .onError(
                failure -> {
                  failures.incrementAndGet();
                  assertEquals(SettlementStep.CARD_CHARGE, failure.getStep());
                  assertEquals(0, new BigDecimal("85.00").compareTo(failure.getAmountDue()));
                  assertEquals(2, failure.getCommittedMovements().size());
                  return SettlementRecovery.retry();
                })
            .get();

    assertEquals(1, failures.get());
    assertEquals(0, new BigDecimal("85.00").compareTo(result.getCardAmountCharged()));
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(5, requests.size());
    assertNotNull(requests.get(2).getPaymentRequest());
    assertNotNull(requests.get(3).getPaymentRequest());
    assertTrue(requests.stream().noneMatch(request -> request.getReversalRequest() != null));
  }

  @Test
  void onErrorRunsBeforeAbortUnwindsCommittedSteps() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    AtomicReference<List<SaleToPOIRequest>> requestsSeenByHandler = new AtomicReference<>();

    assertThrows(
        SessionException.class,
        () ->
            session
                .settle()
                .onError(
                    failure -> {
                      assertEquals(2, failure.getCommittedMovements().size());
                      try {
                        requestsSeenByHandler.set(drainRequests());
                      } catch (Exception e) {
                        throw new AssertionError(e);
                      }
                      return SettlementRecovery.abort();
                    })
                .get());

    assertEquals(3, requestsSeenByHandler.get().size());
    assertTrue(
        requestsSeenByHandler.get().stream()
            .noneMatch(
                request ->
                    request.getReversalRequest() != null
                        || (request.getLoyaltyRequest() != null
                            && request
                                .getLoyaltyRequest()
                                .getLoyaltyTransaction()
                                .getLoyaltyTransactionType()
                                .toValue()
                                .endsWith("Refund"))));
    List<SaleToPOIRequest> unwindRequests = drainRequests();
    assertEquals(2, unwindRequests.size(), "unwind starts only after abort is returned");
    assertTrue(
        unwindRequests.stream()
            .allMatch(
                request ->
                    request
                        .getLoyaltyRequest()
                        .getLoyaltyTransaction()
                        .getLoyaltyTransactionType()
                        .toValue()
                        .endsWith("Refund")));
  }

  @Test
  void storedValueChargeCanBeSkippedWithoutUnwinding() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));

    SettlementResult result =
        session
            .settle()
            .onError(
                failure -> {
                  assertEquals(SettlementStep.STORED_VALUE_CHARGE, failure.getStep());
                  return SettlementRecovery.skip();
                })
            .get();

    assertEquals(0, BigDecimal.ZERO.compareTo(result.getStoredValueAmountUsed()));
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getCardAmountCharged()));
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size());
    assertNull(requests.get(1).getPaymentRequest().getPaymentData());
  }

  @Test
  void failedCardCanBeReplacedByExternalCashPayment() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    AtomicReference<com.bilt.pos.session.settlement.SettlementMovement> external =
        new AtomicReference<>();

    SettlementResult result =
        session
            .settle()
            .onExternallyPaid(external::set)
            .onError(
                failure ->
                    SettlementRecovery.external(
                        ExternalPayment.cash(failure.getAmountDue(), "DRAWER-42")))
            .get();

    assertEquals(0, BigDecimal.ZERO.compareTo(result.getCardAmountCharged()));
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getExternalPaymentAmount()));
    assertEquals(
        0, new BigDecimal("100.00").compareTo(result.getFinalBasket().getExternalPaymentTotal()));
    assertEquals(SettlementStep.EXTERNAL_PAYMENT, external.get().getStep());
    assertEquals("CASH", external.get().getExternalTenderType());
    assertEquals("DRAWER-42", external.get().getExternalReference());
    assertEquals(
        1, drainRequests().size(), "register-managed cash must send no second terminal payment");
  }

  @Test
  void externalPaymentMustEqualTheOutstandingCardTender() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(new MockResponse().setBody(paymentOk("POI-GC-1", 35.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle()
                    .onError(
                        error ->
                            error.getStep() == SettlementStep.CARD_CHARGE
                                ? SettlementRecovery.external(
                                    ExternalPayment.cash(new BigDecimal("64.00"), "DRAWER-42"))
                                : SettlementRecovery.abort())
                    .get());

    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertTrue(
        failure
            .getError()
            .getMessage()
            .contains("external payment 64.00 must equal the outstanding 65.00"));
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size());
    assertTrue(
        requests.stream().noneMatch(request -> request.getReversalRequest() != null),
        "invalid recovery must not silently unwind the stored-value tender");

    SessionException endFailure = assertThrows(SessionException.class, () -> session.end().get());
    assertTrue(
        endFailure.getError().getMessage().contains("rollback is incomplete"),
        "the earlier tender must remain guarded for explicit recovery");
    assertEquals(0, drainRequests().size());
  }

  @Test
  void externalPaymentCannotReplaceACardTenderWithCashback() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(new MockResponse().setBody(paymentOk("POI-GC-1", 35.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(SettlementOptions.builder().cashback(new BigDecimal("20.00")).build())
                    .onError(
                        error ->
                            error.getStep() == SettlementStep.CARD_CHARGE
                                ? SettlementRecovery.external(
                                    ExternalPayment.cash(error.getAmountDue(), "DRAWER-42"))
                                : SettlementRecovery.abort())
                    .get());

    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertTrue(
        failure
            .getError()
            .getMessage()
            .contains("cannot replace a card tender that includes cashback"));
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size());
    assertTrue(
        requests.stream().noneMatch(request -> request.getReversalRequest() != null),
        "invalid recovery must not silently unwind the stored-value tender");

    SessionException endFailure = assertThrows(SessionException.class, () -> session.end().get());
    assertTrue(
        endFailure.getError().getMessage().contains("rollback is incomplete"),
        "the earlier tender must remain guarded for explicit recovery");
    assertEquals(0, drainRequests().size());
  }

  @Test
  void finalCardTenderCannotBeSkipped() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle()
                    .onError(
                        error ->
                            error.getStep() == SettlementStep.CARD_CHARGE
                                ? SettlementRecovery.skip()
                                : SettlementRecovery.abort())
                    .get());

    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertTrue(failure.getError().getMessage().contains("required basket obligation"));
    assertEquals(1, drainRequests().size());
  }

  @Test
  void abandonTransfersCommittedMovementsAndLeavesBasketImmediatelyReusable() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    AtomicReference<AbandonedSettlementRecord> callbackRecord = new AtomicReference<>();

    SettlementFlow abandoned =
        session
            .settle()
            .onAbandoned(callbackRecord::set)
            .onError(failure -> SettlementRecovery.abandon());
    SessionException failure = assertThrows(SessionException.class, abandoned::get);

    assertEquals(SessionErrorCode.ABANDONED, failure.getError().getCode());
    assertSame(callbackRecord.get(), failure.getAbandonedSettlement());
    assertEquals(SettlementStep.CARD_CHARGE, callbackRecord.get().getFailure().getStep());
    assertEquals(2, callbackRecord.get().getCommittedMovements().size());
    assertEquals(1, session.basket().snapshot().getItemCount());
    List<SaleToPOIRequest> firstAttempt = drainRequests();
    assertEquals(3, firstAttempt.size());
    assertTrue(firstAttempt.stream().noneMatch(request -> request.getReversalRequest() != null));

    // No clear and no recovery guard: this is an independent settlement
    // whose potential duplication is now the register's responsibility.
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));
    assertTrue(session.settle().get().isSuccess());
    assertEquals(4, drainRequests().size());
  }

  @Test
  void storedValueChargeCanBeAbandoned() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () -> session.settle().onError(error -> SettlementRecovery.abandon()).get());

    assertEquals(SessionErrorCode.ABANDONED, failure.getError().getCode());
    assertEquals(
        SettlementStep.STORED_VALUE_CHARGE,
        failure.getAbandonedSettlement().getFailure().getStep());
  }

  @Test
  void indeterminateCardCanBeAbandonedAfterAutomaticStatusRecovery() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-UNKNOWN", 100.00)));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_WITHOUT_REPEATED_RESPONSE));
    AtomicInteger errorCalls = new AtomicInteger();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle()
                    .onError(
                        context -> {
                          errorCalls.incrementAndGet();
                          assertTrue(context.isIndeterminate());
                          assertTrue(
                              context
                                  .getMessage()
                                  .contains("could not resolve CARD_CHARGE request"));
                          return SettlementRecovery.abandon();
                        })
                    .get());

    assertTrue(failure.getAbandonedSettlement().getFailure().isIndeterminate());
    assertEquals(1, errorCalls.get());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size(), "automatic status recovery must precede the abandon decision");
    assertNotNull(requests.get(0).getPaymentRequest());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
  }

  @Test
  void indeterminateCardSuccessIsRecoveredBeforeOnError() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-STATUS", 100.00)));
    server.enqueue(
        new MockResponse().setBody(transactionStatusPaymentOk("POI-PAY-STATUS", 100.00)));
    AtomicInteger errorCalls = new AtomicInteger();

    SettlementResult result =
        session
            .settle()
            .onError(
                failure -> {
                  errorCalls.incrementAndGet();
                  return SettlementRecovery.abort();
                })
            .get();

    assertEquals("POI-PAY-STATUS", result.getPoiTransactionId());
    assertEquals(
        0, errorCalls.get(), "a recovered successful request must not be reported as a failure");
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size(), "status recovery must avoid a second payment request");
    assertNotNull(requests.get(0).getPaymentRequest());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
    assertEquals(
        requests.get(0).getMessageHeader().getServiceID(),
        requests.get(1).getTransactionStatusRequest().getMessageReference().getServiceID());
  }

  @Test
  void transactionStatusNotFoundReportsADefinitiveFailureBeforeRetry() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-UNKNOWN", 100.00)));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_NOT_FOUND));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 100.00)));
    AtomicReference<SettlementFailure> reported = new AtomicReference<>();

    SettlementResult result =
        session
            .settle()
            .onError(
                failure -> {
                  reported.set(failure);
                  return SettlementRecovery.retry();
                })
            .get();

    assertNotNull(reported.get());
    assertFalse(
        reported.get().isIndeterminate(),
        "NOT_FOUND establishes that the original request did not commit");
    assertEquals(SessionErrorCode.TIMEOUT, reported.get().getCode());
    assertEquals("POI-PAY-2", result.getPoiTransactionId());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size());
    assertNotNull(requests.get(0).getPaymentRequest());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
    assertNotNull(requests.get(2).getPaymentRequest());
  }

  private static final String PAYMENT_REPEATED_MESSAGE =
      "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"MessageFormat\","
          + "\"AdditionalResponse\":\"Repeated Message: ServiceID - X\"}}}}";

  @Test
  void paymentRefusedAsRepeatedMessageIsRecoveredByTransactionStatus() throws Exception {
    // e.g. the network recovery re-sent the Payment after the terminal restarted: the terminal
    // already holds that ServiceID (nexo Rule 5), and the original may have been approved
    session = start(sessionBuilder());
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_REPEATED_MESSAGE));
    server.enqueue(
        new MockResponse().setBody(transactionStatusPaymentOk("POI-PAY-ORIGINAL", 100.00)));
    AtomicInteger errorCalls = new AtomicInteger();

    SettlementResult result =
        session
            .settle()
            .onError(
                failure -> {
                  errorCalls.incrementAndGet();
                  return SettlementRecovery.retry();
                })
            .get();

    assertEquals("POI-PAY-ORIGINAL", result.getPoiTransactionId());
    assertEquals(0, errorCalls.get(), "the recovered original must not be reported as a failure");
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size(), "a Repeated Message refusal must not lead to a new Payment");
    assertNotNull(requests.get(0).getPaymentRequest());
    MessageReference reference =
        requests.get(1).getTransactionStatusRequest().getMessageReference();
    assertEquals(requests.get(0).getMessageHeader().getServiceID(), reference.getServiceID());
    assertEquals(MessageCategoryType.PAYMENT, reference.getMessageCategory());
    assertEquals("POS-LANE-3", reference.getSaleID());
    assertEquals("VictaLane-275839164", reference.getPoiid());
  }

  @Test
  void repeatedMessageNotFoundIsDefinitiveAndRetriesWithANewServiceId() throws Exception {
    session = start(sessionBuilder());
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_REPEATED_MESSAGE));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_NOT_FOUND));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 100.00)));
    AtomicReference<SettlementFailure> reported = new AtomicReference<>();

    SettlementResult result =
        session
            .settle()
            .onError(
                failure -> {
                  reported.set(failure);
                  return SettlementRecovery.retry();
                })
            .get();

    assertFalse(reported.get().isIndeterminate());
    assertEquals("POI-PAY-2", result.getPoiTransactionId());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
    assertNotEquals(
        requests.get(0).getMessageHeader().getServiceID(),
        requests.get(2).getMessageHeader().getServiceID(),
        "a new Payment must never reuse the refused ServiceID");
  }

  @Test
  void repeatedAnswerOfAnotherSaleIsNotTakenAsThisPayment() throws Exception {
    session = start(sessionBuilder());
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_REPEATED_MESSAGE));
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
                    + "\"Response\":{\"Result\":\"Success\"},"
                    + "\"RepeatedMessageResponse\":{"
                    + "\"MessageHeader\":{\"MessageCategory\":\"Payment\"},"
                    + "\"RepeatedResponseMessageBody\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Success\"},"
                    + "\"SaleData\":{\"SaleTransactionID\":{\"TransactionID\":\"OLD-SALE\","
                    + "\"TimeStamp\":\"2025-01-01T10:00:00Z\"}},"
                    + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-OLD\","
                    + "\"TimeStamp\":\"2025-01-01T10:00:03Z\"}},"
                    + "\"PaymentResult\":{\"AmountsResp\":{"
                    + "\"Currency\":\"USD\",\"AuthorizedAmount\":100.0}}"
                    + "}}}}}}"));
    server.enqueue(new MockResponse()); // the Abort
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_NOT_FOUND));
    AtomicReference<SettlementFailure> reported = new AtomicReference<>();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle()
                    .onError(
                        f -> {
                          reported.set(f);
                          return SettlementRecovery.abort();
                        })
                    .get());

    assertTrue(
        reported.get().isIndeterminate(), "another sale's answer leaves the outcome unknown");
    assertTrue(failure.getError().getMessage().contains("OLD-SALE"));
    assertAbortedOnceUnresolved(drainRequests());
  }

  /**
   * The payment, the status check that could not resolve it, then the abort's Abort for it and the
   * status check after the Abort; nothing is charged again while the outcome is unknown.
   */
  private static void assertAbortedOnceUnresolved(List<SaleToPOIRequest> requests) {
    assertEquals(4, requests.size(), "nothing is charged again while the outcome is unknown");
    String paymentServiceId = requests.get(0).getMessageHeader().getServiceID();
    assertNotNull(requests.get(0).getPaymentRequest());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
    assertEquals(
        paymentServiceId, requests.get(2).getAbortRequest().getMessageReference().getServiceID());
    assertEquals(
        paymentServiceId,
        requests.get(3).getTransactionStatusRequest().getMessageReference().getServiceID());
  }

  /** A TransactionStatus success repeating {@code response}, a full SaleToPOIResponse. */
  private static String transactionStatusRepeating(String category, String response) {
    return "{\"SaleToPOIResponse\":{\"TransactionStatusResponse\":{"
        + "\"Response\":{\"Result\":\"Success\"},"
        + "\"RepeatedMessageResponse\":{"
        + "\"MessageHeader\":{\"MessageCategory\":\""
        + category
        + "\"},"
        + "\"RepeatedResponseMessageBody\":{"
        + response.substring("{\"SaleToPOIResponse\":{".length(), response.length() - 1)
        + "}}}}";
  }

  /** A repeated card approval of 100.00 for sale ORDER-42 at {@code timestamp}. */
  private static String repeatedApprovalOfOrder42(String timestamp) {
    return transactionStatusRepeating(
        "Payment",
        "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
            + "\"Response\":{\"Result\":\"Success\"},"
            + "\"SaleData\":{\"SaleTransactionID\":{\"TransactionID\":\"ORDER-42\","
            + "\"TimeStamp\":\""
            + timestamp
            + "\"}},"
            + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-ORDER-42\","
            + "\"TimeStamp\":\"2026-07-20T10:00:03Z\"}},"
            + "\"PaymentResult\":{\"AmountsResp\":{"
            + "\"Currency\":\"USD\",\"AuthorizedAmount\":100.0}}}}}");
  }

  @Test
  void repeatedAnswerOfTheSameSaleIsTakenAsThisPayment() throws Exception {
    addHundredDollarItem();
    String timestamp = session.basket().snapshot().getSaleTransactionID().getTimeStamp();
    server.enqueue(new MockResponse().setBody(PAYMENT_REPEATED_MESSAGE));
    server.enqueue(new MockResponse().setBody(repeatedApprovalOfOrder42(timestamp)));

    SettlementResult result =
        session
            .settle()
            .beforeStep(ctx -> "ORDER-42")
            .onError(failure -> SettlementRecovery.abort())
            .get();

    assertEquals("POI-ORDER-42", result.getPoiTransactionId());
    assertEquals(2, drainRequests().size());
  }

  @Test
  void repeatedAnswerOfTheSameOrderNumberAtAnotherTimeIsNotTakenAsThisPayment() throws Exception {
    // a register that reuses its order numbers: same SaleTransactionID, another sale
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_REPEATED_MESSAGE));
    server.enqueue(new MockResponse().setBody(repeatedApprovalOfOrder42("2025-01-01T10:00:00Z")));
    server.enqueue(new MockResponse()); // the Abort
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_NOT_FOUND));
    AtomicReference<SettlementFailure> reported = new AtomicReference<>();

    assertThrows(
        SessionException.class,
        () ->
            session
                .settle()
                .beforeStep(ctx -> "ORDER-42")
                .onError(
                    failure -> {
                      reported.set(failure);
                      return SettlementRecovery.abort();
                    })
                .get());

    assertTrue(reported.get().isIndeterminate());
    assertTrue(reported.get().getMessage().contains("2025-01-01T10:00:00Z"));
    assertAbortedOnceUnresolved(drainRequests());
  }

  @Test
  void recoveredMessageFormatFailureIsDefinitive() throws Exception {
    // only a live refusal can hide a processed request: a repeated one is the original's answer
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-UNKNOWN", 100.00)));
    server.enqueue(
        new MockResponse()
            .setBody(transactionStatusRepeating("Payment", PAYMENT_REPEATED_MESSAGE)));
    AtomicReference<SettlementFailure> reported = new AtomicReference<>();

    assertThrows(
        SessionException.class,
        () ->
            session
                .settle()
                .onError(
                    failure -> {
                      reported.set(failure);
                      return SettlementRecovery.abort();
                    })
                .get());

    assertFalse(reported.get().isIndeterminate());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size(), "a repeated MessageFormat answer is not asked about again");
    assertNotNull(requests.get(1).getTransactionStatusRequest());
  }

  @Test
  void loyaltyRefusedAsRepeatedMessageIsRecoveredByTransactionStatus() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{\"Response\":{"
                    + "\"Result\":\"Failure\",\"ErrorCondition\":\"MessageFormat\","
                    + "\"AdditionalResponse\":\"Repeated Message: ServiceID - X\"}}}}"));
    server.enqueue(new MockResponse().setBody(transactionStatusRepeating("Loyalty", REBATE_OK)));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result = session.settle().onError(failure -> SettlementRecovery.retry()).get();

    assertEquals("POI-PAY-1", result.getPoiTransactionId());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(5, requests.size(), "the rebate must not be sent a second time");
    assertNotNull(requests.get(0).getLoyaltyRequest());
    MessageReference reference =
        requests.get(1).getTransactionStatusRequest().getMessageReference();
    assertEquals(requests.get(0).getMessageHeader().getServiceID(), reference.getServiceID());
    assertEquals(MessageCategoryType.LOYALTY, reference.getMessageCategory());
  }

  @Test
  void recoveredCardFailureIsReportedAsDefinitiveBeforeExternalPayment() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-UNKNOWN", 100.00)));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_PAYMENT_DECLINED));
    AtomicReference<SettlementFailure> reported = new AtomicReference<>();

    SettlementResult result =
        session
            .settle()
            .onError(
                failure -> {
                  reported.set(failure);
                  return SettlementRecovery.external(
                      ExternalPayment.cash(failure.getAmountDue(), "DRAWER-42"));
                })
            .get();

    assertNotNull(reported.get());
    assertFalse(reported.get().isIndeterminate());
    assertEquals(SessionErrorCode.DECLINED, reported.get().getCode());
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getExternalPaymentAmount()));
    assertEquals(0, BigDecimal.ZERO.compareTo(result.getCardAmountCharged()));
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        2, requests.size(), "the external tender must not send another terminal payment request");
    assertNotNull(requests.get(0).getPaymentRequest());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
    String originalServiceId = requests.get(0).getMessageHeader().getServiceID();
    assertEquals(originalServiceId, reported.get().getServiceId());
    assertEquals(
        originalServiceId,
        requests.get(1).getTransactionStatusRequest().getMessageReference().getServiceID());
  }

  @Test
  void retryAfterUnresolvedStatusChecksStatusAgainWithoutResendingPayment() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-UNKNOWN", 100.00)));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_WITHOUT_REPEATED_RESPONSE));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_NOT_FOUND));
    List<SettlementFailure> failures = new ArrayList<>();

    SettlementResult result =
        session
            .settle()
            .onError(
                failure -> {
                  failures.add(failure);
                  return failure.isIndeterminate()
                      ? SettlementRecovery.retry()
                      : SettlementRecovery.external(
                          ExternalPayment.cash(failure.getAmountDue(), "DRAWER-42"));
                })
            .get();

    assertEquals(2, failures.size());
    assertTrue(failures.get(0).isIndeterminate());
    assertFalse(failures.get(1).isIndeterminate());
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getExternalPaymentAmount()));
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size());
    assertNotNull(requests.get(0).getPaymentRequest());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
    assertNotNull(requests.get(2).getTransactionStatusRequest());
  }

  @Test
  void externalPaymentCannotReplaceAnUnresolvedCardRequest() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-UNKNOWN", 100.00)));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_WITHOUT_REPEATED_RESPONSE));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle()
                    .onError(
                        context -> {
                          if (context.getStep() == null) {
                            return SettlementRecovery.abort();
                          }
                          assertTrue(context.isIndeterminate());
                          return SettlementRecovery.external(
                              ExternalPayment.cash(context.getAmountDue(), "DRAWER-42"));
                        })
                    .get());

    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertTrue(
        failure
            .getError()
            .getMessage()
            .contains("cannot proceed while TransactionStatus has not resolved"));
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size());
    assertNotNull(requests.get(0).getPaymentRequest());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
  }

  @Test
  void recoveredCardChargeCompletesBeforeRequestingExternalPayment() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-STATUS", 100.00)));
    server.enqueue(
        new MockResponse().setBody(transactionStatusPaymentOk("POI-PAY-STATUS", 100.00)));
    AtomicReference<SettlementMovement> card = new AtomicReference<>();
    AtomicInteger externalCalls = new AtomicInteger();
    AtomicInteger errorCalls = new AtomicInteger();

    SettlementResult result =
        session
            .settle()
            .onCardCharged(card::set)
            .onExternallyPaid(ignored -> externalCalls.incrementAndGet())
            .onError(
                failure -> {
                  errorCalls.incrementAndGet();
                  return SettlementRecovery.external(
                      ExternalPayment.cash(failure.getAmountDue(), "DRAWER-42"));
                })
            .get();

    assertNotNull(card.get(), "the recovered card charge must be delivered");
    assertEquals(SettlementStep.CARD_CHARGE, card.get().getStep());
    assertEquals("POI-PAY-STATUS", card.get().getPoiTransactionId());
    assertEquals(
        0, errorCalls.get(), "the register must not be asked to collect an external tender");
    assertEquals(0, externalCalls.get(), "no external tender must be recorded");
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getCardAmountCharged()));
    assertEquals(0, BigDecimal.ZERO.compareTo(result.getExternalPaymentAmount()));
    assertEquals(1, result.getMovements().size());
    assertEquals(SettlementStep.CARD_CHARGE, result.getMovements().get(0).getStep());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        2, requests.size(), "status recovery must not record or send another payment request");
    assertNotNull(requests.get(0).getPaymentRequest());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
  }

  @Test
  void indeterminateCardRecoveryPollsWhileTransactionIsInProgress() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-STATUS", 100.00)));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_IN_PROGRESS));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_IN_PROGRESS));
    server.enqueue(
        new MockResponse().setBody(transactionStatusPaymentOk("POI-PAY-STATUS", 100.00)));
    AtomicInteger errorCalls = new AtomicInteger();

    SettlementResult result =
        session
            .settle()
            .onError(
                failure -> {
                  errorCalls.incrementAndGet();
                  return SettlementRecovery.abort();
                })
            .get();

    assertEquals("POI-PAY-STATUS", result.getPoiTransactionId());
    assertEquals(0, errorCalls.get());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(4, requests.size(), "the payment and three bounded status checks must be sent");
    assertNotNull(requests.get(0).getPaymentRequest());
    Set<String> statusServiceIds = new HashSet<>();
    for (int i = 1; i < requests.size(); i++) {
      SaleToPOIRequest status = requests.get(i);
      assertNotNull(status.getTransactionStatusRequest());
      assertEquals(
          requests.get(0).getMessageHeader().getServiceID(),
          status.getTransactionStatusRequest().getMessageReference().getServiceID());
      statusServiceIds.add(status.getMessageHeader().getServiceID());
    }
    assertEquals(3, statusServiceIds.size(), "each status poll must have a fresh ServiceID");
  }

  /**
   * Loses the answer to a 100.00 card payment, answers its five TransactionStatus polls with
   * InProgress, has the register abort, then answers the Abort and serves {@code afterAbort}.
   */
  private SessionException abortWhileCardInProgress(
      List<SettlementMovement> movements, String... afterAbort) throws Exception {
    SessionException failure =
        abortWhileCardInProgress((id, category) -> {}, movements, afterAbort);
    assertEquals(SessionErrorCode.TIMEOUT, failure.getError().getCode());
    assertEquals("InProgress", failure.getError().getNexoErrorCondition());
    assertTrue(failure.getError().getMessage().contains("after 5 TransactionStatus attempts"));
    return failure;
  }

  private SessionException abortWhileCardInProgress(
      ServiceIdListener serviceIds, List<SettlementMovement> movements, String... afterAbort)
      throws Exception {
    return abortWhileCardInProgress(serviceIds, SettlementRecovery::abort, movements, afterAbort);
  }

  private SessionException abortWhileCardInProgress(
      ServiceIdListener serviceIds,
      java.util.function.Supplier<SettlementRecovery> decision,
      List<SettlementMovement> movements,
      String... afterAbort)
      throws Exception {
    session =
        start(
            sessionBuilder()
                .serviceIdListener(serviceIds)
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofSeconds(1))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(2, TimeUnit.SECONDS)
            .setBody(paymentOk("POI-PAY-UNKNOWN", 100.00)));
    for (int i = 0; i < 5; i++) {
      server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_IN_PROGRESS));
    }
    server.enqueue(new MockResponse()); // the Abort
    for (String body : afterAbort) {
      server.enqueue(new MockResponse().setBody(body));
    }
    AtomicReference<SettlementFailure> reported = new AtomicReference<>();
    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle()
                    .onMovement(movements::add)
                    .onError(
                        context -> {
                          reported.set(context);
                          return decision.get();
                        })
                    .get());
    assertTrue(reported.get().isIndeterminate());
    return failure;
  }

  /**
   * Checks the payment, its five status polls, then the Abort for it and the status poll after the
   * Abort, which all reference the payment; returns the requests after those.
   */
  private List<SaleToPOIRequest> assertAbortedAfterStatus(List<SaleToPOIRequest> requests) {
    String paymentServiceId = requests.get(0).getMessageHeader().getServiceID();
    assertNotNull(requests.get(0).getPaymentRequest());
    for (int i = 1; i <= 5; i++) {
      assertEquals(
          paymentServiceId,
          requests.get(i).getTransactionStatusRequest().getMessageReference().getServiceID());
    }
    MessageReference aborted = requests.get(6).getAbortRequest().getMessageReference();
    assertEquals(paymentServiceId, aborted.getServiceID());
    assertEquals(MessageCategoryType.PAYMENT, aborted.getMessageCategory());
    assertEquals("POS-LANE-3", aborted.getSaleID());
    assertEquals(
        paymentServiceId,
        requests.get(7).getTransactionStatusRequest().getMessageReference().getServiceID());
    for (SaleToPOIRequest request : requests) {
      assertTrue(
          request.getPaymentRequest() == null || request == requests.get(0),
          "the payment must never be sent again");
    }
    return requests.subList(8, requests.size());
  }

  @Test
  void abortAfterInProgressAbortsThePaymentAndFindsItAborted() throws Exception {
    List<SettlementMovement> movements = new ArrayList<>();
    SessionException failure =
        abortWhileCardInProgress(movements, TRANSACTION_STATUS_PAYMENT_ABORTED);

    assertFalse(failure.getError().getMessage().contains("still standing"));
    assertTrue(assertAbortedAfterStatus(drainRequests()).isEmpty());
    assertTrue(movements.isEmpty(), "an aborted payment moved nothing");
  }

  @Test
  void abortAfterInProgressSendsNothingMoreWhenThePaymentIsNotFound() throws Exception {
    List<SettlementMovement> movements = new ArrayList<>();
    SessionException failure = abortWhileCardInProgress(movements, TRANSACTION_STATUS_NOT_FOUND);

    assertFalse(failure.getError().getMessage().contains("still standing"));
    assertTrue(assertAbortedAfterStatus(drainRequests()).isEmpty());
    assertTrue(movements.isEmpty());
  }

  @Test
  void abortAfterInProgressReversesAPaymentApprovedAfterAll() throws Exception {
    List<SettlementMovement> movements = new ArrayList<>();
    SessionException failure =
        abortWhileCardInProgress(
            movements, transactionStatusPaymentOk("POI-PAY-LATE", 100.00), REVERSAL_OK);

    assertFalse(failure.getError().getMessage().contains("still standing"));
    List<SaleToPOIRequest> after = assertAbortedAfterStatus(drainRequests());
    assertEquals(1, after.size(), "the late approval is reversed, and nothing else is sent");
    assertEquals(
        "POI-PAY-LATE",
        after
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(2, movements.size(), "the register sees the late charge and its reversal");
    assertEquals("POI-PAY-LATE", movements.get(0).getPoiTransactionId());
    assertTrue(movements.get(1).isReversal());
    assertEquals(movements.get(0), movements.get(1).getReversedMovement());
  }

  @Test
  void abortAfterInProgressKeepsPollingWhileTheTerminalEndsThePayment() throws Exception {
    List<SettlementMovement> movements = new ArrayList<>();
    String[] afterAbort = new String[8];
    java.util.Arrays.fill(afterAbort, TRANSACTION_STATUS_IN_PROGRESS);
    afterAbort[6] = transactionStatusPaymentOk("POI-PAY-LATE", 100.00);
    afterAbort[7] = REVERSAL_OK;
    abortWhileCardInProgress(movements, afterAbort);

    List<SaleToPOIRequest> after = assertAbortedAfterStatus(drainRequests());
    assertEquals(7, after.size(), "six more status checks after the Abort, then the reversal");
    for (int i = 0; i < 6; i++) {
      assertNotNull(after.get(i).getTransactionStatusRequest());
    }
    assertNotNull(after.get(6).getReversalRequest());
  }

  @Test
  void abortAfterInProgressKeepsThePaymentStandingWhenTheAbortCannotBeBuilt() throws Exception {
    List<SettlementMovement> movements = new ArrayList<>();
    SessionException failure =
        abortWhileCardInProgress(
            (id, category) -> {
              if (category == MessageCategoryType.ABORT) {
                throw new IllegalStateException("register refused the Abort's ServiceID");
              }
            },
            movements);

    // with no Abort sent, the status check after it gets the empty answer queued for the Abort
    assertTrue(
        failure.getError().getMessage().contains("CARD_CHARGE is still standing"),
        failure.getError().getMessage());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(7, requests.size(), "the payment, its five status checks and one after");
    assertNull(requests.get(6).getAbortRequest(), "no Abort could be sent");
    assertNotNull(requests.get(6).getTransactionStatusRequest());
  }

  @Test
  void abortAfterInProgressKeepsAPaymentWithAnUnreadableOutcomeStanding() throws Exception {
    List<SettlementMovement> movements = new ArrayList<>();
    SessionException failure =
        abortWhileCardInProgress(movements, TRANSACTION_STATUS_PAYMENT_WITHOUT_RESULT);

    assertTrue(
        failure.getError().getMessage().contains("CARD_CHARGE is still standing"),
        failure.getError().getMessage());
    assertTrue(assertAbortedAfterStatus(drainRequests()).isEmpty());
    assertTrue(movements.isEmpty());
  }

  @Test
  void aThrowingOnErrorAfterInProgressAbortsAndReversesTheLateApproval() throws Exception {
    List<SettlementMovement> movements = new ArrayList<>();
    SessionException failure =
        abortWhileCardInProgress(
            (id, category) -> {},
            () -> {
              throw new IllegalStateException("register crashed");
            },
            movements,
            transactionStatusPaymentOk("POI-PAY-LATE", 100.00),
            REVERSAL_OK);

    assertTrue(failure.getError().getMessage().contains("onError handler threw"));
    List<SaleToPOIRequest> after = assertAbortedAfterStatus(drainRequests());
    assertEquals(1, after.size());
    assertNotNull(after.get(0).getReversalRequest());
  }

  @Test
  void abortAfterInProgressKeepsAnUnresolvedPaymentStanding() throws Exception {
    List<SettlementMovement> movements = new ArrayList<>();
    SessionException failure =
        abortWhileCardInProgress(movements, TRANSACTION_STATUS_WITHOUT_REPEATED_RESPONSE);

    assertTrue(
        failure.getError().getMessage().contains("CARD_CHARGE is still standing"),
        failure.getError().getMessage());
    assertTrue(assertAbortedAfterStatus(drainRequests()).isEmpty());

    // voiding the failed session asks again, and reverses the payment the terminal approved
    server.enqueue(new MockResponse().setBody(transactionStatusPaymentOk("POI-PAY-LATE", 100.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    assertTrue(session.voidTransaction().get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size());
    assertNotNull(requests.get(0).getTransactionStatusRequest());
    assertEquals(
        "POI-PAY-LATE",
        requests
            .get(1)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void indeterminateCardDoesNotResendWhenStatusCannotResolve() throws Exception {
    session =
        start(
            sessionBuilder()
                .client(
                    BiltNexoTerminalClient.builder()
                        .endpoint(server.url("/nexo").toString())
                        .readTimeout(Duration.ofMillis(100))
                        .disableRecoveryOnNetworkError()
                        .build()));
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(paymentOk("POI-PAY-STATUS", 100.00)));
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_WITHOUT_REPEATED_RESPONSE));
    server.enqueue(new MockResponse()); // the Abort
    server.enqueue(new MockResponse().setBody(TRANSACTION_STATUS_NOT_FOUND));
    AtomicInteger failures = new AtomicInteger();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle()
                    .onError(
                        context -> {
                          failures.incrementAndGet();
                          assertTrue(context.isIndeterminate());
                          return SettlementRecovery.abort();
                        })
                    .get());

    assertEquals(SessionErrorCode.TERMINAL_ERROR, failure.getError().getCode());
    assertTrue(failure.getError().getMessage().contains("RepeatedMessageResponse"));
    assertEquals(1, failures.get());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        4, requests.size(), "an inconclusive status response must never cause a duplicate payment");
    assertNotNull(requests.get(0).getPaymentRequest());
    assertNotNull(requests.get(1).getTransactionStatusRequest());
    // an unresolved request may still be running: the abort aborts it and asks again
    assertEquals(
        requests.get(0).getMessageHeader().getServiceID(),
        requests.get(2).getAbortRequest().getMessageReference().getServiceID());
    assertNotNull(requests.get(3).getTransactionStatusRequest());
  }

  @Test
  void registerCanStopRetryingWithAbort() throws Exception {
    addHundredDollarItem();
    for (int i = 0; i < 4; i++) {
      server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    }

    AtomicInteger errorCalls = new AtomicInteger();
    SettlementFlow flow =
        session
            .settle()
            .onError(
                error -> {
                  return errorCalls.incrementAndGet() < 4
                      ? SettlementRecovery.retry()
                      : SettlementRecovery.abort();
                });

    SessionException failure = assertThrows(SessionException.class, flow::get);
    assertEquals(SessionErrorCode.DECLINED, failure.getError().getCode());
    assertEquals(4, errorCalls.get());
    assertEquals(5, server.getRequestCount(), "four attempts plus the session start");
  }

  @Test
  void staleAbortFlagDoesNotKillAPaymentRetry() throws Exception {
    addHundredDollarItem();

    // abort() races a decline: the payment failure completes on its own
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    session
        .settle()
        .onError(
            error -> {
              session.abort().executeSync(); // deferred: the payment thread owns the outcome
              return SettlementRecovery.abort();
            })
        .getOrNull();

    // the leftover flag must not abort the legitimate retry
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 100.00)));
    assertTrue(session.settle().get().isSuccess());
  }

  @Test
  void basketCanBeAdjustedAfterAFailedPayment() throws Exception {
    addHundredDollarItem();
    session
        .basket()
        .addItem(BasketItem.sale("SKU-2", "Expensive Item", 1, new BigDecimal("50.00")));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    session.settle().getOrNull();

    // the customer drops an item and the register retries
    session.basket().removeItemBySku("SKU-2");

    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 100.00)));
    SettlementResult result = session.settle().get();
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getCardAmountCharged()));
  }

  @Test
  void basketCanBeEmptiedAfterAFailedPayment() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    session.settle().getOrNull();

    session.basket().removeItemBySku("SKU-1");
  }

  @Test
  void failedPaymentCanBeRetriedWithNewPayCall() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    session.settle().getOrNull();

    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 100.00)));
    SettlementResult result = session.settle().get();

    assertTrue(result.isSuccess());
  }

  @Test
  void underAuthorizedCardPaymentIsReversedAndFailsOnceTheAutomaticRequestsRunOut()
      throws Exception {
    addHundredDollarItem();

    // without onPartialCardApproval the SDK asks for the shortfall on up to
    // MAX_AUTOMATIC_CARD_REQUESTS card requests: 60 of 100, then 20 of 40, then 10 of 20
    server.enqueue(new MockResponse().setBody(partialCardPayment("POI-PAY-1", 60.00)));
    server.enqueue(new MockResponse().setBody(partialCardPayment("POI-PAY-2", 20.00)));
    server.enqueue(new MockResponse().setBody(partialCardPayment("POI-PAY-3", 10.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    AtomicReference<SettlementFailure> seen = new AtomicReference<>();
    SettlementFlow flow =
        session
            .settle()
            .onError(
                error -> {
                  seen.set(error);
                  return SettlementRecovery.abort();
                });

    assertNull(flow.getOrNull());
    assertEquals(SessionErrorCode.DECLINED, seen.get().getCode());
    assertEquals(
        "the card payment authorized only 10.00 of the requested 20.00", seen.get().getMessage());
    assertEquals(0, new BigDecimal("20.00").compareTo(seen.get().getAmountDue()));

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(6, requests.size());
    assertEquals(
        List.of("POI-PAY-3", "POI-PAY-2", "POI-PAY-1"),
        requests.subList(3, 6).stream()
            .map(
                request ->
                    request
                        .getReversalRequest()
                        .getOriginalPOITransaction()
                        .getPoiTransactionID()
                        .getTransactionID())
            .collect(java.util.stream.Collectors.toList()),
        "every partial authorization must be reversed");
  }

  @Test
  void abandoningUnderAuthorizedCardReportsTheStandingMovementHonestly() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(partialCardPayment("POI-PAY-1", 60.00)));
    server.enqueue(new MockResponse().setBody(partialCardPayment("POI-PAY-2", 20.00)));
    server.enqueue(new MockResponse().setBody(partialCardPayment("POI-PAY-3", 10.00)));

    SessionException abandoned =
        assertThrows(
            SessionException.class,
            () -> session.settle().onError(ignored -> SettlementRecovery.abandon()).get());

    SettlementFailure failure = abandoned.getAbandonedSettlement().getFailure();
    assertEquals(SessionErrorCode.DECLINED, failure.getCode());
    assertEquals(
        "the card payment authorized only 10.00 of the requested 20.00", failure.getMessage());
    assertEquals(3, failure.getCommittedMovements().size());
    assertEquals(SettlementStep.CARD_CHARGE, failure.getCommittedMovements().get(2).getStep());
    assertEquals("POI-PAY-3", failure.getCommittedMovements().get(2).getPoiTransactionId());
    assertEquals(
        3, drainRequests().size(), "abandon must leave the partial authorizations standing");
  }

  @Test
  void retryResetsOnlyAPartiallyCommittedFailedCardStep() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(partialCardPayment("POI-PAY-1", 60.00)));
    server.enqueue(new MockResponse().setBody(partialCardPayment("POI-PAY-2", 20.00)));
    server.enqueue(new MockResponse().setBody(partialCardPayment("POI-PAY-3", 10.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-4", 20.00)));

    SettlementResult result = session.settle().onError(error -> SettlementRecovery.retry()).get();

    assertEquals("POI-PAY-1", result.getPoiTransactionId());
    assertEquals(
        List.of("POI-PAY-1", "POI-PAY-2", "POI-PAY-4"),
        result.getMovements().stream()
            .map(SettlementMovement::getPoiTransactionId)
            .collect(java.util.stream.Collectors.toList()),
        "the reversed partial authorization must leave the final ledger");
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getCardAmountCharged()));
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(5, requests.size());
    assertEquals(
        "POI-PAY-3",
        requests
            .get(3)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID(),
        "retry reverses only the failed request, the last partial");
    assertEquals(
        20.00,
        requests
            .get(4)
            .getPaymentRequest()
            .getPaymentTransaction()
            .getAmountsReq()
            .getRequestedAmount());
  }

  private static String partialCardPayment(String poiTxn, double authorized) {
    return "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
        + "\"Response\":{\"Result\":\"Partial\"},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + poiTxn
        + "\"}},"
        + "\"PaymentResult\":{\"AmountsResp\":{\"AuthorizedAmount\":"
        + authorized
        + "}}}}}";
  }

  @Test
  void throwingHandlerUnwindsCommittedStepsAndFailsTheSession() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund

    AtomicReference<SessionError> seen = new AtomicReference<>();
    SettlementFlow flow =
        session
            .settle()
            .onRebatesRedeemed(
                rebates -> {
                  throw new NullPointerException("register bug");
                })
            .onError(
                error -> {
                  seen.set(error.getError());
                  return SettlementRecovery.abort();
                });

    assertNull(flow.getOrNull());
    assertEquals(SessionErrorCode.UNKNOWN, seen.get().getCode());
    assertTrue(seen.get().getCause() instanceof NullPointerException);

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size());
    assertEquals(
        "RebateRefund",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue(),
        "the committed rebate must be unwound");

    // and the register can retry once the bug is out of the way. It
    // disables the optional redemption steps but keeps award enabled.
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 100.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));
    assertTrue(
        session
            .settle(
                SettlementOptions.builder()
                    .loyalty(SettlementLoyalty.explicit(EnumSet.of(SettlementLoyalty.Step.AWARD)))
                    .build())
            .get()
            .isSuccess());
  }

  @Test
  void throwingAwardHandlerConsultsOnErrorBeforeUnwinding() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    AtomicReference<SettlementFailure> seen = new AtomicReference<>();
    SettlementFlow flow =
        session
            .settle(
                SettlementOptions.builder()
                    .loyalty(SettlementLoyalty.explicit(EnumSet.of(SettlementLoyalty.Step.AWARD)))
                    .build())
            .onAwarded(
                movement -> {
                  throw new IllegalStateException("register award bug");
                })
            .onError(
                failure -> {
                  seen.set(failure);
                  return SettlementRecovery.abort();
                });

    assertNull(flow.getOrNull());
    assertEquals(SettlementStep.AWARD, seen.get().getStep());
    assertEquals(SessionErrorCode.UNKNOWN, seen.get().getError().getCode());
    assertTrue(seen.get().getError().getCause() instanceof IllegalStateException);
    assertEquals(
        2,
        seen.get().getCommittedMovements().size(),
        "onError must see the card and award before abort unwinds them");

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(4, requests.size());
    assertEquals(
        "AwardRefund",
        requests
            .get(2)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-PAY-1",
        requests
            .get(3)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void throwingAwardBeforeStepConsultsOnErrorAndUnwindsTender() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    AtomicReference<SettlementFailure> seen = new AtomicReference<>();
    SettlementFlow flow =
        session
            .settle(
                SettlementOptions.builder()
                    .loyalty(SettlementLoyalty.explicit(EnumSet.of(SettlementLoyalty.Step.AWARD)))
                    .build())
            .beforeStep(
                context -> {
                  if (context.getStep() == SettlementStep.AWARD) {
                    throw new IllegalStateException("register before-award bug");
                  }
                  return context.getDefaultTransactionId();
                })
            .onError(
                failure -> {
                  seen.set(failure);
                  return SettlementRecovery.abort();
                });

    assertNull(flow.getOrNull());
    assertEquals(SettlementStep.AWARD, seen.get().getStep());
    assertTrue(seen.get().getError().getCause() instanceof IllegalStateException);

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size(), "award must fail before reaching the terminal");
    assertNotNull(requests.get(0).getPaymentRequest());
    assertEquals(
        "POI-PAY-1",
        requests
            .get(1)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void throwingExternalPaymentHandlerConsultsOnErrorAndUnwindsEarlierTender() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(new MockResponse().setBody(paymentOk("POI-GC-1", 35.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    List<SettlementFailure> failures = new ArrayList<>();
    SettlementFlow flow =
        session
            .settle()
            .onExternallyPaid(
                movement -> {
                  throw new IllegalStateException("register cash bug");
                })
            .onError(
                failure -> {
                  failures.add(failure);
                  if (failure.getStep() == SettlementStep.CARD_CHARGE) {
                    return SettlementRecovery.external(
                        ExternalPayment.cash(failure.getAmountDue(), "DRAWER-42"));
                  }
                  return SettlementRecovery.abort();
                });

    assertNull(flow.getOrNull());
    assertEquals(2, failures.size());
    assertEquals(SettlementStep.CARD_CHARGE, failures.get(0).getStep());
    assertEquals(SettlementStep.EXTERNAL_PAYMENT, failures.get(1).getStep());
    assertTrue(failures.get(1).getError().getCause() instanceof IllegalStateException);

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size(), "external payment itself sends no terminal request");
    assertEquals(
        "POI-GC-1",
        requests
            .get(2)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID(),
        "abort must unwind the earlier stored-value tender");
  }

  @Test
  void throwingExternalPaymentHandlerCanRetryWithoutDuplicatingTheMovement() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    AtomicInteger deliveries = new AtomicInteger();
    List<SettlementStep> failedSteps = new ArrayList<>();
    SettlementResult result =
        session
            .settle()
            .onExternallyPaid(
                movement -> {
                  if (deliveries.incrementAndGet() == 1) {
                    throw new IllegalStateException("register cash bug");
                  }
                })
            .onError(
                failure -> {
                  failedSteps.add(failure.getStep());
                  if (failure.getStep() == SettlementStep.CARD_CHARGE) {
                    return SettlementRecovery.external(
                        ExternalPayment.cash(failure.getAmountDue(), "DRAWER-42"));
                  }
                  return SettlementRecovery.retry();
                })
            .get();

    assertEquals(List.of(SettlementStep.CARD_CHARGE, SettlementStep.EXTERNAL_PAYMENT), failedSteps);
    assertEquals(2, deliveries.get());
    assertEquals(
        1,
        result.getMovements().size(),
        "retry must discard the failed external movement checkpoint");
    assertEquals(SettlementStep.EXTERNAL_PAYMENT, result.getMovements().get(0).getStep());
    assertEquals(0, new BigDecimal("100.00").compareTo(result.getExternalPaymentAmount()));
    assertEquals(
        1, drainRequests().size(), "retrying register-managed payment sends no terminal request");
  }

  @Test
  void throwingExternalPaymentBeforeStepConsultsOnErrorAndUnwindsEarlierTender() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(new MockResponse().setBody(paymentOk("POI-GC-1", 35.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));

    List<SettlementStep> failedSteps = new ArrayList<>();
    SettlementFlow flow =
        session
            .settle()
            .beforeStep(
                context -> {
                  if (context.getStep() == SettlementStep.EXTERNAL_PAYMENT) {
                    throw new IllegalStateException("register before-cash bug");
                  }
                  return context.getDefaultTransactionId();
                })
            .onError(
                failure -> {
                  failedSteps.add(failure.getStep());
                  if (failure.getStep() == SettlementStep.CARD_CHARGE) {
                    return SettlementRecovery.external(
                        ExternalPayment.cash(failure.getAmountDue(), "DRAWER-42"));
                  }
                  return SettlementRecovery.abort();
                });

    assertNull(flow.getOrNull());
    assertEquals(List.of(SettlementStep.CARD_CHARGE, SettlementStep.EXTERNAL_PAYMENT), failedSteps);

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size());
    assertEquals(
        "POI-GC-1",
        requests
            .get(2)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  // ─── Award failure is non-fatal ───

  @Test
  void awardFailureCompletesCheckoutWithWarning() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"LoyaltyResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnavailableService\"}}}}"));

    AtomicReference<SettlementResult> success = new AtomicReference<>();
    session
        .settle()
        .onSuccess(success::set)
        .onError(
            error -> {
              fail("award failure must not reach onError");
              return SettlementRecovery.abort();
            })
        .executeSync();

    assertNotNull(success.get());
    assertEquals(0, success.get().getTotalPointsEarned());
    assertFalse(success.get().getWarnings().isEmpty());
  }

  @Test
  void declinedGuestPaymentCanIdentifyBeforeRetryingWithLoyalty() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    assertThrows(SessionException.class, () -> session.settle().get());
    drainRequests();

    // the register attaches the member after the failed settlement, then
    // retries the payment with the loyalty steps enabled
    identifyMember();
    assertNotNull(session.member());

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result = session.settle().get();

    assertEquals(0, new BigDecimal("10.00").compareTo(result.getTotalRebateAmount()));
    assertEquals(0, new BigDecimal("5.00").compareTo(result.getPointsMonetaryValue()));

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(4, requests.size(), "rebate, redemption, payment, award");
    assertEquals(
        "Rebate",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  @Test
  void explicitStepsWithoutAwardSkipTheAwardStepButKeepRedemptions() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));

    SettlementResult result =
        session
            .settle(
                SettlementOptions.builder()
                    .loyalty(
                        SettlementLoyalty.explicit(
                            EnumSet.of(
                                SettlementLoyalty.Step.REBATES, SettlementLoyalty.Step.POINTS)))
                    .build())
            .get();

    assertEquals(0, result.getTotalPointsEarned());
    assertNull(result.getAwardPoiTransactionId());
    assertEquals(0, new BigDecimal("10.00").compareTo(result.getTotalRebateAmount()));
    assertEquals(0, new BigDecimal("5.00").compareTo(result.getPointsMonetaryValue()));

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(3, requests.size(), "rebate, redemption, payment — no award");
    assertEquals(
        "Rebate",
        requests
            .get(0)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "Redemption",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertNotNull(requests.get(2).getPaymentRequest());
  }

  // ─── Abort mid-flow ───

  @Test
  void abortUnwindsButLeavesTheSessionRetryable() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund

    SettlementFlow flow =
        session
            .settle()
            .onPointsRedeemed(
                points -> {
                  session.abort().executeSync(); // register cancels this payment attempt
                  return points.getSuggestedTotal();
                });

    SessionException e = assertThrows(SessionException.class, flow::get);
    assertEquals(SessionErrorCode.ABORTED, e.getError().getCode());
    drainRequests();

    // the same session retries and completes
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-2", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    SettlementResult result = session.settle().get();

    assertTrue(result.isSuccess());
    assertEquals(4, drainRequests().size(), "rebate, redemption, payment, award");
  }

  @Test
  void abortInsideHandlerUnwindsInReverseOrder() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund

    SettlementFlow flow =
        session
            .settle()
            .onPointsRedeemed(
                points -> {
                  session.abort().executeSync(); // customer walked away
                  // abort() defers the settlement outcome to its operation
                  // thread so this callback cannot race finalization
                  return points.getSuggestedTotal();
                })
            .onError(
                error -> {
                  fail("abort must not reach onError");
                  return null;
                });

    SessionException e = assertThrows(SessionException.class, flow::get);
    assertEquals(SessionErrorCode.ABORTED, e.getError().getCode());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(4, requests.size());
    assertEquals(
        "RedemptionRefund",
        requests
            .get(2)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "RebateRefund",
        requests
            .get(3)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  @Test
  void abortDuringAwardStepReversesTheCardCharge() throws Exception {
    identifyMember();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // award refund
    server.enqueue(new MockResponse().setBody(REVERSAL_OK)); // card reversal
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // redemption refund
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK)); // rebate refund

    SettlementFlow flow =
        session
            .settle()
            .beforeStep(
                ctx -> {
                  if (ctx.getStep() == SettlementStep.AWARD) {
                    session.abort().executeSync(); // lands while the award is being submitted
                  }
                  return ctx.getDefaultTransactionId();
                })
            .onSuccess(r -> fail("an aborted payment must not report success"))
            .onError(
                e -> {
                  fail("abort must not reach onError");
                  return null;
                });

    SessionException e = assertThrows(SessionException.class, flow::get);
    assertEquals(SessionErrorCode.ABORTED, e.getError().getCode());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(8, requests.size());
    assertEquals(
        "AwardRefund",
        requests
            .get(4)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue(),
        "points credited by the award must be reversed with the tender");
    assertEquals(
        "POI-AW-1",
        requests
            .get(4)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(
        "98234",
        requests
            .get(4)
            .getLoyaltyRequest()
            .getLoyaltyData()[0]
            .getLoyaltyAccountID()
            .getLoyaltyID());
    assertEquals(
        "POI-PAY-1",
        requests
            .get(5)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(
        "RedemptionRefund",
        requests
            .get(6)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "RebateRefund",
        requests
            .get(7)
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
  }

  @Test
  void abortKillingTheInFlightStepBypassesOnError() throws Exception {
    addHundredDollarItem();
    // the terminal aborts the in-flight card payment after our abort()
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"Aborted\"}}}}"));

    SettlementFlow flow =
        session
            .settle()
            .beforeStep(
                ctx -> {
                  session.abort().executeSync(); // lands while the card request is in flight
                  return ctx.getDefaultTransactionId();
                })
            .onError(
                error -> {
                  fail("an intentional abort must not reach onError");
                  return null;
                });

    SessionException e = assertThrows(SessionException.class, flow::get);
    assertEquals(SessionErrorCode.ABORTED, e.getError().getCode());
  }

  @Test
  void memberChangesAreRefusedWhileASettlementIsMovingMoney() throws Exception {
    addHundredDollarItem();
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"Aborted\"}}}}"));
    AtomicReference<Throwable> refused = new AtomicReference<>();

    SettlementFlow flow =
        session
            .settle()
            .beforeStep(
                ctx -> {
                  try {
                    session.member(Member.id("mbr_late"));
                  } catch (IllegalStateException e) {
                    refused.set(e);
                  }
                  return ctx.getDefaultTransactionId();
                })
            .onError(error -> SettlementRecovery.abort());
    flow.getOrNull();

    assertNotNull(refused.get(), "member(Member) must be refused while money is moving");
    assertNull(session.member());
  }

  @Test
  void terminalInitiatedAbortStillReachesOnError() throws Exception {
    addHundredDollarItem();
    // no abort() from us: the terminal aborted the payment on its own
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"Aborted\"}}}}"));

    AtomicReference<SessionError> seen = new AtomicReference<>();
    session
        .settle()
        .onError(
            error -> {
              seen.set(error.getError());
              return SettlementRecovery.abort();
            })
        .getOrNull();

    assertEquals(
        SessionErrorCode.ABORTED,
        seen.get().getCode(),
        "a spontaneous terminal abort is surfaced to the register via onError");
  }

  // ─── Post-payment void uses the payment's references ───

  @Test
  void refundAfterCompletedPaymentUsesLastTransactionReference() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    session.settle().executeSync();
    drainRequests();

    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Success\"},"
                    + "\"PaymentResult\":{\"AmountsResp\":{\"AuthorizedAmount\":25.00}}}}}"));

    RefundResult refund = session.refund(new BigDecimal("25.00")).get();

    assertTrue(refund.isSuccess());
    SaleToPOIRequest sent = nextRequest();
    assertEquals("Refund", sent.getPaymentRequest().getPaymentData().getPaymentType().toValue());
    assertEquals(
        "POI-PAY-1",
        sent.getPaymentRequest()
            .getPaymentTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void refundAfterReidentifyUsesTheSettlementMember() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));
    session
        .settle(
            SettlementOptions.builder()
                .loyalty(SettlementLoyalty.explicit(EnumSet.of(SettlementLoyalty.Step.AWARD)))
                .build())
        .executeSync();
    drainRequests();

    session.basket().clear();
    identifyMember("56789");
    assertEquals("56789", session.member().memberId());

    server.enqueue(new MockResponse().setBody(TerminalShopperSessionTest.refundOk(25.00)));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(session.refund(new BigDecimal("25.00")).get().isSuccess());

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(2, requests.size());
    assertEquals(
        "98234",
        requests
            .get(1)
            .getLoyaltyRequest()
            .getLoyaltyData()[0]
            .getLoyaltyAccountID()
            .getLoyaltyID(),
        "the award refund belongs to the member on the settled payment");
  }

  @Test
  void refundWithSkippedTenderLeavesThePaymentVoidable() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK)); // POI-AW-1
    session
        .settle(
            SettlementOptions.builder()
                .loyalty(SettlementLoyalty.explicit(EnumSet.of(SettlementLoyalty.Step.AWARD)))
                .build())
        .executeSync();
    drainRequests();

    // the tender refund is declined and the register skips it; only
    // the award is reversed — no money moved
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    assertTrue(
        session
            .refund(new BigDecimal("10.00"))
            .onError(
                (step, error) ->
                    step == ReversalStep.CARD ? ReversalDecision.SKIP : ReversalDecision.ABORT)
            .get()
            .isSuccess());
    drainRequests();

    // no money moved, so the payment stays voidable — and the void
    // reverses the card leg without re-crediting the reversed award
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        1, requests.size(), "one reversal, no second AwardRefund for the already-reversed award");
    assertEquals(
        "POI-PAY-1",
        requests
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void abortedAwardReversalAfterTheTenderRefundStillRaisesTheVoidGuard() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK)); // POI-AW-1
    session
        .settle(
            SettlementOptions.builder()
                .loyalty(SettlementLoyalty.explicit(EnumSet.of(SettlementLoyalty.Step.AWARD)))
                .build())
        .executeSync();
    drainRequests();

    server.enqueue(
        new MockResponse().setBody(TerminalShopperSessionTest.refundOk(25.00))); // money moved
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_FAILED)); // award fails
    assertThrows(
        SessionException.class,
        () ->
            session
                .refund(new BigDecimal("25.00"))
                .onError((step, error) -> ReversalDecision.ABORT)
                .get());
    drainRequests(); // the tender refund and the failed award reversal

    // the refund flow aborted AFTER the tender refund completed: the
    // money moved, so a void would return the full amount on top of it
    SessionException e =
        assertThrows(SessionException.class, () -> session.voidTransaction().get());
    assertEquals(SessionErrorCode.INVALID_STATE, e.getError().getCode());
    assertTrue(
        e.getError().getMessage().contains("refund"),
        "the error must steer the register to further refunds: " + e.getError().getMessage());
    assertEquals(0, drainRequests().size(), "the rejected void must not reach the wire");
  }

  @Test
  void failedVoidAfterPaymentDoesNotAllowRePayment() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    session.settle().executeSync();
    drainRequests();

    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnreachableHost\"}}}}"));
    assertThrows(SessionException.class, () -> session.voidTransaction().get());

    // the payment still stands: no second charge may be authorized
    assertEquals(
        SessionErrorCode.INVALID_STATE,
        assertThrows(SessionException.class, () -> session.settle().get()).getError().getCode());

    // but the void can be retried
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
  }

  @Test
  void voidOfSplitTenderReversesBothLegs() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Partial\"},"
                    + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-GC-1\"}},"
                    + "\"PaymentResult\":{\"AmountsResp\":{\"AuthorizedAmount\":35.00}}}}}"));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 65.00)));
    session.settle().executeSync();
    drainRequests();

    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
                    + "\"Response\":{\"Result\":\"Success\"},\"ReversedAmount\":65.00}}}"));
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
                    + "\"Response\":{\"Result\":\"Success\"},\"ReversedAmount\":35.00}}}"));

    VoidResult voided = session.voidTransaction().get();

    assertEquals(
        0,
        new BigDecimal("100.00").compareTo(voided.getReversedAmount()),
        "both legs must be reversed");

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(
        2, requests.size(), "a guest checkout has no loyalty movements — two reversals only");
    assertEquals(
        "POI-PAY-1",
        requests
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
    assertEquals(
        "POI-GC-1",
        requests
            .get(1)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void voidOfGiftCardOnlyCheckoutSendsASingleReversal() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(new MockResponse().setBody(paymentOk("POI-GC-1", 100.00)));
    session.settle().executeSync();
    drainRequests();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    session.voidTransaction().executeSync();

    List<SaleToPOIRequest> requests = drainRequests();
    assertEquals(1, requests.size(), "one transaction, one reversal — no duplicate");
    assertEquals(
        "POI-GC-1",
        requests
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  @Test
  void failedStoredValueLegReversalReportsThePartialVoid() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Partial\"},"
                    + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-GC-1\"}},"
                    + "\"PaymentResult\":{\"AmountsResp\":{\"AuthorizedAmount\":35.00}}}}}"));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 65.00)));
    session.settle().executeSync();
    drainRequests();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK)); // card leg reversed
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnreachableHost\"}}}}"));

    SessionException e =
        assertThrows(SessionException.class, () -> session.voidTransaction().get());
    assertTrue(e.getError().getMessage().contains("POI-PAY-1 was reversed"));
    assertTrue(e.getError().getMessage().contains("POI-GC-1 was not"));
    drainRequests();

    IllegalStateException clearRefused =
        assertThrows(IllegalStateException.class, () -> session.basket().clear());
    assertTrue(
        clearRefused.getMessage().contains("voidTransaction"),
        "the error must steer the register to resuming the void: " + clearRefused.getMessage());

    SessionException endRefused = assertThrows(SessionException.class, () -> session.end().get());
    assertEquals(SessionErrorCode.INVALID_STATE, endRefused.getError().getCode());
    assertTrue(
        endRefused.getError().getMessage().contains("voidTransaction"),
        "the session must retain the in-memory void progress: "
            + endRefused.getError().getMessage());
    assertEquals(0, drainRequests().size(), "clear and end guards must not reach the wire");

    // the card leg is already reversed: a refund against it would
    // double-return the money, so refunds are refused mid-void
    SessionException refundRefused =
        assertThrows(SessionException.class, () -> session.refund(new BigDecimal("10.00")).get());
    assertEquals(SessionErrorCode.INVALID_STATE, refundRefused.getError().getCode());
    assertTrue(
        refundRefused.getError().getMessage().contains("voidTransaction"),
        "the error must steer the register to finishing the void: "
            + refundRefused.getError().getMessage());
    assertEquals(0, drainRequests().size(), "the refused refund must not reach the wire");

    // the retry resumes at the outstanding gift card leg — the card
    // payment must not be reversed a second time
    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    assertTrue(session.voidTransaction().get().isSuccess());

    List<SaleToPOIRequest> retryRequests = drainRequests();
    assertEquals(1, retryRequests.size());
    assertEquals(
        "POI-GC-1",
        retryRequests
            .get(0)
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID(),
        "only the stored value leg remains to reverse");

    assertTrue(
        session.basket().clear().isEmpty(), "the basket can be replaced after the void finishes");
  }

  @Test
  void settlementCannotReplaceAPartiallyVoidedPayment() throws Exception {
    addHundredDollarItem();
    session.setStoredValueCard("GC-1234-5678");
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Partial\"},"
                    + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\"POI-GC-1\"}},"
                    + "\"PaymentResult\":{\"AmountsResp\":{\"AuthorizedAmount\":35.00}}}}}"));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 65.00)));
    session.settle().executeSync();
    drainRequests();

    session.basket().clear();
    addHundredDollarItem();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\","
                    + "\"ErrorCondition\":\"UnreachableHost\"}}}}"));
    assertThrows(SessionException.class, () -> session.voidTransaction().get());
    drainRequests();

    SessionException settlementRefused =
        assertThrows(SessionException.class, () -> session.settle().get());
    assertEquals(SessionErrorCode.INVALID_STATE, settlementRefused.getError().getCode());
    assertTrue(
        settlementRefused.getError().getMessage().contains("voidTransaction"),
        "the error must preserve the partial void target: "
            + settlementRefused.getError().getMessage());
    assertEquals(0, drainRequests().size(), "the replacement settlement must not reach the wire");
  }

  @Test
  void voidAfterLoyaltyCheckoutReversesTheAwardByItsOwnReference() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK)); // POI-AW-1
    session
        .settle(
            SettlementOptions.builder()
                .loyalty(SettlementLoyalty.explicit(EnumSet.of(SettlementLoyalty.Step.AWARD)))
                .build())
        .executeSync();
    drainRequests();

    session.basket().clear();
    identifyMember("56789");
    assertEquals("56789", session.member().memberId());

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    server.enqueue(new MockResponse().setBody(LOYALTY_REFUND_OK));
    session.voidTransaction().executeSync();

    List<SaleToPOIRequest> requests = drainRequests();
    SaleToPOIRequest awardRefund = requests.get(1);
    assertEquals(
        "AwardRefund",
        awardRefund
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getLoyaltyTransactionType()
            .toValue());
    assertEquals(
        "POI-AW-1",
        awardRefund
            .getLoyaltyRequest()
            .getLoyaltyTransaction()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID(),
        "the reversal must reference the award, not the payment");
    assertEquals(
        "98234",
        awardRefund.getLoyaltyRequest().getLoyaltyData()[0].getLoyaltyAccountID().getLoyaltyID(),
        "the reversal must carry the settled payment's member, not the live member");
  }

  @Test
  void voidAfterPaymentUsesLastTransactionReference() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));
    session.settle().executeSync();
    drainRequests();

    server.enqueue(new MockResponse().setBody(REVERSAL_OK));
    VoidResult voided = session.voidTransaction().get();

    assertTrue(voided.isSuccess());
    SaleToPOIRequest reversal = nextRequest();
    assertEquals(
        "POI-PAY-1",
        reversal
            .getReversalRequest()
            .getOriginalPOITransaction()
            .getPoiTransactionID()
            .getTransactionID());
  }

  // ─── Card payment LoyaltyHandling ───

  private TransactionConditions cardPaymentConditions() throws Exception {
    List<SaleToPOIRequest> payments = new ArrayList<>();
    for (SaleToPOIRequest request : drainRequests()) {
      if (request.getPaymentRequest() != null) {
        payments.add(request);
      }
    }
    assertEquals(1, payments.size(), "expected exactly one card payment");
    return payments.get(0).getPaymentRequest().getPaymentTransaction().getTransactionConditions();
  }

  @Test
  void cardPaymentForbidsLoyaltyByDefault() throws Exception {
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));

    session.settle().get();

    assertEquals(LoyaltyHandlingEnum.FORBIDDEN, cardPaymentConditions().getLoyaltyHandling());
  }

  @Test
  void cardPaymentForbidsLoyaltyAfterExplicitLoyaltySteps() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(REBATE_OK));
    server.enqueue(new MockResponse().setBody(REDEEM_OK));
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 85.00)));
    server.enqueue(new MockResponse().setBody(AWARD_OK));

    session.settle().get();

    assertEquals(LoyaltyHandlingEnum.FORBIDDEN, cardPaymentConditions().getLoyaltyHandling());
  }

  @Test
  void forbiddenLoyaltySkipsTheStepsAndForbidsLoyaltyOnThePayment() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));

    session
        .settle(SettlementOptions.builder().loyalty(SettlementLoyalty.forbidden()).build())
        .get();

    assertEquals(LoyaltyHandlingEnum.FORBIDDEN, cardPaymentConditions().getLoyaltyHandling());
  }

  @Test
  void implicitLoyaltySkipsTheStepsAndLeavesLoyaltyToTheTerminal() throws Exception {
    identifyMember();
    addHundredDollarItem();
    server.enqueue(new MockResponse().setBody(paymentOk("POI-PAY-1", 100.00)));

    session.settle(SettlementOptions.builder().loyalty(SettlementLoyalty.implicit()).build()).get();

    assertNull(cardPaymentConditions(), "no TransactionConditions for implicit loyalty");
  }
}
