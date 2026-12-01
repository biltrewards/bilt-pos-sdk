package com.bilt.pos.session;

import static org.junit.jupiter.api.Assertions.*;

import com.bilt.pos.nexo.client.BiltNexoTerminalClient;
import com.bilt.pos.nexo.model.NexoTerminalAPI;
import com.bilt.pos.nexo.model.SaleToPOIRequest;
import com.bilt.pos.session.basket.BasketItem;
import com.bilt.pos.session.settlement.AbandonedSettlementRecord;
import com.bilt.pos.session.settlement.CardPayment;
import com.bilt.pos.session.settlement.CardPaymentRecord;
import com.bilt.pos.session.settlement.ExternalPayment;
import com.bilt.pos.session.settlement.OriginalSaleRecord;
import com.bilt.pos.session.settlement.RefundAllocation;
import com.bilt.pos.session.settlement.SettlementFailure;
import com.bilt.pos.session.settlement.SettlementMovement;
import com.bilt.pos.session.settlement.SettlementOptions;
import com.bilt.pos.session.settlement.SettlementRecovery;
import com.bilt.pos.session.settlement.SettlementResult;
import com.bilt.pos.session.settlement.SettlementStep;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The register takes over a half-done money operation: a settlement whose rollback failed, refund
 * allocations that stopped part-way, and a void or refund that stopped part-way. Each hands over a
 * complete record, lifts its guard, and keeps the default (retry, abort) behaviour unchanged.
 */
class TerminalShopperSessionRecoveryTakeoverTest {

  private static final Instant ORIGINAL_TIME = Instant.parse("2026-07-20T10:00:00Z");
  private static final Instant PAID_TIME = Instant.parse("2026-07-20T11:00:00Z");
  private static final String CARD_1 = "POI-CARD-1";
  private static final String CARD_2 = "POI-CARD-2";
  private static final String CARD_3 = "POI-CARD-3";
  private static final String STORED_VALUE = "POI-SV-1";
  private static final String AWARD = "POI-AWARD-1";
  private static final String REVERSAL_UNREACHABLE =
      "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"UnreachableHost\"}}}}";
  private static final String PAYMENT_DECLINED =
      "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
          + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"Refusal\"}}}}";

  private final ObjectMapper mapper =
      new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

  private MockWebServer server;
  private TerminalShopperSession session;

  @BeforeEach
  void setUp() throws Exception {
    server = new MockWebServer();
    server.setDispatcher(TerminalShopperSessionTest.adminAnsweringDispatcher());
    server.start();
    session =
        TerminalShopperSession.builder()
            .client(
                BiltNexoTerminalClient.builder()
                    .endpoint(server.url("/nexo").toString())
                    .disableRecoveryOnNetworkError()
                    .build())
            .saleId("POS-LANE-3")
            .poiId("VictaLane-275839164")
            .currency("USD")
            .autoDisplay(false)
            .start()
            .get();
    server.takeRequest(5, TimeUnit.SECONDS); // drain the session-start Admin request
  }

  @AfterEach
  void tearDown() throws Exception {
    server.shutdown();
  }

  // ─── A. A settlement whose rollback failed ───

  @Test
  void aFailedRollbackListsTheStandingMovementsAndAbandonRecoveryLiftsTheGuard() throws Exception {
    failSettlementWithStandingCard();
    SessionException failure = lastSettlementFailure;

    assertEquals(SessionErrorCode.DECLINED, failure.getError().getCode());
    assertEquals(
        List.of(
            new StandingMovement(
                ReversalStep.CARD, CARD_1, PAID_TIME, money("20.00"), TenderType.CARD)),
        failure.getError().getStandingMovements(),
        "the movement whose rollback failed is structured, not only in the message");
    assertTrue(failure.getError().getMessage().contains("still standing"));
    assertGuarded("finish the unwind");

    List<AbandonedRecovery> records = session.abandonRecovery().get();

    assertEquals(1, records.size());
    AbandonedRecovery record = records.get(0);
    assertEquals(RecoveryOperation.SETTLEMENT_ROLLBACK, record.getOperation());
    assertEquals(failure.getError().getStandingMovements(), record.getStandingMovements());
    assertNull(record.getError(), "taken over after the failure, not from onError");
    assertNull(record.getOriginalSale());
    assertEquals(0, drainRequests().size(), "taking recovery over sends nothing");
    assertEquals(List.of(), session.abandonRecovery().get(), "nothing is left to take over");
    assertDoesNotThrow(() -> session.basket().clear());
    assertTrue(session.end().isSuccess(), "the guard lifted, so end() succeeds");
  }

  @Test
  void anInvalidRecoveryThatLeavesChargesStandingListsThem() throws Exception {
    session.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, money("50.00")));
    server.enqueue(new MockResponse().setBody(paymentOk(CARD_1, 20.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    // the final card tender cannot be skipped: refused, with nothing unwound
    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(
                        SettlementOptions.builder()
                            .cardPayments(CardPayment.of(money("20.00")))
                            .build())
                    .onError(context -> SettlementRecovery.skip())
                    .get());

    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertEquals(List.of(CARD_1), standingIds(failure.getError().getStandingMovements()));
    drainRequests();
    List<AbandonedRecovery> records = session.abandonRecovery().get();
    assertEquals(RecoveryOperation.SETTLEMENT_ROLLBACK, records.get(0).getOperation());
    assertEquals(List.of(CARD_1), standingIds(records.get(0).getStandingMovements()));
    assertTrue(session.end().isSuccess());
  }

  @Test
  void aFailedRollbackStillFinishesThroughVoidTransactionByDefault() throws Exception {
    failSettlementWithStandingCard();

    // the drain that finishes the unwind fails again: its error lists what still stands
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));
    SessionException drainFailed =
        assertThrows(SessionException.class, () -> session.voidTransaction().get());
    assertEquals(
        List.of(CARD_1),
        standingIds(drainFailed.getError().getStandingMovements()),
        "a failed drain reports the movement still standing");
    drainRequests();
    assertGuarded("finish the unwind");

    server.enqueue(new MockResponse().setBody(TerminalShopperSessionTest.REVERSAL_OK));
    assertTrue(session.voidTransaction().get().isSuccess());
    assertEquals(List.of(CARD_1), reversedIds(drainRequests()));
    assertTrue(session.end().isSuccess());
  }

  // ─── B. Refund allocations that stopped part-way ───

  @Test
  void anAbandonedRefundAllocationHandsOverTheCommittedAndRemainingRefunds() throws Exception {
    addReturn("40.00");
    RefundAllocation first = RefundAllocation.card(money("25.00"), CARD_1, ORIGINAL_TIME);
    RefundAllocation second = RefundAllocation.card(money("15.00"), CARD_2, ORIGINAL_TIME);
    server.enqueue(new MockResponse().setBody(refundOk("POI-REF-1", 25.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    List<SettlementFailure> seen = new ArrayList<>();
    AtomicReference<AbandonedSettlementRecord> abandoned = new AtomicReference<>();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(SettlementOptions.builder().addRefund(first).addRefund(second).build())
                    .onError(
                        context -> {
                          seen.add(context);
                          return SettlementRecovery.abandon();
                        })
                    .onAbandoned(abandoned::set)
                    .get());

    assertEquals(SessionErrorCode.ABANDONED, failure.getError().getCode());
    assertEquals(1, seen.size(), "onError is consulted once, and its answer is honoured");
    SettlementFailure context = seen.get(0);
    assertEquals(SettlementStep.CARD_REFUND, context.getStep());
    assertEquals(SessionErrorCode.DECLINED, context.getCode());
    assertEquals(0, money("15.00").compareTo(context.getAmountDue()));
    assertEquals(List.of(first), context.getCommittedRefunds());
    assertEquals(List.of(second), context.getRemainingRefunds());
    assertEquals(1, context.getCommittedMovements().size());
    assertFalse(context.isIndeterminate(), "a declined refund's outcome is known");

    AbandonedSettlementRecord record = abandoned.get();
    assertNotNull(record, "onAbandoned receives the record");
    assertSame(record, failure.getAbandonedSettlement());
    assertEquals(
        List.of(SettlementStep.CARD_REFUND),
        record.getCommittedMovements().stream()
            .map(SettlementMovement::getStep)
            .collect(Collectors.toList()));
    assertEquals("POI-REF-1", record.getCommittedMovements().get(0).getPoiTransactionId());
    assertEquals(List.of(second), record.getRemainingRefunds());
    assertEquals(0, money("15.00").compareTo(record.getOutstandingAmount()));
    assertEquals(2, drainRequests().size(), "nothing is sent after the abandon");

    assertEquals(List.of(), session.abandonRecovery().get(), "the session kept nothing");
    assertDoesNotThrow(() -> session.basket().clear());
    assertTrue(session.end().isSuccess());
  }

  @Test
  void aRetriedRefundAllocationIsResentInTheSameRun() throws Exception {
    addReturn("40.00");
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(refundOk("POI-REF-1", 40.00)));

    SettlementResult result =
        session
            .settle(
                SettlementOptions.builder()
                    .addRefund(RefundAllocation.card(money("40.00"), CARD_1, ORIGINAL_TIME))
                    .build())
            .onError(context -> SettlementRecovery.retry())
            .get();

    assertEquals(List.of(CARD_1, CARD_1), refundedIds(drainRequests()));
    assertEquals(
        List.of(SettlementStep.CARD_REFUND),
        result.getMovements().stream()
            .map(SettlementMovement::getStep)
            .collect(Collectors.toList()));
  }

  @Test
  void aRefundAllocationCanBeReplacedByAnExternalRefund() throws Exception {
    addReturn("40.00");
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    SettlementResult result =
        session
            .settle(
                SettlementOptions.builder()
                    .addRefund(RefundAllocation.card(money("40.00"), CARD_1, ORIGINAL_TIME))
                    .build())
            .onError(
                context ->
                    SettlementRecovery.external(ExternalPayment.cash(money("40.00"), "DRAWER-7")))
            .get();

    assertEquals(1, drainRequests().size());
    SettlementMovement refund = result.getMovements().get(0);
    assertEquals(SettlementStep.EXTERNAL_REFUND, refund.getStep());
    assertEquals(0, money("40.00").compareTo(refund.getAmount()));
    assertEquals("DRAWER-7", refund.getExternalReference());
  }

  @Test
  void aFailedAwardAllocationCanBeSkippedAndIsNotResent() throws Exception {
    addReturn("40.00");
    RefundAllocation award = RefundAllocation.award(AWARD, ORIGINAL_TIME, "98234");
    RefundAllocation card = RefundAllocation.card(money("40.00"), CARD_1, ORIGINAL_TIME);
    server.enqueue(new MockResponse().setBody(TerminalShopperSessionTest.LOYALTY_REFUND_FAILED));
    server.enqueue(new MockResponse().setBody(refundOk("POI-REF-1", 40.00)));

    SettlementResult result =
        session
            .settle(SettlementOptions.builder().addRefund(award).addRefund(card).build())
            .onError(context -> SettlementRecovery.skip())
            .get();

    assertEquals(
        List.of(SettlementStep.CARD_REFUND),
        result.getMovements().stream()
            .map(SettlementMovement::getStep)
            .collect(Collectors.toList()),
        "the skipped award moved nothing");
    assertEquals(2, drainRequests().size());
    assertDoesNotThrow(() -> session.basket().clear());
  }

  @Test
  void aSkippedAwardStaysOutOfARetriedSettlement() throws Exception {
    addReturn("40.00");
    RefundAllocation first = RefundAllocation.card(money("25.00"), CARD_1, ORIGINAL_TIME);
    RefundAllocation award = RefundAllocation.award(AWARD, ORIGINAL_TIME, "98234");
    RefundAllocation second = RefundAllocation.card(money("15.00"), CARD_2, ORIGINAL_TIME);
    SettlementOptions options =
        SettlementOptions.builder().addRefund(first).addRefund(award).addRefund(second).build();
    server.enqueue(new MockResponse().setBody(refundOk("POI-REF-1", 25.00)));
    server.enqueue(new MockResponse().setBody(TerminalShopperSessionTest.LOYALTY_REFUND_FAILED));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    assertThrows(
        SessionException.class,
        () ->
            session
                .settle(options)
                .onError(
                    context ->
                        context.getStep() == SettlementStep.AWARD_REFUND
                            ? SettlementRecovery.skip()
                            : SettlementRecovery.abort())
                .get());
    assertEquals(3, drainRequests().size());

    server.enqueue(new MockResponse().setBody(refundOk("POI-REF-2", 15.00)));
    SettlementResult retried = session.settle(options).get();

    assertEquals(List.of(CARD_2), refundedIds(drainRequests()), "only the failed card is resent");
    assertEquals(2, retried.getMovements().size());
  }

  @Test
  void aBusyTerminalIsADefinitiveAnswerSoTheRefundCanBeRetried() throws Exception {
    addReturn("40.00");
    server.enqueue(
        new MockResponse()
            .setBody(
                "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
                    + "\"Response\":{\"Result\":\"Failure\",\"ErrorCondition\":\"Busy\"}}}}"));
    server.enqueue(new MockResponse().setBody(refundOk("POI-REF-1", 40.00)));
    List<SettlementFailure> seen = new ArrayList<>();

    session
        .settle(
            SettlementOptions.builder()
                .addRefund(RefundAllocation.card(money("40.00"), CARD_1, ORIGINAL_TIME))
                .build())
        .onError(
            context -> {
              seen.add(context);
              return SettlementRecovery.retry();
            })
        .get();

    assertFalse(seen.get(0).isIndeterminate(), "the terminal answered");
    assertEquals(List.of(CARD_1, CARD_1), refundedIds(drainRequests()));
  }

  @Test
  void aRefundWhoseOutcomeIsUnknownCannotBeRetried() throws Exception {
    session =
        TerminalShopperSession.builder()
            .client(
                BiltNexoTerminalClient.builder()
                    .endpoint(server.url("/nexo").toString())
                    .readTimeout(Duration.ofMillis(100))
                    .disableRecoveryOnNetworkError()
                    .build())
            .saleId("POS-LANE-4")
            .poiId("VictaLane-275839164")
            .currency("USD")
            .autoDisplay(false)
            .start()
            .get();
    drainRequests();
    addReturn("40.00");
    server.enqueue(
        new MockResponse()
            .setBodyDelay(500, TimeUnit.MILLISECONDS)
            .setBody(refundOk("POI-REF-1", 40.00)));
    List<SettlementFailure> seen = new ArrayList<>();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(
                        SettlementOptions.builder()
                            .addRefund(RefundAllocation.card(money("40.00"), CARD_1, ORIGINAL_TIME))
                            .build())
                    .onError(
                        context -> {
                          seen.add(context);
                          return SettlementRecovery.retry();
                        })
                    .get());

    assertTrue(seen.get(0).isIndeterminate());
    assertEquals(SessionErrorCode.INVALID_STATE, failure.getError().getCode());
    assertTrue(failure.getError().getMessage().contains("is unknown"));
    assertEquals(1, drainRequests().size(), "a refund that may have gone through is not resent");
  }

  @Test
  void anAbortedRefundAllocationKeepsTheGuardUntilAbandonRecovery() throws Exception {
    addReturn("40.00");
    RefundAllocation first = RefundAllocation.card(money("25.00"), CARD_1, ORIGINAL_TIME);
    RefundAllocation second = RefundAllocation.card(money("15.00"), CARD_2, ORIGINAL_TIME);
    server.enqueue(new MockResponse().setBody(refundOk("POI-REF-1", 25.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(SettlementOptions.builder().addRefund(first).addRefund(second).build())
                    .onError(context -> SettlementRecovery.abort())
                    .get());

    assertEquals(SessionErrorCode.DECLINED, failure.getError().getCode(), "as on main");
    drainRequests();
    assertGuarded("retry settle() with the same refund allocations");

    List<AbandonedRecovery> records = session.abandonRecovery().get();

    assertEquals(1, records.size());
    AbandonedRecovery record = records.get(0);
    assertEquals(RecoveryOperation.SETTLEMENT_REFUNDS, record.getOperation());
    assertEquals(
        List.of("POI-REF-1"),
        record.getCommittedRefunds().stream()
            .map(SettlementMovement::getPoiTransactionId)
            .collect(Collectors.toList()));
    assertEquals(List.of(second), record.getRemainingRefunds());
    assertDoesNotThrow(() -> session.basket().clear());
    assertTrue(session.end().isSuccess());
  }

  // ─── C. A void that stopped part-way ───

  @Test
  void anAbandonedVoidHandsOverWhatWasReversedAndWhatStands() throws Exception {
    settleTwoCardSale();
    server.enqueue(new MockResponse().setBody(reversalOk("POI-REV-2", 30.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));
    List<List<String>> standingSeen = new ArrayList<>();
    AtomicReference<AbandonedRecovery> abandoned = new AtomicReference<>();
    List<ReversalStep> errorSteps = new ArrayList<>();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .voidTransaction()
                    .onError(
                        (step, error) -> {
                          errorSteps.add(step);
                          standingSeen.add(standingIds(error.getStandingMovements()));
                          return ReversalDecision.ABANDON;
                        })
                    .onAbandoned(abandoned::set)
                    .get());

    assertEquals(SessionErrorCode.ABANDONED, failure.getError().getCode());
    assertEquals(List.of(ReversalStep.CARD), errorSteps, "onError is not called again");
    assertEquals(List.of(List.of(CARD_1)), standingSeen, "onError sees what still stands");
    AbandonedRecovery record = abandoned.get();
    assertNotNull(record);
    assertSame(record, failure.getAbandonedRecovery());
    assertEquals(RecoveryOperation.VOID, record.getOperation());
    assertEquals(List.of(CARD_2), reversedMovementIds(record.getReversedMovements()));
    assertEquals(
        List.of(
            new StandingMovement(
                ReversalStep.CARD, CARD_1, PAID_TIME, money("20.00"), TenderType.CARD)),
        record.getStandingMovements());
    assertEquals(List.of(CARD_1, CARD_2), cardIds(record.getOriginalSale()));
    assertNotNull(record.getError());
    assertEquals(List.of(CARD_2, CARD_1), reversedIds(drainRequests()));

    // the guard lifted, and the session no longer reverses that payment itself
    SessionException voidAgain =
        assertThrows(SessionException.class, () -> session.voidTransaction().get());
    assertTrue(voidAgain.getError().getMessage().contains("abandoned to the register"));
    SessionException refundAgain =
        assertThrows(SessionException.class, () -> session.refund().get());
    assertTrue(refundAgain.getError().getMessage().contains("abandoned to the register"));
    assertEquals(0, drainRequests().size());

    // the register finishes from the record
    server.enqueue(new MockResponse().setBody(reversalOk("POI-REV-1", 20.00)));
    assertTrue(session.voidTransaction(standingSale(record)).get().isSuccess());
    assertEquals(List.of(CARD_1), reversedIds(drainRequests()));
    assertDoesNotThrow(() -> session.basket().clear());
    assertTrue(session.end().isSuccess());
  }

  @Test
  void anAbandonedVoidsOwnSaleCannotBeVoidedAgainInFull() throws Exception {
    settleTwoCardSale();
    server.enqueue(new MockResponse().setBody(reversalOk("POI-REV-2", 30.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));
    AtomicReference<AbandonedRecovery> abandoned = new AtomicReference<>();
    assertThrows(
        SessionException.class,
        () ->
            session
                .voidTransaction()
                .onError((step, error) -> ReversalDecision.ABANDON)
                .onAbandoned(abandoned::set)
                .get());
    drainRequests();

    SessionException refused =
        assertThrows(
            SessionException.class,
            () -> session.voidTransaction(abandoned.get().getOriginalSale()).get());

    assertTrue(refused.getError().getMessage().contains(CARD_2));
    assertEquals(0, drainRequests().size(), "the reversed card is not reversed twice");
  }

  @Test
  void aVoidStoppedByAThrowingHandlerStillHandsOverEveryReversedLeg() throws Exception {
    settleTwoCardSale();
    server.enqueue(new MockResponse().setBody(reversalOk("POI-REV-2", 30.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));
    assertThrows(
        RuntimeException.class,
        () ->
            session
                .voidTransaction()
                .onError(
                    (step, error) -> {
                      throw new IllegalStateException("register bug");
                    })
                .get());
    drainRequests();

    List<AbandonedRecovery> records = session.abandonRecovery().get();

    assertEquals(List.of(CARD_2), reversedMovementIds(records.get(0).getReversedMovements()));
    assertEquals(List.of(CARD_1), standingIds(records.get(0).getStandingMovements()));
  }

  @Test
  void anAbortedVoidKeepsTheGuardUntilAbandonRecovery() throws Exception {
    settleTwoCardSale();
    server.enqueue(new MockResponse().setBody(reversalOk("POI-REV-2", 30.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));

    SessionException failure =
        assertThrows(SessionException.class, () -> session.voidTransaction().get());

    assertEquals(List.of(CARD_2), reversedMovementIds(failure.getError().getReversedMovements()));
    assertEquals(List.of(CARD_1), standingIds(failure.getError().getStandingMovements()));
    drainRequests();
    assertGuarded("retry voidTransaction()");

    List<AbandonedRecovery> records = session.abandonRecovery().get();

    assertEquals(1, records.size());
    AbandonedRecovery record = records.get(0);
    assertEquals(RecoveryOperation.VOID, record.getOperation());
    assertEquals(List.of(CARD_2), reversedMovementIds(record.getReversedMovements()));
    assertEquals(List.of(CARD_1), standingIds(record.getStandingMovements()));
    assertTrue(session.end().isSuccess());
  }

  @Test
  void aRetriedVoidStillResumesByDefault() throws Exception {
    settleTwoCardSale();
    server.enqueue(new MockResponse().setBody(reversalOk("POI-REV-2", 30.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));
    assertThrows(
        SessionException.class,
        () -> session.voidTransaction().onError((step, error) -> ReversalDecision.ABORT).get());
    drainRequests();

    server.enqueue(new MockResponse().setBody(reversalOk("POI-REV-1", 20.00)));
    assertTrue(session.voidTransaction().get().isSuccess());
    assertEquals(List.of(CARD_1), reversedIds(drainRequests()));
    assertTrue(session.end().isSuccess());
  }

  @Test
  void anAbandonedPriorSaleVoidHandsOverEveryLegStillStanding() throws Exception {
    OriginalSaleRecord sale = threeCardSale().build();
    server.enqueue(new MockResponse().setBody(reversalOk("POI-REV-3", 30.00)));
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));
    // a first attempt that aborts, so the record restates every attempt's progress
    assertThrows(SessionException.class, () -> session.voidTransaction(sale).get());
    drainRequests();
    SessionException endRefused = assertThrows(SessionException.class, () -> session.end().get());
    assertTrue(endRefused.getError().getMessage().contains("voidTransaction(OriginalSaleRecord)"));

    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));
    AtomicReference<AbandonedRecovery> abandoned = new AtomicReference<>();
    assertThrows(
        SessionException.class,
        () ->
            session
                .voidTransaction(sale)
                .onError((step, error) -> ReversalDecision.ABANDON)
                .onAbandoned(abandoned::set)
                .get());

    AbandonedRecovery record = abandoned.get();
    assertEquals(RecoveryOperation.PRIOR_SALE_VOID, record.getOperation());
    assertSame(sale, record.getOriginalSale());
    assertEquals(List.of(CARD_3), reversedMovementIds(record.getReversedMovements()));
    assertEquals(
        List.of(CARD_2, CARD_1, STORED_VALUE, AWARD), standingIds(record.getStandingMovements()));
    assertEquals(List.of(CARD_2), reversedIds(drainRequests()));
    assertTrue(session.end().isSuccess());
  }

  // ─── D. A refund of several card payments that stopped part-way ───

  @Test
  void anAbandonedRefundHandsOverTheCardPaymentsNotRefunded() throws Exception {
    settledWith(threeCardSale().build());
    server.enqueue(new MockResponse().setBody(refundOk("POI-REF-3", 30.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    AtomicReference<AbandonedRecovery> abandoned = new AtomicReference<>();

    SessionException failure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .refund()
                    .onError((step, error) -> ReversalDecision.ABANDON)
                    .onAbandoned(abandoned::set)
                    .get());

    assertEquals(SessionErrorCode.ABANDONED, failure.getError().getCode());
    AbandonedRecovery record = abandoned.get();
    assertEquals(RecoveryOperation.REFUND, record.getOperation());
    assertEquals(List.of(CARD_3), reversedMovementIds(record.getReversedMovements()));
    assertEquals(
        List.of(
            new StandingMovement(
                ReversalStep.CARD, CARD_2, ORIGINAL_TIME, money("20.00"), TenderType.CARD),
            new StandingMovement(
                ReversalStep.CARD, CARD_1, ORIGINAL_TIME, money("10.00"), TenderType.CARD),
            new StandingMovement(ReversalStep.AWARD, AWARD, ORIGINAL_TIME, null, null)),
        record.getStandingMovements(),
        "the card payments still to refund, then the award");
    assertEquals(List.of(CARD_3, CARD_2), refundedIds(drainRequests()));

    SessionException refundAgain =
        assertThrows(SessionException.class, () -> session.refund().get());
    assertTrue(refundAgain.getError().getMessage().contains("abandoned to the register"));
    assertDoesNotThrow(() -> session.basket().clear());
    assertTrue(session.end().isSuccess());
  }

  @Test
  void anAbortedRefundKeepsTheGuardUntilAbandonRecovery() throws Exception {
    settledWith(threeCardSale().build());
    server.enqueue(new MockResponse().setBody(refundOk("POI-REF-3", 30.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));

    SessionException failure =
        assertThrows(
            SessionException.class,
            () -> session.refund().onError((step, error) -> ReversalDecision.ABORT).get());

    assertEquals(SessionErrorCode.DECLINED, failure.getError().getCode(), "as on main");
    assertEquals(List.of(CARD_3), reversedMovementIds(failure.getError().getReversedMovements()));
    assertEquals(
        List.of(CARD_2, CARD_1, AWARD), standingIds(failure.getError().getStandingMovements()));
    drainRequests();
    assertGuarded("retry refund()");

    List<AbandonedRecovery> records = session.abandonRecovery().get();

    assertEquals(1, records.size());
    AbandonedRecovery record = records.get(0);
    assertEquals(RecoveryOperation.REFUND, record.getOperation());
    assertEquals(List.of(CARD_3), reversedMovementIds(record.getReversedMovements()));
    assertEquals(List.of(CARD_2, CARD_1, AWARD), standingIds(record.getStandingMovements()));
    assertEquals(0, drainRequests().size());
    assertTrue(session.end().isSuccess());
  }

  // ─── Helpers ───

  private SessionException lastSettlementFailure;

  /**
   * A $50 sale: $20 on a first card, the second card declines, and the abort's reversal of the
   * first card fails, leaving it standing.
   */
  private void failSettlementWithStandingCard() throws Exception {
    session.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, money("50.00")));
    server.enqueue(new MockResponse().setBody(paymentOk(CARD_1, 20.00)));
    server.enqueue(new MockResponse().setBody(PAYMENT_DECLINED));
    server.enqueue(new MockResponse().setBody(REVERSAL_UNREACHABLE));
    lastSettlementFailure =
        assertThrows(
            SessionException.class,
            () ->
                session
                    .settle(
                        SettlementOptions.builder()
                            .cardPayments(CardPayment.of(money("20.00")))
                            .build())
                    .get());
    drainRequests();
  }

  /** Settles a $50 guest sale as $20 on a first card and the remaining $30 on a second. */
  private void settleTwoCardSale() throws Exception {
    session.basket().addItem(BasketItem.sale("SKU-1", "Item", 1, money("50.00")));
    server.enqueue(new MockResponse().setBody(paymentOk(CARD_1, 20.00)));
    server.enqueue(new MockResponse().setBody(paymentOk(CARD_2, 30.00)));
    session
        .settle(SettlementOptions.builder().cardPayments(CardPayment.of(money("20.00"))).build())
        .get();
    drainRequests();
  }

  /** {@code end()}, {@code basket().clear()} and {@code settle()} are refused. */
  private void assertGuarded(String expected) throws Exception {
    SessionException endRefused = assertThrows(SessionException.class, () -> session.end().get());
    assertEquals(SessionErrorCode.INVALID_STATE, endRefused.getError().getCode());
    assertTrue(
        endRefused.getError().getMessage().contains(expected), endRefused.getError().getMessage());
    assertThrows(IllegalStateException.class, () -> session.basket().clear());
    assertEquals(0, drainRequests().size());
  }

  private void addReturn(String amount) {
    session.basket().addItem(BasketItem.returnItem("RET-1", "Returned item", 1, money(amount)));
  }

  /** The record's standing card payments as a sale the register voids from it. */
  private static OriginalSaleRecord standingSale(AbandonedRecovery record) {
    OriginalSaleRecord.Builder sale = OriginalSaleRecord.builder();
    for (StandingMovement movement : record.getStandingMovements()) {
      sale.addCardPayment(
          CardPaymentRecord.builder()
              .poiTransactionId(movement.getPoiTransactionId())
              .poiTransactionTimestamp(movement.getPoiTransactionTimestamp())
              .amount(movement.getAmount())
              .build());
    }
    return sale.build();
  }

  private static OriginalSaleRecord.Builder threeCardSale() {
    return OriginalSaleRecord.builder()
        .addCardPayment(card(CARD_1, "10.00"))
        .addCardPayment(card(CARD_2, "20.00"))
        .addCardPayment(card(CARD_3, "30.00"))
        .storedValuePoiTransactionId(STORED_VALUE)
        .storedValuePoiTransactionTimestamp(ORIGINAL_TIME)
        .awardPoiTransactionId(AWARD)
        .awardPoiTransactionTimestamp(ORIGINAL_TIME);
  }

  private static CardPaymentRecord card(String poiTransactionId, String amount) {
    return CardPaymentRecord.builder()
        .poiTransactionId(poiTransactionId)
        .poiTransactionTimestamp(ORIGINAL_TIME)
        .amount(money(amount))
        .build();
  }

  /** Makes {@code record} the session's most recent settlement. */
  private void settledWith(OriginalSaleRecord record) throws Exception {
    Field field = NexoTerminalShopperSession.class.getDeclaredField("lastSettlementRecord");
    field.setAccessible(true);
    field.set(session, record);
  }

  private static BigDecimal money(String amount) {
    return new BigDecimal(amount);
  }

  private static List<String> cardIds(OriginalSaleRecord record) {
    return record.getCardPayments().stream()
        .map(CardPaymentRecord::getPoiTransactionId)
        .collect(Collectors.toList());
  }

  private static List<String> standingIds(List<StandingMovement> movements) {
    return movements.stream()
        .map(StandingMovement::getPoiTransactionId)
        .collect(Collectors.toList());
  }

  private static List<String> reversedMovementIds(List<ReversedMovement> movements) {
    return movements.stream()
        .map(ReversedMovement::getPoiTransactionId)
        .collect(Collectors.toList());
  }

  private static List<String> reversedIds(List<SaleToPOIRequest> requests) {
    List<String> ids = new ArrayList<>();
    for (SaleToPOIRequest request : requests) {
      if (request.getReversalRequest() != null) {
        ids.add(
            request
                .getReversalRequest()
                .getOriginalPOITransaction()
                .getPoiTransactionID()
                .getTransactionID());
      }
    }
    return ids;
  }

  private static List<String> refundedIds(List<SaleToPOIRequest> requests) {
    List<String> ids = new ArrayList<>();
    for (SaleToPOIRequest request : requests) {
      if (request.getPaymentRequest() != null
          && request.getPaymentRequest().getPaymentTransaction().getOriginalPOITransaction()
              != null) {
        ids.add(
            request
                .getPaymentRequest()
                .getPaymentTransaction()
                .getOriginalPOITransaction()
                .getPoiTransactionID()
                .getTransactionID());
      }
    }
    return ids;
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

  private static String reversalOk(String poiTxn, double reversed) {
    return "{\"SaleToPOIResponse\":{\"ReversalResponse\":{"
        + "\"Response\":{\"Result\":\"Success\"},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + poiTxn
        + "\",\"TimeStamp\":\"2026-07-20T12:00:00Z\"}},"
        + "\"ReversedAmount\":"
        + reversed
        + "}}}";
  }

  private static String refundOk(String poiTxn, double authorized) {
    return "{\"SaleToPOIResponse\":{\"PaymentResponse\":{"
        + "\"Response\":{\"Result\":\"Success\"},"
        + "\"POIData\":{\"POITransactionID\":{\"TransactionID\":\""
        + poiTxn
        + "\",\"TimeStamp\":\"2026-07-20T11:00:00Z\"}},"
        + "\"PaymentResult\":{\"AmountsResp\":{\"Currency\":\"USD\","
        + "\"AuthorizedAmount\":"
        + authorized
        + "}}}}}";
  }

  private static String paymentOk(String poiTxn, double authorized) {
    return refundOk(poiTxn, authorized);
  }
}
