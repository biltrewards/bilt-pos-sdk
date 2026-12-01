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

import com.bilt.pos.display.DisplayPayload;
import com.bilt.pos.display.DisplayPayloadHelper;
import com.bilt.pos.nexo.client.BiltNexoClientException;
import com.bilt.pos.nexo.client.TerminalClient;
import com.bilt.pos.nexo.model.DocumentQualifierEnum;
import com.bilt.pos.nexo.model.ErrorConditionType;
import com.bilt.pos.nexo.model.InputUpdate;
import com.bilt.pos.nexo.model.MessageCategoryType;
import com.bilt.pos.nexo.model.MessageClassType;
import com.bilt.pos.nexo.model.MessageReference;
import com.bilt.pos.nexo.model.OutputContent;
import com.bilt.pos.nexo.model.OutputFormatEnum;
import com.bilt.pos.nexo.model.RepeatedResponseMessageBody;
import com.bilt.pos.nexo.model.ResultType;
import com.bilt.pos.nexo.model.SaleItem;
import com.bilt.pos.nexo.model.SaleToPOIRequest;
import com.bilt.pos.nexo.model.SaleToPOIResponse;
import com.bilt.pos.nexo.model.StoredValueTransactionTypeEnum;
import com.bilt.pos.nexo.model.TransactionIdentificationType;
import com.bilt.pos.nexo.model.TransactionStatusRequest;
import com.bilt.pos.nexo.model.TransactionStatusResponse;
import com.bilt.pos.session.basket.Basket;
import com.bilt.pos.session.basket.BasketLineItem;
import com.bilt.pos.session.display.DisplayRenderer;
import com.bilt.pos.session.identity.CardAcquisitionOptions;
import com.bilt.pos.session.identity.CardAcquisitionResult;
import com.bilt.pos.session.identity.IdentifyOptions;
import com.bilt.pos.session.identity.IdentifyResult;
import com.bilt.pos.session.identity.IdentifyStatus;
import com.bilt.pos.session.identity.Member;
import com.bilt.pos.session.input.ConfirmationOptions;
import com.bilt.pos.session.input.InputOptions;
import com.bilt.pos.session.input.MenuOptions;
import com.bilt.pos.session.input.MenuSelection;
import com.bilt.pos.session.input.PinMode;
import com.bilt.pos.session.input.PinOptions;
import com.bilt.pos.session.input.PinResult;
import com.bilt.pos.session.input.Signature;
import com.bilt.pos.session.internal.BasketDisplay;
import com.bilt.pos.session.internal.BasketDisplayRenderer;
import com.bilt.pos.session.internal.DisplayRouter;
import com.bilt.pos.session.internal.IdentityManager;
import com.bilt.pos.session.internal.InputManager;
import com.bilt.pos.session.internal.NexoExchange;
import com.bilt.pos.session.internal.NexoMessageFactory;
import com.bilt.pos.session.internal.PaymentOrchestrator;
import com.bilt.pos.session.internal.PoiRef;
import com.bilt.pos.session.internal.PresetServiceIds;
import com.bilt.pos.session.internal.ReversalManager;
import com.bilt.pos.session.internal.ReversalMovement;
import com.bilt.pos.session.internal.SaleItemMapper;
import com.bilt.pos.session.internal.SessionSignalCodec;
import com.bilt.pos.session.internal.StoredValueManager;
import com.bilt.pos.session.internal.Wire;
import com.bilt.pos.session.settlement.AbandonedSettlementRecord;
import com.bilt.pos.session.settlement.CardPaymentRecord;
import com.bilt.pos.session.settlement.CommittedStep;
import com.bilt.pos.session.settlement.ExternalPayment;
import com.bilt.pos.session.settlement.OriginalSaleRecord;
import com.bilt.pos.session.settlement.RefundAllocation;
import com.bilt.pos.session.settlement.RefundAllocationType;
import com.bilt.pos.session.settlement.SettlementContext;
import com.bilt.pos.session.settlement.SettlementFailure;
import com.bilt.pos.session.settlement.SettlementMovement;
import com.bilt.pos.session.settlement.SettlementOptions;
import com.bilt.pos.session.settlement.SettlementRecovery;
import com.bilt.pos.session.settlement.SettlementResult;
import com.bilt.pos.session.settlement.SettlementStep;
import com.bilt.pos.session.settlement.SettlementType;
import com.bilt.pos.session.settlement.StoredValueLoad;
import com.bilt.pos.session.storedvalue.StoredValueBalance;
import com.bilt.pos.session.storedvalue.StoredValueCard;
import com.bilt.pos.session.storedvalue.StoredValueOperationResult;
import jakarta.xml.bind.JAXBException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * The Nexo-backed {@link TerminalShopperSession}: the terminal-facing half of a shopper session on
 * top of the basket and member state {@link AbstractShopperSession} provides. Every operation maps
 * to Sale to POI 3.0 messages exchanged through the configured {@link TerminalClient}.
 */
final class NexoTerminalShopperSession extends AbstractShopperSession
    implements TerminalShopperSession, PresetServiceIds {

  private static final Logger LOGGER = Logger.getLogger(NexoTerminalShopperSession.class.getName());
  private static final OriginalSaleRecord NO_SETTLEMENT = OriginalSaleRecord.builder().build();

  /** Mutually exclusive runtime activity; recovery and basket state live separately. */
  private enum SessionPhase {
    OPEN,
    SETTLING,
    VOIDING,
    ENDING,
    ENDED
  }

  private final TerminalClient client;
  private final NexoMessageFactory factory;
  private final ThreadLocal<String> presetServiceId = new ThreadLocal<>();
  private final ServiceIdProvider serviceIdProvider;
  private final ServiceIdListener serviceIdListener;
  private final NexoExchange exchange;
  private final DisplayRouter router;
  private final BasketDisplay display;
  private final DisplayRenderer displayRenderer;
  private final Consumer<Basket> onBasketUpdated;
  private final boolean autoDisplay;

  private final IdentityManager identityManager;
  private final SessionMember memberState;
  private final InputManager inputManager;
  private final ReversalManager reversalManager;
  private final PaymentOrchestrator paymentOrchestrator;
  private final StoredValueManager storedValueManager;

  private volatile boolean abortRequested;
  private volatile SessionPhase phase = SessionPhase.OPEN;
  private volatile boolean basketConsumed;
  private volatile StoredValueCard storedValueCard;
  // Compact reversal/refund metadata for the latest settlement. Keeping
  // the public result itself would retain its basket, receipts, and ledger.
  private volatile OriginalSaleRecord lastSettlementRecord = NO_SETTLEMENT;
  private volatile boolean lastSettlementIncludesRefunds;
  // Raised only when a same-session void reverses at least one movement
  // before failing. Replacing or ending the session would discard the
  // in-memory progress that makes the next void retry idempotent.
  private volatile boolean lastPaymentVoidIncomplete;
  // Raised when a full refund() stops after returning some of the payment's card payments but not
  // all. Ending the session or replacing the payment would discard the progress that makes the
  // next refund() send only the card payments still standing.
  private volatile boolean lastPaymentRefundIncomplete;
  // Refund/void mutual exclusion and void-resume progress for the most
  // recent successful settlement (see ReversalGuards). A later settlement
  // replaces this target and resets the guard.
  private final ReversalGuards guards = new ReversalGuards("payment");
  // A failed settlement may leave movements standing when its rollback
  // itself fails. The concrete recovery state is retained directly rather
  // than encoded in a broad session lifecycle state.
  private volatile List<PaymentOrchestrator.StandingRollback> standingMovements = List.of();
  // set while a drain has claimed the list and is reversing on the wire:
  // an empty standingMovements alone is ambiguous between "nothing
  // standing" and "claimed by an in-flight drain", and sealing the session
  // on the latter would strand the movements if the drain then fails
  private volatile boolean drainInFlight;
  // Refund allocations are real outward movements; once one commits in a
  // settlement that later fails, a retry must not send it again. The retry
  // may continue only with the same allocation prefix.
  private volatile List<RefundAllocation> committedRefundAllocations = List.of();
  private volatile List<SettlementMovement> committedRefundMovements = List.of();
  // whether a committed refund allocation already carried the return itemization to the terminal
  private volatile boolean committedRefundSaleItemsSent;
  // Prior-sale voids do not use this session's latest settlement record or
  // guards, but they still need resume state when one movement reversed and
  // a later one failed. The target record prevents applying that progress
  // to a different prior sale.
  private volatile OriginalSaleRecord priorSaleVoidTarget;
  private volatile Set<ReversalMovement.Key> priorSaleVoidReversedMovements =
      ConcurrentHashMap.newKeySet();
  // What the void attempts of the most recent payment, and of the prior sale being voided, have
  // reversed so far, as the register sees it: a void error names only its own attempt's progress,
  // and an abandon hands over every attempt's.
  private volatile List<ReversedMovement> lastPaymentVoidReversed = List.of();
  private volatile List<ReversedMovement> priorSaleVoidReversed = List.of();
  // The refund allocations of the settlement whose committed prefix is recorded above, so an
  // abandon can hand over the ones still to send.
  private volatile List<RefundAllocation> pendingRefundAllocations = List.of();
  // Raised when the register took over a half-done void or refund of the most recent payment
  // (ReversalDecision.ABANDON, abandonRecovery()). The session dropped the progress that keeps a
  // retry from reversing a movement twice, so it no longer reverses that payment itself.
  private volatile boolean lastPaymentAbandoned;
  // What the failed settlement's rollback, and the drains retrying it, did reverse, for the record
  // abandonRecovery() hands over with the movements still standing.
  private volatile List<ReversedMovement> rollbackReversed = List.of();
  // The movements handed to the register as already reversed; a void naming one is refused.
  private final Set<ReversalMovement.Key> handedOverReversals = ConcurrentHashMap.newKeySet();

  // the session's Terminal facade, created lazily by terminal(); it has
  // its own executor and exchange, so the session's lifecycle never
  // constrains it (and vice versa)
  private volatile Terminal terminal;

  NexoTerminalShopperSession(TerminalShopperSession.Builder builder) {
    super(
        builder.saleId,
        builder.currency,
        builder.storeLocation,
        builder.callbackExecutor,
        builder.onBackgroundError,
        builder.poiId,
        builder.phase,
        builder.attributes,
        builder.widgets,
        builder.credentials,
        builder.environment);
    this.client = builder.client;
    this.autoDisplay = builder.autoDisplay;
    this.displayRenderer =
        builder.displayRenderer != null ? builder.displayRenderer : new BasketDisplayRenderer();
    this.onBasketUpdated = builder.onBasketUpdated;
    this.serviceIdProvider = builder.serviceIdProvider;
    this.serviceIdListener = builder.serviceIdListener;
    this.factory =
        new NexoMessageFactory(
            builder.saleId,
            builder.poiId,
            builder.storeLocation,
            serviceIdProvider,
            serviceIdListener);
    this.router = new DisplayRouter(builder.client, builder.externalDisplayClient);
    this.exchange = new NexoExchange(router, factory);
    this.identityManager = new IdentityManager(exchange);
    this.memberState =
        new SessionMember(
            lock,
            operations,
            this::resolveOnTerminal,
            this::enrichOnTerminal,
            this::ended,
            builder.onMemberChanged,
            this::memberChanged,
            builder.member);
    this.inputManager = new InputManager(exchange);
    this.storedValueManager = new StoredValueManager(exchange, builder.currency);
    this.reversalManager = new ReversalManager(exchange, builder.currency, storedValueManager);
    this.paymentOrchestrator =
        new PaymentOrchestrator(exchange, builder.currency, storedValueManager);
    this.display = new BasketDisplay(exchange, displayRenderer, builder.currency);
    if (autoDisplay) {
      // first in line, so the customer display never waits behind a widget
      observers.addFirst(new AutoDisplayPush(display, this::basketDisplayIsCurrent));
    }
  }

  @Override
  public String getPoiId() {
    return factory.getPoiId();
  }

  // ─── Basket ───

  @Override
  void requireBasketMutable() {
    if (closingOrEnded()) {
      throw new IllegalStateException("the basket cannot be modified after end()");
    }
    if (moneyMovementInFlight()) {
      throw new IllegalStateException(
          "the basket cannot be modified while money movement is in flight");
    }
    if (basketConsumed) {
      throw new IllegalStateException(
          "the basket has already settled; call clear() " + "before starting another basket");
    }
    if (hasCommittedRefundAllocations()) {
      throw new IllegalStateException(
          "the basket cannot be modified after "
              + "refund allocations have committed; retry settle() with the "
              + "same refund allocations");
    }
  }

  @Override
  void requireBasketClearable() {
    if (closingOrEnded()) {
      throw new IllegalStateException("the basket cannot be cleared after end()");
    }
    if (moneyMovementInFlight()) {
      throw new IllegalStateException(
          "the basket cannot be cleared while money movement is in flight");
    }
    if (rollbackIncomplete()) {
      throw new IllegalStateException(
          "the basket cannot be cleared while a failed "
              + "settlement rollback is incomplete; finish the unwind first");
    }
    if (lastPaymentVoidIncomplete) {
      throw new IllegalStateException(
          "the basket cannot be cleared while a void "
              + "of the most recent payment is partially complete; retry "
              + "voidTransaction() first");
    }
    if (lastPaymentRefundIncomplete) {
      throw new IllegalStateException(
          "the basket cannot be cleared while a refund "
              + "of the most recent payment's card payments is partially complete; retry "
              + "refund() first");
    }
    if (hasCommittedRefundAllocations()) {
      throw new IllegalStateException(
          "the basket cannot be cleared after refund "
              + "allocations have committed; retry settle() with the same allocations");
    }
  }

  @Override
  boolean basketConsumed() {
    return basketConsumed;
  }

  /**
   * A cleared basket also drops the stored-value tender selected for the previous one and returns
   * the checkout to {@link CheckoutPhase#SCANNING} for the next transaction.
   */
  @Override
  void basketCleared() {
    basketConsumed = false;
    storedValueCard = null;
    context().phase(CheckoutPhase.SCANNING);
  }

  private boolean basketDisplayIsCurrent() {
    return phase == SessionPhase.OPEN && !basketConsumed;
  }

  // ─── Member Identification ───

  @Override
  public SessionResult<IdentifyResult> identifyMember() {
    return identifyMember(IdentifyOptions.defaults());
  }

  @Override
  public SessionResult<IdentifyResult> identifyMember(IdentifyOptions options) {
    Objects.requireNonNull(options, "options");
    return operation(
        "identifyMember",
        () -> {
          int attachments = memberState.attachments();
          return completeIdentify(
              identifyStateChecked(
                  () -> identityManager.identifyPrompted(options, currentSaleTransaction())),
              attachments);
        });
  }

  @Override
  public SessionResult<IdentifyResult> identifyMember(Member pending) {
    Objects.requireNonNull(pending, "pending");
    if (pending.isResolved()) {
      throw new IllegalArgumentException(
          "identifyMember(Member) looks up a member pending resolution "
              + "(Member.idResolver()...); a resolved member attaches through member(Member)");
    }
    return operation(
        "identifyMember",
        () -> {
          int attachments = memberState.attachments();
          return completeIdentify(
              identifyStateChecked(() -> identityManager.identifyByIdentifier(pending.resolver())),
              attachments);
        });
  }

  @Override
  SessionMember memberState() {
    return memberState;
  }

  /**
   * The {@link MemberResolver} behind {@link #member(Member)}: the same terminal lookup as {@link
   * #identifyMember(Member)}, mapped to the resolver contract — found attaches, not found and
   * suspended clear, a cancelled (aborted) lookup learns nothing and leaves the member pending.
   */
  private Member resolveOnTerminal(Member pending) {
    requireOpen("member");
    IdentifyResult result = identityManager.identifyByIdentifier(pending.resolver());
    if (result.getStatus() == IdentifyStatus.FOUND) {
      return Member.resolved(result);
    }
    return result.getStatus() == IdentifyStatus.CANCELLED ? pending : null;
  }

  private Member enrichOnTerminal(Member attached) {
    requireOpen("member");
    IdentifyResult result = identityManager.identifyByMemberId(attached.memberId());
    if (result.getStatus() == IdentifyStatus.FOUND) {
      return Member.resolved(result);
    }
    if (result.getStatus() != IdentifyStatus.CANCELLED) {
      throw new SessionException(
          new SessionError(
              SessionErrorCode.DECLINED,
              "the terminal did not confirm the attached loyalty member id: "
                  + result.getStatus()));
    }
    return attached;
  }

  private IdentifyResult identifyStateChecked(Supplier<IdentifyResult> lookup) {
    requireOpen("identifyMember");
    return lookup.get();
  }

  // nexo addresses the reversed sale through ReversalData's OriginalPOITransaction, so a reversal's
  // own SaleTransactionID is the live basket's identity — correct even for a sale settled before
  // basket().clear().
  private TransactionIdentificationType currentSaleTransaction() {
    lock.lock();
    try {
      return basketEngine().getSaleTransaction();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Applies an identification outcome to the session unless the session ended while the lookup was
   * on the wire, in which case the outcome is discarded like any other late prompt result, and
   * leaves a member the POS attached while the lookup was on the wire alone. The member change, if
   * any, is announced once the lock is released.
   */
  private IdentifyResult completeIdentify(IdentifyResult result, int attachmentsAtStart) {
    lock.lock();
    try {
      if (phase == SessionPhase.ENDED) {
        throw discardedAfterEnd("identifyMember");
      }
      memberState.applyIdentification(result, attachmentsAtStart);
    } finally {
      lock.unlock();
    }
    memberState.flush();
    return result;
  }

  // ─── Card acquisition ───

  @Override
  public SessionResult<CardAcquisitionResult> acquireCard() {
    return acquireCard(CardAcquisitionOptions.defaults());
  }

  @Override
  public SessionResult<CardAcquisitionResult> acquireCard(CardAcquisitionOptions options) {
    Objects.requireNonNull(options, "options");
    return operation(
        "acquireCard",
        () -> {
          requireOpen("acquireCard");
          CardAcquisitionResult acquired =
              identityManager.acquireCard(options, currentSaleTransaction());
          discardIfEndedMidFlight("acquireCard");
          return acquired;
        });
  }

  // ─── Input (nexo native) ───

  @Override
  public SessionResult<String> requestDigitString(String prompt) {
    return requestDigitString(prompt, InputOptions.defaults());
  }

  @Override
  public SessionResult<String> requestDigitString(String prompt, InputOptions options) {
    Objects.requireNonNull(prompt, "prompt");
    Objects.requireNonNull(options, "options");
    return inputOperation("requestDigitString", () -> inputManager.digitString(prompt, options));
  }

  @Override
  public SessionResult<BigDecimal> requestDecimalString(String prompt) {
    return requestDecimalString(prompt, InputOptions.defaults());
  }

  @Override
  public SessionResult<BigDecimal> requestDecimalString(String prompt, InputOptions options) {
    Objects.requireNonNull(prompt, "prompt");
    Objects.requireNonNull(options, "options");
    return inputOperation(
        "requestDecimalString", () -> inputManager.decimalString(prompt, options));
  }

  @Override
  public SessionResult<String> requestTextString(String prompt) {
    return requestTextString(prompt, InputOptions.defaults());
  }

  @Override
  public SessionResult<String> requestTextString(String prompt, InputOptions options) {
    Objects.requireNonNull(prompt, "prompt");
    Objects.requireNonNull(options, "options");
    return inputOperation("requestTextString", () -> inputManager.textString(prompt, options));
  }

  @Override
  public SessionResult<Boolean> requestConfirmation(String prompt) {
    return requestConfirmation(prompt, ConfirmationOptions.defaults());
  }

  @Override
  public SessionResult<Boolean> requestConfirmation(String prompt, ConfirmationOptions options) {
    Objects.requireNonNull(prompt, "prompt");
    Objects.requireNonNull(options, "options");
    return inputOperation("requestConfirmation", () -> inputManager.confirmation(prompt, options));
  }

  @Override
  public SessionResult<MenuSelection> requestMenuEntry(String prompt, List<String> entries) {
    return requestMenuEntry(prompt, entries, MenuOptions.defaults());
  }

  @Override
  public SessionResult<MenuSelection> requestMenuEntry(
      String prompt, List<String> entries, MenuOptions options) {
    Objects.requireNonNull(prompt, "prompt");
    Objects.requireNonNull(options, "options");
    if (entries == null || entries.isEmpty()) {
      throw new IllegalArgumentException("entries must not be empty");
    }
    List<String> entriesCopy = List.copyOf(entries);
    return inputOperation(
        "requestMenuEntry", () -> inputManager.menuEntry(prompt, entriesCopy, options));
  }

  // ─── Input (XSD-based) ───

  @Override
  public SessionResult<Signature> requestSignature(String prompt) {
    Objects.requireNonNull(prompt, "prompt");
    return inputOperation("requestSignature", () -> inputManager.signature(prompt));
  }

  @Override
  public SessionResult<Boolean> requestAmountConfirmation(BigDecimal amount, String prompt) {
    Objects.requireNonNull(amount, "amount");
    Objects.requireNonNull(prompt, "prompt");
    return inputOperation(
        "requestAmountConfirmation",
        () -> inputManager.amountConfirmation(amount, prompt, getCurrency()));
  }

  // ─── PIN ───

  @Override
  public SessionResult<PinResult> requestPinEntry(PinOptions options) {
    Objects.requireNonNull(options, "options");
    return inputOperation("requestPinEntry", () -> inputManager.pin(PinMode.PIN_ENTER, options));
  }

  @Override
  public SessionResult<PinResult> requestPinVerify(PinOptions options) {
    Objects.requireNonNull(options, "options");
    return inputOperation("requestPinVerify", () -> inputManager.pin(PinMode.PIN_VERIFY, options));
  }

  @Override
  public SessionResult<PinResult> requestPinVerifyOnly(PinOptions options) {
    Objects.requireNonNull(options, "options");
    return inputOperation(
        "requestPinVerifyOnly", () -> inputManager.pin(PinMode.PIN_VERIFY_ONLY, options));
  }

  private <T> SessionResult<T> inputOperation(String name, Supplier<T> body) {
    return operation(
        name,
        () -> {
          requireOpen(name);
          T value = body.get();
          discardIfEndedMidFlight(name);
          return value;
        });
  }

  /**
   * Post-completion guard for read-only prompts: {@code abort()} — safe from any thread — can end
   * the session while the request is on the wire. An outcome arriving after that is discarded
   * rather than delivered: the register aborted, so stale customer input, PIN, or card data must
   * not reach {@code onSuccess}.
   */
  private void discardIfEndedMidFlight(String operationName) {
    lock.lock();
    try {
      if (phase == SessionPhase.ENDED) {
        throw discardedAfterEnd(operationName);
      }
    } finally {
      lock.unlock();
    }
  }

  /** The discard error for an outcome that arrived after the session moved on. */
  private static SessionException discardedAfterEnd(String operationName) {
    return new SessionException(
        new SessionError(
            SessionErrorCode.INVALID_STATE,
            operationName + " completed after the session ended; the result was discarded"));
  }

  private void requireOpen(String operationName) {
    if (closingOrEnded()) {
      throw invalidState(operationName + " is not allowed after end(); create a new session");
    }
  }

  @Override
  boolean closingOrEnded() {
    return phase == SessionPhase.ENDING || phase == SessionPhase.ENDED;
  }

  @Override
  void requireMemberChangeable() {
    if (moneyMovementInFlight()) {
      throw new IllegalStateException(
          "the member cannot be changed while money movement is in flight");
    }
  }

  private boolean moneyMovementInFlight() {
    return phase == SessionPhase.SETTLING || phase == SessionPhase.VOIDING;
  }

  // ─── Stored Value ───

  @Override
  public void setStoredValueCard(String cardNumber) {
    setStoredValueTender(cardNumber == null ? null : StoredValueCard.number(cardNumber));
  }

  @Override
  public void setStoredValueCard(StoredValueCard card) {
    setStoredValueTender(card);
  }

  private void setStoredValueTender(StoredValueCard card) {
    lock.lock();
    try {
      if (closingOrEnded()) {
        throw new IllegalStateException("the stored-value tender cannot be changed after end()");
      }
      if (moneyMovementInFlight()) {
        throw new IllegalStateException(
            "the stored-value tender cannot be changed " + "while money movement is in flight");
      }
      if (basketConsumed) {
        throw new IllegalStateException(
            "the basket has already settled; call "
                + "basket().clear() before selecting another tender");
      }
      this.storedValueCard = card;
    } finally {
      lock.unlock();
    }
  }

  @Override
  public SessionResult<StoredValueBalance> storedValueBalance(StoredValueCard card) {
    Objects.requireNonNull(card, "card");
    return operation(
        "storedValueBalance",
        () -> {
          requireOpen("storedValueBalance");
          return storedValueManager.balance(card);
        });
  }

  @Override
  public SessionResult<StoredValueOperationResult> storedValueActivate(
      StoredValueCard card, BigDecimal initialAmount) {
    Objects.requireNonNull(initialAmount, "initialAmount");
    requireNonNegative(initialAmount);
    return storedValueOperation(
        "storedValueActivate", StoredValueTransactionTypeEnum.ACTIVATE, card, initialAmount);
  }

  @Override
  public SessionResult<StoredValueOperationResult> storedValueLoad(
      StoredValueCard card, BigDecimal amount) {
    requirePositiveAmount(amount);
    return storedValueOperation(
        "storedValueLoad", StoredValueTransactionTypeEnum.LOAD, card, amount);
  }

  @Override
  public SessionResult<StoredValueOperationResult> storedValueUnload(
      StoredValueCard card, BigDecimal amount) {
    requirePositiveAmount(amount);
    return storedValueOperation(
        "storedValueUnload", StoredValueTransactionTypeEnum.UNLOAD, card, amount);
  }

  @Override
  public SessionResult<StoredValueOperationResult> storedValueDeactivate(StoredValueCard card) {
    return storedValueOperation(
        "storedValueDeactivate", StoredValueTransactionTypeEnum.UNLOAD, card, BigDecimal.ZERO);
  }

  @Override
  public SessionResult<StoredValueOperationResult> storedValueReserve(
      StoredValueCard card, BigDecimal amount) {
    requirePositiveAmount(amount);
    return storedValueOperation(
        "storedValueReserve", StoredValueTransactionTypeEnum.RESERVE, card, amount);
  }

  @Override
  public SessionResult<StoredValueOperationResult> storedValueReverse(
      String originalPoiTransactionId, Instant originalPoiTransactionTimestamp) {
    Objects.requireNonNull(originalPoiTransactionId, "originalPoiTransactionId");
    String serviceId = takePresetServiceId();
    return operation(
        "storedValueReverse",
        () -> {
          requireOpen("storedValueReverse");
          return storedValueManager.operation(
              StoredValueTransactionTypeEnum.REVERSE,
              null,
              null,
              originalPoiTransactionId,
              originalPoiTransactionTimestamp,
              currentSaleTransaction(),
              storedValueServiceId(serviceId));
        });
  }

  @Override
  public SessionResult<StoredValueOperationResult> storedValueDuplicate(StoredValueCard card) {
    return storedValueOperation(
        "storedValueDuplicate", StoredValueTransactionTypeEnum.DUPLICATE, card, null);
  }

  private SessionResult<StoredValueOperationResult> storedValueOperation(
      String name, StoredValueTransactionTypeEnum type, StoredValueCard card, BigDecimal amount) {
    Objects.requireNonNull(card, "card");
    String serviceId =
        type == StoredValueTransactionTypeEnum.DUPLICATE ? null : takePresetServiceId();
    return operation(
        name,
        () -> {
          requireOpen(name);
          return storedValueManager.operation(
              type,
              card,
              amount,
              null,
              null,
              currentSaleTransaction(),
              storedValueServiceId(serviceId));
        });
  }

  private String storedValueServiceId(String preset) {
    return preset != null ? preset : factory.mintServiceId(MessageCategoryType.STORED_VALUE);
  }

  @Override
  public String mintServiceId(MessageCategoryType category) {
    return factory.mintServiceId(category);
  }

  @Override
  public <T> T withPresetServiceId(String serviceId, Supplier<T> create) {
    presetServiceId.set(Objects.requireNonNull(serviceId, "serviceId"));
    try {
      return create.get();
    } finally {
      presetServiceId.remove();
    }
  }

  /** The id a host preset for the operation being created on this thread, consumed once. */
  private String takePresetServiceId() {
    String serviceId = presetServiceId.get();
    presetServiceId.remove();
    return serviceId;
  }

  private static void requirePositiveAmount(BigDecimal amount) {
    Objects.requireNonNull(amount, "amount");
    if (amount.signum() <= 0) {
      throw new IllegalArgumentException("amount must be positive");
    }
  }

  private static void requireNonNegative(BigDecimal amount) {
    if (amount.signum() < 0) {
      throw new IllegalArgumentException("amount must not be negative");
    }
  }

  // ─── Settlement ───

  @Override
  public SettlementFlow settle() {
    return settle(SettlementOptions.defaults());
  }

  @Override
  public SettlementFlow settle(SettlementOptions options) {
    Objects.requireNonNull(options, "options");
    operations.track("settle");
    return new SettlementFlow(flow -> executeSettlement(flow, options)).session(operations);
  }

  private SettlementResult executeSettlement(SettlementFlow flow, SettlementOptions options) {
    operations.begin("settle");
    PaymentOrchestrator.Request request = new PaymentOrchestrator.Request();
    Basket fullBasket;
    Basket chargePortion;
    BigDecimal returnTotal;
    BigDecimal refundAmount;
    boolean netSettlement;
    CheckoutPhase resumePhase = null;
    boolean tendering = false;
    boolean settled = false;
    lock.lock();
    try {
      requireOpen("settle");
      if (moneyMovementInFlight()) {
        throw invalidState("settle() is not allowed while money movement is in flight");
      }
      if (lastPaymentVoidIncomplete) {
        throw invalidState(
            "a void of the most recent payment is partially complete; "
                + "retry voidTransaction() before starting another settlement");
      }
      if (lastPaymentRefundIncomplete) {
        throw invalidState(
            "a refund of the most recent payment's card payments is partially complete; "
                + "retry refund() before starting another settlement");
      }
      if (basketConsumed) {
        throw invalidState(
            "the basket has already settled; call basket().clear() "
                + "before starting another settlement");
      }
      if (basketEngine().isEmpty()) {
        throw invalidState("the basket is empty; settlement cannot start");
      }
      fullBasket = basketEngine().snapshot();
      chargePortion = fullBasket.chargePortion();
      returnTotal = fullBasket.returnTotal();
      netSettlement = options.getSettlementType() == SettlementType.NET;
      refundAmount = fullBasket.getRefundAmount(options.getSettlementType());
      validateSettlementOptions(fullBasket, chargePortion, returnTotal, refundAmount, options);
      if (chargePortion.isEmpty() && returnTotal.signum() == 0) {
        throw invalidState("settlement requires a sale, return, or credit line");
      }
      Basket chargeBasket = netSettlement ? fullBasket : chargePortion;
      if ((chargeBasket.isEmpty() || chargeBasket.getGrandTotal().signum() <= 0)
          && options.getCashback() != null) {
        throw invalidState("cashback requires a card charge in the settlement");
      }
      phase = SessionPhase.SETTLING;
      // A failed or aborted settlement hands the checkout back to the
      // phase it was in when this settlement was accepted, read under the
      // same lock so a concurrent clear() cannot slip in between.
      resumePhase = context().phase();
      context().phase(CheckoutPhase.TENDERING);
      tendering = true;
      // the abort flag is scoped to a single settlement run: a stale
      // abort left over from an earlier operation must
      // not kill a legitimate retry at its first checkAbort
      abortRequested = false;
      // the member the settlement charges and records, frozen under the same lock that
      // refuses member changes from here until it finishes
      request.member = identifiedMember();
    } finally {
      lock.unlock();
    }
    request.storedValueCard = storedValueCard;
    request.options = options;
    request.basket = netSettlement ? fullBasket : chargePortion;
    request.fullBasket = fullBasket;
    request.abortRequested = () -> abortRequested;
    // movements an incomplete unwind left standing are kept so that
    // voidTransaction() on the failed session can finish the reversal
    request.onUnreversed = movements -> standingMovements = List.copyOf(movements);
    request.onAbandoned =
        record -> {
          lock.lock();
          try {
            standingMovements = List.of();
            clearCommittedRefundAllocations();
          } finally {
            lock.unlock();
          }
        };
    request.handlers.beforeStep = flow.beforeStepHandler();
    request.handlers.onRebatesRedeemed = flow.rebatesHandler();
    request.handlers.onPointsRedeemed = flow.pointsHandler();
    request.handlers.onGiftCardPayment = flow.giftCardHandler();
    request.handlers.onPartialCardApproval = flow.partialCardApprovalHandler();
    request.handlers.onMovement = flow.movementHandler();
    request.handlers.onError = flow.errorHandler();

    try {
      // a previous run's incomplete rollback left movements standing:
      // finish that unwind before charging anew — a retry on top of
      // them would double-charge the tender or double-commit loyalty
      if (rollbackIncomplete()) {
        try {
          drainStandingMovements();
        } catch (SessionException e) {
          throw new SessionException(
              Wire.annotated(
                  e.getError(),
                  "the previous payment's rollback is still incomplete; the "
                      + "retry did not start: "
                      + e.getError().getMessage(),
                  e));
        }
      }
      if (!hasCommittedRefundAllocations()) {
        // only skips are recorded: nothing moved, so nothing binds this run
        clearCommittedRefundAllocations();
      }
      List<SettlementMovement> refundMovements =
          new ArrayList<>(committedRefundMovementsSnapshot());
      List<CommittedStep> committedRefundSteps = committedRefundSteps(refundMovements);
      int committedRefundCount = committedRefundAllocationsCount();
      List<RefundAllocation> refunds = options.getRefunds();
      validateCommittedRefundRetry(refunds);
      List<RefundAllocation> pendingAllocations =
          refunds.subList(committedRefundCount, refunds.size());
      pendingRefundAllocations = List.copyOf(refunds);
      refundMovements.addAll(
          executeRefundAllocations(
              flow,
              request,
              fullBasket,
              pendingAllocations,
              committedRefundSteps,
              committedRefundSaleItemsSent,
              netSettlement && refundAmount.signum() > 0));
      request.priorSteps = committedRefundSteps;
      request.priorMovements = List.copyOf(refundMovements);
      boolean chargeSideWork =
          request.basket.getGrandTotal().signum() > 0 || !options.getFulfillments().isEmpty();
      SettlementResult purchaseResult;
      try {
        purchaseResult = chargeSideWork ? paymentOrchestrator.run(request) : null;
      } catch (SessionException e) {
        if (!rollbackIncomplete()) {
          throw e;
        }
        rollbackReversed = e.getError().getReversedMovements();
        if (!e.getError().getStandingMovements().isEmpty()) {
          throw e;
        }
        // an invalid recovery or an unresolved request leaves the committed
        // movements standing without an unwind: say which, as an abort does
        throw new SessionException(
            Wire.withProgress(
                e.getError(),
                e.getError().getReversedMovements(),
                PaymentOrchestrator.standingMovements(standingMovements)),
            e.getAbandonedSettlement());
      }
      SettlementResult result =
          combineSettlementResult(fullBasket, purchaseResult, refundMovements, netSettlement);
      showFinalSettlement(result.getFinalBasket());
      lock.lock();
      try {
        basketConsumed = true;
        lastSettlementRecord =
            result.toOriginalSaleRecord(
                request.member == null ? null : request.member.getMemberId());
        lastSettlementIncludesRefunds = returnTotal.signum() > 0;
        lastPaymentVoidIncomplete = false;
        lastPaymentRefundIncomplete = false;
        lastPaymentAbandoned = false;
        lastPaymentVoidReversed = List.of();
        clearCommittedRefundAllocations();
        // this settlement replaced the void target, so the guard on
        // the previous one and all of its resume progress lift.
        guards.reset();
        context().phase(CheckoutPhase.COMPLETE);
        settled = true;
      } finally {
        lock.unlock();
      }
      if (abortRequested) {
        LOGGER.warning(
            "abort() arrived after settlement completed; the transaction "
                + "stands — use voidTransaction() to reverse it");
      }
      return result;
    } finally {
      lock.lock();
      try {
        phase = SessionPhase.OPEN;
        if (tendering && !settled) {
          context().phase(resumePhase);
        }
      } finally {
        lock.unlock();
      }
    }
  }

  private List<SettlementMovement> executeRefundAllocations(
      SettlementFlow flow,
      PaymentOrchestrator.Request request,
      Basket basket,
      List<RefundAllocation> allocations,
      List<CommittedStep> committedSteps,
      boolean refundSaleItemsAlreadySent,
      boolean netRefund) {
    List<SettlementMovement> movements = new ArrayList<>();
    Function<SettlementContext, String> beforeStep = flow.beforeStepHandler();
    Consumer<SettlementMovement> onMovement = flow.movementHandler();
    Function<SettlementFailure, SettlementRecovery> onError = flow.errorHandler();
    List<SaleItem> refundSaleItems =
        refundSaleItemsAlreadySent
            ? List.of()
            : netRefund
                ? SaleItemMapper.toNetRefundSaleItems(basket)
                : SaleItemMapper.toRefundSaleItems(basket.returnPortion());
    boolean refundSaleItemsSent = refundSaleItemsAlreadySent;
    for (int index = 0; index < allocations.size(); index++) {
      RefundAllocation allocation = allocations.get(index);
      SettlementStep step = refundStep(allocation.getType());
      MessageCategoryType category = refundCategory(allocation.getType());
      // Allocations are tender-level, not line-level. Carry the
      // complete return itemization once, on the first refund
      // PaymentRequest, so split refunds do not duplicate receipt
      // lines across tender legs.
      List<SaleItem> saleItems =
          !refundSaleItemsSent
                  && carriesRefundSaleItems(allocation.getType())
                  && !refundSaleItems.isEmpty()
              ? refundSaleItems
              : null;
      SettlementMovement movement = null;
      boolean resolved = false;
      while (!resolved) {
        if (abortRequested) {
          throw new SessionException(
              new SessionError(SessionErrorCode.ABORTED, "the settlement was aborted"));
        }
        String serviceId = category == null ? null : factory.mintServiceId(category);
        TransactionIdentificationType saleTransaction =
            SettlementContext.resolveSaleTransactionId(
                step, basket, allocation.getAmount(), committedSteps, serviceId, beforeStep);
        try {
          movement =
              executeRefundAllocation(allocation, step, saleTransaction, serviceId, saleItems);
          resolved = true;
        } catch (SessionException e) {
          // A committed refund cannot be re-charged as compensation, so
          // no answer unwinds the allocations before this one: abort (and
          // the default without a handler) stops with them recorded, and a
          // later settle() with the same allocation prefix resumes.
          if (onError == null
              || abortRequested
              || e.getError().getCode() == SessionErrorCode.ABORTED) {
            throw e;
          }
          SettlementFailure failure =
              refundFailure(
                  step,
                  category,
                  serviceId,
                  allocation,
                  e,
                  allocations.subList(index, allocations.size()));
          SettlementRecovery recovery = onError.apply(failure);
          SettlementRecovery.Action action =
              recovery == null ? SettlementRecovery.Action.ABORT : recovery.getAction();
          switch (action) {
            case RETRY:
              requireDefinitive(failure, "retry", e);
              continue;
            case SKIP:
              if (allocation.countsTowardRefundTotal()) {
                throw invalidRefundRecovery(
                    step,
                    e,
                    "a money refund allocation cannot be skipped; the refund would no "
                        + "longer match the return lines");
              }
              resolved = true;
              continue;
            case EXTERNAL:
              requireDefinitive(failure, "external", e);
              movement =
                  externalRefundMovement(
                      allocation, recovery.getExternalPayment(), saleTransaction, step, e);
              resolved = true;
              continue;
            case ABANDON:
              throw abandonRefundAllocations(
                  request, basket, failure, allocations.subList(index, allocations.size()));
            case ABORT:
            default:
              throw e;
          }
        }
      }
      // an external replacement sent nothing to the terminal, so the itemization is still owed
      boolean carriedSaleItems =
          saleItems != null
              && movement != null
              && movement.getStep() != SettlementStep.EXTERNAL_REFUND;
      refundSaleItemsSent |= carriedSaleItems;
      if (movement == null) {
        // skipped by decision: nothing moved, but the allocation is part
        // of the resolved prefix a retried settle() must not send again
        recordSkippedRefundAllocation(allocation);
        continue;
      }
      movements.add(movement);
      committedSteps.add(
          new CommittedStep(
              movement.getStep(),
              movement.getSaleTransactionId(),
              movement.getPoiTransactionId(),
              movement.getPoiTransactionTimestamp(),
              true));
      recordCommittedRefundAllocation(allocation, movement, carriedSaleItems);
      if (onMovement != null) {
        onMovement.accept(movement);
      }
    }
    return movements;
  }

  /** What {@code onError} sees when a refund allocation fails. */
  private SettlementFailure refundFailure(
      SettlementStep step,
      MessageCategoryType category,
      String serviceId,
      RefundAllocation allocation,
      SessionException failure,
      List<RefundAllocation> remaining) {
    SessionErrorCode code = failure.getError().getCode();
    // refund allocations have no TransactionStatus recovery: a request that
    // may have reached the terminal without an answer stays unknown. A
    // terminal answer carries its ErrorCondition, and is definitive.
    boolean indeterminate =
        serviceId != null
            && failure.getError().getNexoErrorCondition() == null
            && (code == SessionErrorCode.NETWORK
                || code == SessionErrorCode.TIMEOUT
                || code == SessionErrorCode.TERMINAL_ERROR);
    return SettlementFailure.builder()
        .step(step)
        .error(failure.getError())
        .amountDue(allocation.getAmount())
        .committedMovements(committedRefundMovementsSnapshot())
        .outcomeCertainty(
            indeterminate
                ? SettlementFailure.OutcomeCertainty.INDETERMINATE
                : SettlementFailure.OutcomeCertainty.DEFINITIVE)
        .messageCategory(category == null ? null : category.toValue())
        .serviceId(serviceId)
        .committedRefunds(committedRefundAllocations)
        .remainingRefunds(remaining)
        .build();
  }

  /** A retry or an external refund would refund twice if the failed request did go through. */
  private static void requireDefinitive(
      SettlementFailure failure, String action, SessionException cause) {
    if (failure.isIndeterminate()) {
      throw invalidRefundRecovery(
          failure.getStep(),
          cause,
          action
              + " cannot proceed while the outcome of refund request "
              + failure.getServiceId()
              + " is unknown; abort, or abandon it to the register");
    }
  }

  /** An answer the refund allocation cannot carry out, with the failure it answered as cause. */
  private static SessionException invalidRefundRecovery(
      SettlementStep step, SessionException cause, String reason) {
    return new SessionException(
        new SessionError(
            SessionErrorCode.INVALID_STATE,
            "invalid recovery for " + step + ": " + reason,
            null,
            cause));
  }

  /** The register refunds a failed allocation itself, for exactly the allocation's amount. */
  private static SettlementMovement externalRefundMovement(
      RefundAllocation allocation,
      ExternalPayment payment,
      TransactionIdentificationType saleTransaction,
      SettlementStep step,
      SessionException cause) {
    if (!allocation.countsTowardRefundTotal()) {
      throw invalidRefundRecovery(
          step, cause, "an award refund allocation has no amount to refund externally");
    }
    if (payment.getAmount().compareTo(allocation.getAmount()) != 0) {
      throw invalidRefundRecovery(
          step,
          cause,
          "the external refund of "
              + payment.getAmount()
              + " must equal the allocation's "
              + allocation.getAmount());
    }
    return SettlementMovement.builder()
        .step(SettlementStep.EXTERNAL_REFUND)
        .target(allocation.getTarget())
        .amount(payment.getAmount())
        .saleTransactionId(saleTransaction.getTransactionID())
        .externalTenderType(payment.getTenderType())
        .externalReference(payment.getReference())
        .build();
  }

  /**
   * Hands a settlement whose refund allocation failed to the register: the committed refunds stand,
   * the remaining ones were not sent, and the session lets go of them.
   */
  private SessionException abandonRefundAllocations(
      PaymentOrchestrator.Request request,
      Basket basket,
      SettlementFailure failure,
      List<RefundAllocation> remaining) {
    AbandonedSettlementRecord record =
        AbandonedSettlementRecord.builder()
            .settlementId(request.settlementId)
            .abandonedAt(Instant.now())
            .basket(basket)
            .options(request.options)
            .memberId(request.member == null ? null : request.member.getMemberId())
            .failure(failure)
            .outstandingAmount(monetaryAllocationTotal(remaining))
            .committedMovements(committedRefundMovementsSnapshot())
            .remainingRefunds(remaining)
            .build();
    lock.lock();
    try {
      clearCommittedRefundAllocations();
    } finally {
      lock.unlock();
    }
    return new SessionException(
        new SessionError(
            SessionErrorCode.ABANDONED, "settlement recovery was abandoned to the register"),
        record);
  }

  private SettlementMovement executeRefundAllocation(
      RefundAllocation allocation,
      SettlementStep step,
      TransactionIdentificationType saleTransaction,
      String serviceId,
      List<SaleItem> saleItems) {
    switch (allocation.getType()) {
      case CARD:
      case STORED_VALUE:
        {
          RefundResult card =
              reversalManager.refund(
                  allocation.getAmount(),
                  saleItems,
                  allocation.getOriginalPoiTransactionId(),
                  allocation.getOriginalPoiTransactionTimestamp(),
                  null,
                  null,
                  allocation.getMemberId(),
                  saleTransaction,
                  null,
                  null,
                  () -> {},
                  award -> {},
                  serviceId);
          return refundMovement(
              step,
              allocation,
              saleTransaction,
              serviceId,
              card.getRefundedAmount(),
              card.getPoiTransactionId(),
              card.getPoiTransactionTimestamp(),
              null,
              null);
        }
      case STORE_CREDIT:
        StoredValueOperationResult storeCredit =
            storedValueManager.operation(
                StoredValueTransactionTypeEnum.LOAD,
                allocation.getStoredValueCard(),
                allocation.getAmount(),
                null,
                null,
                saleTransaction,
                serviceId);
        return refundMovement(
            step,
            allocation,
            saleTransaction,
            serviceId,
            storeCredit.getAmount(),
            storeCredit.getPoiTransactionId(),
            storeCredit.getPoiTransactionTimestamp(),
            null,
            null);
      case EXTERNAL:
        return refundMovement(
            step,
            allocation,
            saleTransaction,
            null,
            allocation.getAmount(),
            null,
            null,
            null,
            null);
      case POINT_REDEMPTION:
        VoidResult points =
            reversalManager.refundLoyalty(
                ReversalStep.REDEMPTION,
                allocation.getOriginalPoiTransactionId(),
                allocation.getOriginalPoiTransactionTimestamp(),
                allocation.getMemberId(),
                saleTransaction,
                serviceId);
        return refundMovement(
            step,
            allocation,
            saleTransaction,
            serviceId,
            points.getReversedAmount(),
            points.getPoiTransactionId(),
            points.getPoiTransactionTimestamp(),
            points.getPointsReversed(),
            points.getRemainingPointBalance());
      case REBATE:
        VoidResult rebate =
            reversalManager.refundLoyalty(
                ReversalStep.REBATE,
                allocation.getOriginalPoiTransactionId(),
                allocation.getOriginalPoiTransactionTimestamp(),
                allocation.getMemberId(),
                saleTransaction,
                serviceId);
        return refundMovement(
            step,
            allocation,
            saleTransaction,
            serviceId,
            rebate.getReversedAmount(),
            rebate.getPoiTransactionId(),
            rebate.getPoiTransactionTimestamp(),
            rebate.getPointsReversed(),
            rebate.getRemainingPointBalance());
      case AWARD:
        VoidResult award =
            reversalManager.refundLoyalty(
                ReversalStep.AWARD,
                allocation.getOriginalPoiTransactionId(),
                allocation.getOriginalPoiTransactionTimestamp(),
                allocation.getMemberId(),
                saleTransaction,
                serviceId);
        return refundMovement(
            step,
            allocation,
            saleTransaction,
            serviceId,
            BigDecimal.ZERO,
            award.getPoiTransactionId(),
            award.getPoiTransactionTimestamp(),
            award.getPointsReversed(),
            award.getRemainingPointBalance());
      default:
        throw new IllegalArgumentException(
            "unsupported refund allocation type " + allocation.getType());
    }
  }

  private static boolean carriesRefundSaleItems(RefundAllocationType type) {
    return type == RefundAllocationType.CARD || type == RefundAllocationType.STORED_VALUE;
  }

  private static SettlementMovement refundMovement(
      SettlementStep step,
      RefundAllocation allocation,
      TransactionIdentificationType saleTransaction,
      String serviceId,
      BigDecimal actualAmount,
      String poiTransactionId,
      Instant poiTransactionTimestamp,
      Integer points,
      Integer pointBalance) {
    BigDecimal amount = actualAmount != null ? actualAmount : allocation.getAmount();
    return SettlementMovement.builder()
        .step(step)
        .target(allocation.getTarget())
        .amount(amount)
        .saleTransactionId(saleTransaction.getTransactionID())
        .serviceId(serviceId)
        .poiTransactionId(poiTransactionId)
        .poiTransactionTimestamp(poiTransactionTimestamp)
        .memberId(allocation.getMemberId())
        .points(points)
        .pointBalance(pointBalance)
        .build();
  }

  /** The category of the terminal request a refund allocation sends, or {@code null} for none. */
  private static MessageCategoryType refundCategory(RefundAllocationType type) {
    switch (type) {
      case CARD:
      case STORED_VALUE:
        return MessageCategoryType.PAYMENT;
      case STORE_CREDIT:
        return MessageCategoryType.STORED_VALUE;
      case POINT_REDEMPTION:
      case REBATE:
      case AWARD:
        return MessageCategoryType.LOYALTY;
      default:
        return null;
    }
  }

  private static SettlementStep refundStep(RefundAllocationType type) {
    switch (type) {
      case CARD:
        return SettlementStep.CARD_REFUND;
      case STORED_VALUE:
      case STORE_CREDIT:
        return SettlementStep.STORED_VALUE_REFUND;
      case EXTERNAL:
        return SettlementStep.EXTERNAL_REFUND;
      case POINT_REDEMPTION:
        return SettlementStep.POINT_REDEMPTION_REFUND;
      case REBATE:
        return SettlementStep.REBATE_REFUND;
      case AWARD:
        return SettlementStep.AWARD_REFUND;
      default:
        throw new IllegalArgumentException("unsupported refund allocation type " + type);
    }
  }

  private static void validateSettlementOptions(
      Basket basket,
      Basket chargePortion,
      BigDecimal returnTotal,
      BigDecimal netRefundAmount,
      SettlementOptions options) {
    if (chargePortion.getGrandTotal().signum() < 0) {
      throw invalidState(
          "credit lines exceed the sale-side value; credits cannot " + "create a customer payout");
    }
    validateRefundAllocations(returnTotal, netRefundAmount, options);
    validateFulfillments(basket, options.getFulfillments());
  }

  private static void validateRefundAllocations(
      BigDecimal returnTotal, BigDecimal netRefundAmount, SettlementOptions options) {
    List<RefundAllocation> allocations = options.getRefunds();
    if (returnTotal.signum() == 0 && !allocations.isEmpty()) {
      throw invalidState("refund allocations require at least one return line");
    }
    BigDecimal allocated = monetaryAllocationTotal(allocations);
    if (returnTotal.signum() == 0) {
      return;
    }
    if (options.getSettlementType() == SettlementType.REFUND_THEN_CHARGE
        && allocated.compareTo(returnTotal) != 0) {
      throw invalidState(
          "refund allocations total " + allocated + " but return lines total " + returnTotal);
    }
    if (options.getSettlementType() != SettlementType.NET) {
      return;
    }
    if (allocated.compareTo(netRefundAmount) != 0) {
      throw invalidState(
          "net refund allocations total "
              + allocated
              + " but the net refund amount is "
              + netRefundAmount);
    }
  }

  private static void validateFulfillments(Basket basket, List<StoredValueLoad> fulfillments) {
    HashSet<String> fulfilled = new HashSet<>();
    for (StoredValueLoad fulfillment : fulfillments) {
      String reference = fulfillment.getBasketReference();
      if (!fulfilled.add(reference)) {
        throw invalidState(
            "basket line " + reference + " has more than one stored value fulfillment");
      }
      BasketLineItem line = basket.getItemByReference(reference);
      if (line == null) {
        throw invalidState("stored value fulfillment references missing basket line " + reference);
      }
      if (!line.isSale()) {
        throw invalidState("basket line " + reference + " is not a sale and cannot be fulfilled");
      }
      if (line.getOriginalTotal().signum() <= 0) {
        throw invalidState(
            "basket line " + reference + " must have a positive original total for fulfillment");
      }
    }
  }

  private static BigDecimal monetaryAllocationTotal(List<RefundAllocation> allocations) {
    BigDecimal allocated = BigDecimal.ZERO;
    for (RefundAllocation allocation : allocations) {
      if (allocation.countsTowardRefundTotal()) {
        allocated = allocated.add(allocation.getAmount());
      }
    }
    return allocated;
  }

  private void validateCommittedRefundRetry(List<RefundAllocation> allocations) {
    List<RefundAllocation> committed = committedRefundAllocations;
    if (committed.isEmpty()) {
      return;
    }
    if (allocations.size() < committed.size()) {
      throw committedRefundRetryError();
    }
    for (int i = 0; i < committed.size(); i++) {
      if (!Objects.equals(committed.get(i), allocations.get(i))) {
        throw committedRefundRetryError();
      }
    }
  }

  private static SessionException committedRefundRetryError() {
    return invalidState(
        "a previous settlement attempt already committed refund "
            + "allocations; retry settle() with the same refund allocations");
  }

  private int committedRefundAllocationsCount() {
    return committedRefundAllocations.size();
  }

  private List<SettlementMovement> committedRefundMovementsSnapshot() {
    return List.copyOf(committedRefundMovements);
  }

  /**
   * Whether a refund allocation of a failed settlement moved money or loyalty; a skip alone does
   * not.
   */
  private boolean hasCommittedRefundAllocations() {
    return !committedRefundMovements.isEmpty();
  }

  private void recordCommittedRefundAllocation(
      RefundAllocation allocation, SettlementMovement movement, boolean carriedSaleItems) {
    lock.lock();
    try {
      committedRefundSaleItemsSent |= carriedSaleItems;
      List<RefundAllocation> allocations = new ArrayList<>(committedRefundAllocations);
      allocations.add(allocation);
      committedRefundAllocations = List.copyOf(allocations);

      List<SettlementMovement> movements = new ArrayList<>(committedRefundMovements);
      movements.add(movement);
      committedRefundMovements = List.copyOf(movements);
    } finally {
      lock.unlock();
    }
  }

  /** A skipped allocation: nothing moved, but a retry must not send it again. */
  private void recordSkippedRefundAllocation(RefundAllocation allocation) {
    lock.lock();
    try {
      List<RefundAllocation> allocations = new ArrayList<>(committedRefundAllocations);
      allocations.add(allocation);
      committedRefundAllocations = List.copyOf(allocations);
    } finally {
      lock.unlock();
    }
  }

  private void clearCommittedRefundAllocations() {
    committedRefundAllocations = List.of();
    committedRefundMovements = List.of();
    committedRefundSaleItemsSent = false;
    pendingRefundAllocations = List.of();
  }

  private static List<CommittedStep> committedRefundSteps(List<SettlementMovement> movements) {
    List<CommittedStep> steps = new ArrayList<>();
    for (SettlementMovement movement : movements) {
      steps.add(
          new CommittedStep(
              movement.getStep(),
              movement.getSaleTransactionId(),
              movement.getPoiTransactionId(),
              movement.getPoiTransactionTimestamp(),
              true));
    }
    return steps;
  }

  private static SettlementResult combineSettlementResult(
      Basket fullBasket,
      SettlementResult purchase,
      List<SettlementMovement> refundMovements,
      boolean netSettlement) {
    List<SettlementMovement> movements = new ArrayList<>(refundMovements);
    if (purchase != null) {
      movements.addAll(purchase.getMovements());
    }
    BigDecimal cardRefunded = sumMovements(refundMovements, SettlementStep.CARD_REFUND);
    BigDecimal storedValueRefunded =
        sumMovements(refundMovements, SettlementStep.STORED_VALUE_REFUND);
    BigDecimal externalRefunded = sumMovements(refundMovements, SettlementStep.EXTERNAL_REFUND);
    BigDecimal loyaltyRefunded =
        sumMovements(refundMovements, SettlementStep.POINT_REDEMPTION_REFUND)
            .add(sumMovements(refundMovements, SettlementStep.REBATE_REFUND));
    Basket finalBasket =
        purchase == null
            ? fullBasket
            : netSettlement
                ? purchase.getFinalBasket()
                : fullBasket.withSettledChargePortion(purchase.getFinalBasket());
    return (purchase == null ? SettlementResult.builder() : purchase.toBuilder())
        .success(true)
        .finalBasket(finalBasket)
        .cardRefundedAmount(cardRefunded)
        .storedValueRefundedAmount(storedValueRefunded)
        .externalRefundedAmount(externalRefunded)
        .loyaltyRefundedAmount(loyaltyRefunded)
        .movements(movements)
        .build();
  }

  private static BigDecimal sumMovements(List<SettlementMovement> movements, SettlementStep step) {
    BigDecimal total = BigDecimal.ZERO;
    for (SettlementMovement movement : movements) {
      if (movement.getStep() == step && movement.getAmount() != null) {
        total = total.add(movement.getAmount());
      }
    }
    return total;
  }

  private void showFinalSettlement(Basket basket) {
    if (!autoDisplay) {
      return;
    }
    try {
      showBasket(basket);
    } catch (RuntimeException e) {
      operations.backgroundError("the final settlement display", e);
    }
  }

  // ─── Refund ───

  @Override
  public ReversalFlow<RefundResult> refund() {
    operations.track("refund");
    return new ReversalFlow<RefundResult>(flow -> executeRefund(flow, "refund", null, true, null))
        .session(operations);
  }

  @Override
  public ReversalFlow<RefundResult> refund(BigDecimal amount) {
    Objects.requireNonNull(amount, "amount");
    requirePositive(amount);
    operations.track("refund");
    return new ReversalFlow<RefundResult>(flow -> executeRefund(flow, "refund", amount, true, null))
        .session(operations);
  }

  @Override
  public ReversalFlow<RefundResult> refundUnlinked(BigDecimal amount) {
    Objects.requireNonNull(amount, "amount");
    requirePositive(amount);
    operations.track("refundUnlinked");
    String serviceId = takePresetServiceId();
    return new ReversalFlow<RefundResult>(
            flow -> executeRefund(flow, "refundUnlinked", amount, false, serviceId))
        .session(operations);
  }

  private RefundResult executeRefund(
      ReversalFlow<RefundResult> flow,
      String name,
      BigDecimal amount,
      boolean linked,
      String refundServiceId) {
    operations.begin(name);
    requireRefundable(name);
    if (linked) {
      requireNotAbandoned(name + "()");
      guards.requireNoReversedMoneyLeg();
    }
    OriginalSaleRecord paid = linked ? lastSettlementRecord : NO_SETTLEMENT;
    List<ReversalMovement> targets = refundTargets(paid);
    if (linked && targets.isEmpty()) {
      throw invalidState(
          "a linked refund requires a completed payment in this "
              + "session; refund a prior sale through settle() with return lines "
              + "and SettlementOptions refund allocations");
    }
    if (linked && amount != null && targets.size() > 1) {
      throw invalidState(
          "refund(amount) cannot choose between the "
              + targets.size()
              + " card payments of this payment; refund() refunds every one in full, or "
              + "settle() with return lines and a RefundAllocation.card(amount, "
              + "poiTransactionId, timestamp) per card payment refunds part of them");
    }
    boolean awardReversed = linked && guards.awardReversed();
    // a full refund sends one refund per card payment, newest first like a void, and skips
    // those an earlier full refund already returned
    List<ReversalMovement> originals = new ArrayList<>();
    if (!linked) {
      originals.add(new ReversalMovement(ReversalStep.CARD, null, null, amount, TenderType.CARD));
    }
    for (int i = targets.size() - 1; linked && i >= 0; i--) {
      ReversalMovement target = targets.get(i);
      if (amount != null || !guards.refundedInFull(target.getPoiTransactionId())) {
        originals.add(
            amount == null
                ? target
                : new ReversalMovement(
                    ReversalStep.CARD,
                    target.getPoiTransactionId(),
                    target.getPoiTransactionTimestamp(),
                    amount,
                    target.getTender()));
      }
    }
    if (originals.isEmpty() && (awardReversed || paid.getAwardPoiTransactionId() == null)) {
      throw invalidState(
          "the payment was already refunded in full from this session; nothing is left to "
              + "refund");
    }
    RefundResult result;
    try {
      result =
          refundOriginals(flow, amount, linked, refundServiceId, paid, awardReversed, originals);
    } catch (ReversalManager.Abandoned e) {
      // a full refund's error restates what earlier attempts refunded; an earlier attempt's
      // award reversal is the guards' to tell
      throw abandonLastPayment(
          RecoveryOperation.REFUND, e.failure(), paid, linked ? refundReversals() : List.of());
    } catch (RuntimeException e) {
      if (linked && amount == null && refundIncomplete(targets, paid)) {
        lastPaymentRefundIncomplete = true;
      }
      throw e;
    }
    if (linked && amount == null) {
      lastPaymentRefundIncomplete = false;
    }
    return result;
  }

  /**
   * What a linked refund of {@code paid} returns: its card payments; a gift-card-only sale has
   * none, and its refund returns the stored value payment, as it always did.
   */
  private static List<ReversalMovement> refundTargets(OriginalSaleRecord paid) {
    List<ReversalMovement> targets = new ArrayList<>();
    for (CardPaymentRecord payment : paid.getCardPayments()) {
      targets.add(
          new ReversalMovement(
              ReversalStep.CARD,
              payment.getPoiTransactionId(),
              payment.getPoiTransactionTimestamp(),
              payment.getAmount(),
              TenderType.CARD));
    }
    if (targets.isEmpty() && paid.getStoredValuePoiTransactionId() != null) {
      targets.add(
          new ReversalMovement(
              ReversalStep.CARD,
              paid.getStoredValuePoiTransactionId(),
              paid.getStoredValuePoiTransactionTimestamp(),
              null,
              TenderType.STORED_VALUE));
    }
    return targets;
  }

  /**
   * Whether a failed full refund left progress to resume: it returned some of the payment's targets
   * but not all of them, or all of them but not the award.
   */
  private boolean refundIncomplete(List<ReversalMovement> targets, OriginalSaleRecord paid) {
    long refunded =
        targets.stream()
            .filter(target -> guards.refundedInFull(target.getPoiTransactionId()))
            .count();
    if (refunded == 0) {
      return false;
    }
    return refunded < targets.size()
        || (paid.getAwardPoiTransactionId() != null && !guards.awardReversed());
  }

  private RefundResult refundOriginals(
      ReversalFlow<RefundResult> flow,
      BigDecimal amount,
      boolean linked,
      String refundServiceId,
      OriginalSaleRecord paid,
      boolean awardReversed,
      List<ReversalMovement> originals) {
    return reversalManager.refund(
        amount,
        null,
        originals,
        linked && amount == null ? guards.refundedInFull() : List.of(),
        awardReversed ? null : paid.getAwardPoiTransactionId(),
        awardReversed ? null : paid.getAwardPoiTransactionTimestamp(),
        linked ? paid.getMemberId() : null,
        currentSaleTransaction(),
        flow.decider(),
        flow.beforeStepHandler(),
        linked
            ? refund -> {
              guards.markRefunded();
              if (amount == null && refund != null) {
                guards.markRefundedInFull(refund);
              }
            }
            : refund -> {},
        linked ? guards::markAwardReversed : award -> {},
        refundServiceId);
  }

  private void requireRefundable(String operationName) {
    lock.lock();
    try {
      requireOpen(operationName);
      if (moneyMovementInFlight()) {
        throw invalidState(operationName + " is not allowed while money movement is in flight");
      }
    } finally {
      lock.unlock();
    }
  }

  private static void requirePositive(BigDecimal amount) {
    if (amount.signum() <= 0) {
      throw new IllegalArgumentException("refund amount must be positive");
    }
  }

  // ─── Void ───

  @Override
  public ReversalFlow<VoidResult> voidTransaction() {
    operations.track("voidTransaction");
    return new ReversalFlow<VoidResult>(this::executeVoid).session(operations);
  }

  @Override
  public ReversalFlow<VoidResult> voidTransaction(OriginalSaleRecord originalSale) {
    Objects.requireNonNull(originalSale, "originalSale");
    operations.track("voidTransaction");
    return new ReversalFlow<VoidResult>(flow -> executeVoid(flow, originalSale))
        .session(operations);
  }

  private VoidResult executeVoid(ReversalFlow<VoidResult> flow) {
    operations.begin("voidTransaction");
    beginVoid();
    boolean sameSessionVoidStarted = false;
    Set<ReversalMovement.Key> reversedBefore = Set.of();
    OriginalSaleRecord paid = NO_SETTLEMENT;
    try {
      // A failed settlement whose rollback was incomplete left
      // movements standing; voiding that session finishes the unwind.
      boolean resumeRollback = rollbackIncomplete();
      List<ReversalMovement> movements = List.of();
      if (!resumeRollback) {
        requireNotAbandoned("voidTransaction()");
        if (hasCommittedRefundAllocations()) {
          throw invalidState(
              "voidTransaction cannot reverse committed refund "
                  + "allocations; retry settle() with the same refund allocations");
        }
        guards.requireNotRefunded();
        if (lastSettlementIncludesRefunds) {
          throw invalidState(
              "voidTransaction is only supported for a pure sale "
                  + "settlement; this settlement included return lines");
        }
        paid = lastSettlementRecord;
        movements = voidTarget(paid);
        if (movements.isEmpty()) {
          throw invalidState(
              "voidTransaction requires a completed payment in this "
                  + "session; to void a prior sale, use "
                  + "voidTransaction(OriginalSaleRecord)");
        }
      }
      if (resumeRollback) {
        drainStandingMovements();
      } else {
        reversedBefore = Set.copyOf(guards.reversedMovements());
        sameSessionVoidStarted = true;
      }
      // the manager filters against the reversed-movement set (and
      // records progress into it), so a retry resumes at the
      // movements still standing while the default policy still sees
      // the whole target
      // the live basket's tuple is the void's own sale identity; the sale being voided is
      // referenced through ReversalData's OriginalPOITransaction, not through this ID
      VoidResult result =
          reversalManager.voidMovements(
              movements,
              paid.getMemberId(),
              currentSaleTransaction(),
              flow.decider(),
              flow.beforeStepHandler(),
              guards.reversedMovements(),
              reversed -> lastPaymentVoidReversed = merged(lastPaymentVoidReversed, reversed));
      if (!resumeRollback) {
        guards.completeVoid();
        lastPaymentVoidIncomplete = false;
        lastPaymentVoidReversed = List.of();
      }
      return result;
    } catch (ReversalManager.Abandoned e) {
      throw abandonLastPayment(RecoveryOperation.VOID, e.failure(), paid, lastPaymentVoidReversed);
    } catch (RuntimeException e) {
      if (sameSessionVoidStarted && !guards.reversedMovements().equals(reversedBefore)) {
        lastPaymentVoidIncomplete = true;
      }
      throw e;
    } finally {
      endVoid();
    }
  }

  /** {@code earlier} followed by {@code later}, each movement once. */
  private static List<ReversedMovement> merged(
      List<ReversedMovement> earlier, List<ReversedMovement> later) {
    List<ReversedMovement> merged = new ArrayList<>(earlier);
    for (ReversedMovement movement : later) {
      if (!merged.contains(movement)) {
        merged.add(movement);
      }
    }
    return List.copyOf(merged);
  }

  private static List<ReversedMovement> merged(
      List<ReversedMovement> earlier, ReversedMovement movement) {
    return merged(earlier, List.of(movement));
  }

  /** Refuses a parameterless reversal of a payment the register took over. */
  private void requireNotAbandoned(String operationName) {
    if (lastPaymentAbandoned) {
      throw invalidState(
          "a half-done reversal of the most recent payment was abandoned to the register, so "
              + operationName
              + " cannot reverse it again from this session; finish it from the "
              + "AbandonedRecovery record with voidTransaction(OriginalSaleRecord), or settle() "
              + "with return lines and RefundAllocation.card(amount, poiTransactionId, timestamp)");
    }
  }

  /**
   * Hands a void or refund of the most recent payment the register abandoned over to it: the record
   * lists every attempt's reversed movements and what still stands, and the session drops that
   * progress, lifts its guards and stops treating the payment as its own to reverse.
   */
  private SessionException abandonLastPayment(
      RecoveryOperation operation,
      SessionException failure,
      OriginalSaleRecord paid,
      List<ReversedMovement> earlier) {
    SessionError error = failure.getError();
    AbandonedRecovery record =
        AbandonedRecovery.builder()
            .operation(operation)
            .abandonedAt(Instant.now())
            .error(error)
            .originalSale(paid == NO_SETTLEMENT ? null : paid)
            .reversedMovements(merged(earlier, error.getReversedMovements()))
            .standingMovements(error.getStandingMovements())
            .build();
    if (paid != NO_SETTLEMENT) {
      lock.lock();
      try {
        forgetLastPayment();
      } finally {
        lock.unlock();
      }
    }
    return handOver(record);
  }

  /** What full refunds of the most recent payment returned: its card payments, then the award. */
  private List<ReversedMovement> refundReversals() {
    List<ReversedMovement> reversed = new ArrayList<>(guards.refundedInFull());
    if (guards.awardReversal() != null) {
      reversed.add(guards.awardReversal());
    }
    return List.copyOf(reversed);
  }

  /**
   * Refuses a void naming a movement this session handed to the register as already reversed: the
   * SDK no longer holds the progress that would skip it, so it would be reversed a second time.
   */
  private void requireNotHandedOver(List<ReversalMovement> movements) {
    for (ReversalMovement movement : movements) {
      if (handedOverReversals.contains(movement.key())) {
        throw invalidState(
            "the original sale record names "
                + movement.getStep()
                + " "
                + movement.getPoiTransactionId()
                + ", which was already reversed or refunded before its recovery was abandoned "
                + "to the register; void only the AbandonedRecovery record's standing movements");
      }
    }
  }

  /** The most recent payment's reversal belongs to the register now; caller holds the lock. */
  private void forgetLastPayment() {
    lastPaymentVoidIncomplete = false;
    lastPaymentRefundIncomplete = false;
    lastPaymentVoidReversed = List.of();
    guards.reset();
    lastSettlementRecord = NO_SETTLEMENT;
    lastSettlementIncludesRefunds = false;
    lastPaymentAbandoned = true;
  }

  /** The failure that hands {@code record} to the register; remembers what it reversed. */
  private SessionException handOver(AbandonedRecovery record) {
    remember(record);
    return new SessionException(
        new SessionError(
            SessionErrorCode.ABANDONED,
            "the " + describe(record.getOperation()) + " was abandoned to the register",
            null,
            null,
            record.getReversedMovements(),
            record.getStandingMovements()),
        record);
  }

  private void remember(AbandonedRecovery record) {
    for (ReversedMovement reversed : record.getReversedMovements()) {
      handedOverReversals.add(
          ReversalMovement.key(reversed.getStep(), reversed.getPoiTransactionId()));
    }
  }

  private static String describe(RecoveryOperation operation) {
    switch (operation) {
      case SETTLEMENT_ROLLBACK:
        return "failed settlement's rollback";
      case SETTLEMENT_REFUNDS:
        return "failed settlement's refund allocations";
      case VOID:
        return "void of the most recent payment";
      case PRIOR_SALE_VOID:
        return "prior-sale void";
      case REFUND:
        return "refund";
      default:
        throw new AssertionError("unknown recovery operation " + operation);
    }
  }

  private VoidResult executeVoid(ReversalFlow<VoidResult> flow, OriginalSaleRecord originalSale) {
    operations.begin("voidTransaction");
    if (!originalSale.hasMovement()) {
      throw invalidState(
          "voidTransaction(OriginalSaleRecord) requires at least "
              + "one original transaction reference");
    }
    beginVoid();
    try {
      if (lastSettlementRecord.sharesMovementWith(originalSale)) {
        throw invalidState(
            "the original sale record references the most recent "
                + "settlement in this session; use parameterless voidTransaction() "
                + "so its refund and void guards remain consistent");
      }
      List<ReversalMovement> movements = voidTarget(originalSale);
      requireNotHandedOver(movements);
      Set<ReversalMovement.Key> reversedMovements = priorSaleVoidProgress(originalSale);
      VoidResult result;
      try {
        result =
            reversalManager.voidMovements(
                movements,
                originalSale.getMemberId(),
                currentSaleTransaction(),
                flow.decider(),
                flow.beforeStepHandler(),
                reversedMovements,
                reversed -> priorSaleVoidReversed = merged(priorSaleVoidReversed, reversed));
      } catch (ReversalManager.Abandoned e) {
        List<ReversedMovement> earlier = priorSaleVoidReversed;
        clearPriorSaleVoidProgress(originalSale);
        SessionError error = e.failure().getError();
        throw handOver(
            AbandonedRecovery.builder()
                .operation(RecoveryOperation.PRIOR_SALE_VOID)
                .abandonedAt(Instant.now())
                .error(error)
                .originalSale(originalSale)
                .reversedMovements(merged(earlier, error.getReversedMovements()))
                .standingMovements(error.getStandingMovements())
                .build());
      }
      clearPriorSaleVoidProgress(originalSale);
      return result;
    } finally {
      endVoid();
    }
  }

  private void beginVoid() {
    lock.lock();
    try {
      requireOpen("voidTransaction");
      if (moneyMovementInFlight()) {
        throw invalidState("voidTransaction is not allowed while money movement " + "is in flight");
      }
      phase = SessionPhase.VOIDING;
    } finally {
      lock.unlock();
    }
  }

  private void endVoid() {
    lock.lock();
    try {
      phase = SessionPhase.OPEN;
    } finally {
      lock.unlock();
    }
  }

  private static List<ReversalMovement> voidTarget(OriginalSaleRecord originalSale) {
    return ReversalMovement.ofSale(
        originalSale.getStoredValueLoads(),
        cardRefs(originalSale),
        PoiRef.ofNullable(
            originalSale.getStoredValuePoiTransactionId(),
            originalSale.getStoredValuePoiTransactionTimestamp()),
        PoiRef.ofNullable(
            originalSale.getRedemptionPoiTransactionId(),
            originalSale.getRedemptionPoiTransactionTimestamp()),
        PoiRef.ofNullable(
            originalSale.getRebatePoiTransactionId(),
            originalSale.getRebatePoiTransactionTimestamp()),
        PoiRef.ofNullable(
            originalSale.getAwardPoiTransactionId(),
            originalSale.getAwardPoiTransactionTimestamp()));
  }

  /** The sale's card payments as POI references, in the order they were made. */
  private static List<PoiRef> cardRefs(OriginalSaleRecord originalSale) {
    List<PoiRef> cards = new ArrayList<>();
    for (CardPaymentRecord payment : originalSale.getCardPayments()) {
      cards.add(
          PoiRef.ofNullable(
              payment.getPoiTransactionId(),
              payment.getPoiTransactionTimestamp(),
              payment.getAmount()));
    }
    return cards;
  }

  private Set<ReversalMovement.Key> priorSaleVoidProgress(OriginalSaleRecord originalSale) {
    lock.lock();
    try {
      if (priorSaleVoidTarget == null) {
        priorSaleVoidTarget = originalSale;
        return priorSaleVoidReversedMovements;
      }
      if (Objects.equals(priorSaleVoidTarget, originalSale)) {
        return priorSaleVoidReversedMovements;
      }
      if (!priorSaleVoidReversedMovements.isEmpty()) {
        throw invalidState(
            "a void of another prior sale is partially complete; "
                + "retry voidTransaction(OriginalSaleRecord) with the same "
                + "original sale record before voiding another sale");
      }
      priorSaleVoidTarget = originalSale;
      priorSaleVoidReversedMovements = ConcurrentHashMap.newKeySet();
      priorSaleVoidReversed = List.of();
      return priorSaleVoidReversedMovements;
    } finally {
      lock.unlock();
    }
  }

  private void clearPriorSaleVoidProgress(OriginalSaleRecord originalSale) {
    lock.lock();
    try {
      if (Objects.equals(priorSaleVoidTarget, originalSale)) {
        priorSaleVoidTarget = null;
        priorSaleVoidReversedMovements = ConcurrentHashMap.newKeySet();
        priorSaleVoidReversed = List.of();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Re-runs each standing reversal in the unwind's own order, dropping movements as they succeed so
   * a failed attempt can be retried from the first movement still standing.
   */
  private void drainStandingMovements() {
    List<PaymentOrchestrator.StandingRollback> remaining;
    lock.lock();
    try {
      // take ownership atomically: concurrent drains (abort() vs a
      // retried settle() vs a second abort()) must not reverse the same
      // movement twice, and only ONE drain may be reversing at a time
      // — a concurrent caller fails fast instead of concluding from
      // the empty list that the rollback completed
      if (drainInFlight) {
        throw invalidState(
            "another recovery attempt is already reversing the "
                + "standing movements; retry once it settles");
      }
      remaining = new ArrayList<>(standingMovements);
      if (remaining.isEmpty()) {
        return;
      }
      standingMovements = List.of();
      drainInFlight = true;
    } finally {
      lock.unlock();
    }
    List<ReversedMovement> reversed = new ArrayList<>();
    try {
      for (Iterator<PaymentOrchestrator.StandingRollback> it = remaining.iterator();
          it.hasNext(); ) {
        ReversedMovement movement;
        try {
          movement = it.next().reverse();
        } catch (SessionException e) {
          // what this drain reversed, and what still stands, the failed movement first
          throw new SessionException(
              Wire.withProgress(
                  e.getError(), reversed, PaymentOrchestrator.standingMovements(remaining)));
        }
        if (movement != null) {
          reversed.add(movement);
          rollbackReversed = merged(rollbackReversed, List.of(movement));
        }
        it.remove();
      }
    } finally {
      // publish the outcome under the same lock the claim used: the
      // remainder (if a reversal failed) and the end of the drain
      lock.lock();
      try {
        if (!remaining.isEmpty()) {
          standingMovements = List.copyOf(remaining);
        }
        drainInFlight = false;
      } finally {
        lock.unlock();
      }
    }
  }

  /**
   * The previous payment's unwind left movements standing — or a drain has claimed them and is
   * still reversing on the wire, which every guard must treat the same way: the rollback is not
   * complete.
   */
  private boolean rollbackIncomplete() {
    return !standingMovements.isEmpty() || drainInFlight;
  }

  // ─── Display ───

  @Override
  public SessionResult<Void> updateDisplay(Basket basket) {
    Objects.requireNonNull(basket, "basket");
    return this.<Void>operation(
        "updateDisplay",
        () -> {
          requireOpen("updateDisplay");
          display.show(basket);
          return null;
        });
  }

  /** Shows a basket snapshot; callers decide whether failures are fatal. */
  private void showBasket(Basket basket) {
    display.show(basket);
  }

  @Override
  public SessionResult<Void> updateDisplay(DisplayPayload payload) {
    Objects.requireNonNull(payload, "payload");
    return this.<Void>operation(
        "updateDisplay",
        () -> {
          requireOpen("updateDisplay");
          display.send(payload);
          return null;
        });
  }

  // ─── Abort ───

  @Override
  public SessionResult<Void> abort() {
    return this.<Void>operation(
            "abort",
            () -> {
              lock.lock();
              try {
                // The flag and in-flight check share this critical section,
                // so the reset a starting settlement performs cannot
                // eat a live abort. Outside settlement the flag stays clear: a
                // stale abort must not kill the next payment at its first
                // checkAbort, and prompts are aborted via the wire request
                // below.
                if (phase == SessionPhase.SETTLING) {
                  abortRequested = true;
                }
              } finally {
                lock.unlock();
              }
              // the session lifecycle signals are never the abort's target —
              // Like a void, an in-flight end() always settles.
              exchange.abortInFlight();
              return null;
            })
        .unordered();
  }

  // ─── Session lifecycle ───

  /**
   * The lazy operation behind {@link TerminalShopperSession.Builder#start()}: announces this
   * session to the terminal and yields it once the terminal acknowledged, so an unstarted session
   * never escapes.
   */
  SessionResult<TerminalShopperSession> start() {
    // the terminal has acknowledged Start by the time onSuccess
    // runs; a handler that throws would strand that session-scoped
    // context with no session object to end it, so it is released.
    // Built through the session's operations so an asynchronous
    // start runs on (and its handlers deliver like) every other
    // operation of the session it creates.
    return this.<TerminalShopperSession>operation("start", this::started)
        .releasing(TerminalShopperSession::close);
  }

  private TerminalShopperSession started() {
    exchange.sendSessionSignal(SessionSignalCodec.start(getSessionId()));
    // the terminal has acknowledged: widgets bind now, on this lane, and
    // observers hear started before this result completes
    announceStarted();
    // a pre-seeded member pending resolution is looked up only now that
    // the bracket exists; queued behind this start on the operation lane
    memberState.resolveSeed();
    return this;
  }

  @Override
  public SessionResult<Void> end() {
    return endSession(false, null);
  }

  @Override
  public SessionResult<List<AbandonedRecovery>> abandonRecovery() {
    return operation(
        "abandonRecovery",
        () -> {
          lock.lock();
          try {
            requireOpen("abandonRecovery()");
            if (moneyMovementInFlight() || drainInFlight) {
              throw invalidState(
                  "abandonRecovery() is not allowed while money movement is in flight");
            }
            return takeOverRecovery();
          } finally {
            lock.unlock();
          }
        });
  }

  /**
   * Every half-done money operation the session still holds, as records for the register, in the
   * order the guards report them; the session drops each one's progress. Caller holds the lock.
   */
  private List<AbandonedRecovery> takeOverRecovery() {
    Instant now = Instant.now();
    List<AbandonedRecovery> records = new ArrayList<>();
    if (!standingMovements.isEmpty()) {
      records.add(
          AbandonedRecovery.builder()
              .operation(RecoveryOperation.SETTLEMENT_ROLLBACK)
              .abandonedAt(now)
              .reversedMovements(rollbackReversed)
              .standingMovements(PaymentOrchestrator.standingMovements(standingMovements))
              .build());
      standingMovements = List.of();
      rollbackReversed = List.of();
    }
    if (hasCommittedRefundAllocations()) {
      List<RefundAllocation> pending = pendingRefundAllocations;
      int committed = committedRefundAllocations.size();
      records.add(
          AbandonedRecovery.builder()
              .operation(RecoveryOperation.SETTLEMENT_REFUNDS)
              .abandonedAt(now)
              .committedRefunds(committedRefundMovements)
              .remainingRefunds(
                  pending.size() > committed
                      ? pending.subList(committed, pending.size())
                      : List.of())
              .build());
      clearCommittedRefundAllocations();
    }
    OriginalSaleRecord paid = lastSettlementRecord;
    boolean lastPaymentHeld = lastPaymentVoidIncomplete || lastPaymentRefundIncomplete;
    if (lastPaymentVoidIncomplete) {
      records.add(
          AbandonedRecovery.builder()
              .operation(RecoveryOperation.VOID)
              .abandonedAt(now)
              .originalSale(paid)
              .reversedMovements(lastPaymentVoidReversed)
              .standingMovements(standing(voidTarget(paid), guards.reversedMovements()))
              .build());
    }
    if (lastPaymentRefundIncomplete) {
      // newest first, the order a full refund sends them in
      List<ReversalMovement> targets = refundTargets(paid);
      List<ReversalMovement> standing = new ArrayList<>();
      for (int i = targets.size() - 1; i >= 0; i--) {
        if (!guards.refundedInFull(targets.get(i).getPoiTransactionId())) {
          standing.add(targets.get(i));
        }
      }
      if (paid.getAwardPoiTransactionId() != null && !guards.awardReversed()) {
        standing.add(
            new ReversalMovement(
                ReversalStep.AWARD,
                paid.getAwardPoiTransactionId(),
                paid.getAwardPoiTransactionTimestamp()));
      }
      records.add(
          AbandonedRecovery.builder()
              .operation(RecoveryOperation.REFUND)
              .abandonedAt(now)
              .originalSale(paid)
              .reversedMovements(refundReversals())
              .standingMovements(standing(standing, Set.of()))
              .build());
    }
    if (lastPaymentHeld) {
      forgetLastPayment();
    }
    if (priorSaleVoidTarget != null && !priorSaleVoidReversedMovements.isEmpty()) {
      records.add(
          AbandonedRecovery.builder()
              .operation(RecoveryOperation.PRIOR_SALE_VOID)
              .abandonedAt(now)
              .originalSale(priorSaleVoidTarget)
              .reversedMovements(priorSaleVoidReversed)
              .standingMovements(
                  standing(voidTarget(priorSaleVoidTarget), priorSaleVoidReversedMovements))
              .build());
      priorSaleVoidTarget = null;
      priorSaleVoidReversedMovements = ConcurrentHashMap.newKeySet();
      priorSaleVoidReversed = List.of();
    }
    records.forEach(this::remember);
    return List.copyOf(records);
  }

  /** {@code movements} not yet in {@code reversed}, as the register sees what still stands. */
  private static List<StandingMovement> standing(
      List<ReversalMovement> movements, Set<ReversalMovement.Key> reversed) {
    List<StandingMovement> standing = new ArrayList<>();
    for (ReversalMovement movement : movements) {
      if (!reversed.contains(movement.key())) {
        standing.add(movement.standing());
      }
    }
    return standing;
  }

  @Override
  public SessionResult<Void> forceEnd(String reason) {
    Objects.requireNonNull(reason, "reason");
    String normalizedReason = reason.strip();
    if (normalizedReason.isEmpty()) {
      throw new IllegalArgumentException("reason must not be blank");
    }
    return endSession(true, normalizedReason);
  }

  @Override
  boolean ended() {
    return phase == SessionPhase.ENDED;
  }

  // ─── Transaction Status ───

  @Override
  public SessionResult<TransactionStatusResult> getTransactionStatus(String originalServiceId) {
    return getTransactionStatus(originalServiceId, TransactionStatusOptions.defaults());
  }

  @Override
  public SessionResult<TransactionStatusResult> getTransactionStatus(
      String originalServiceId, TransactionStatusOptions options) {
    Objects.requireNonNull(originalServiceId, "originalServiceId");
    Objects.requireNonNull(options, "options");
    return operation(
        "getTransactionStatus",
        () -> {
          requireOpen("getTransactionStatus");
          TransactionStatusRequest.Builder statusRequest =
              TransactionStatusRequest.builder()
                  .messageReference(
                      MessageReference.builder()
                          .messageCategory(options.getOriginalCategory())
                          .serviceID(originalServiceId)
                          .saleID(
                              options.getOriginalSaleId() != null
                                  ? options.getOriginalSaleId()
                                  : factory.getSaleId())
                          .build());
          if (options.isReceiptReprint()) {
            statusRequest
                .receiptReprintFlag(true)
                .documentQualifier(
                    options.getDocumentQualifiers().toArray(new DocumentQualifierEnum[0]));
          }
          SaleToPOIRequest request =
              SaleToPOIRequest.builder()
                  .messageHeader(
                      factory.header(
                          MessageClassType.SERVICE, MessageCategoryType.TRANSACTION_STATUS))
                  .transactionStatusRequest(statusRequest.build())
                  .build();
          SaleToPOIResponse response =
              exchange.sendExpectingBody(MessageCategoryType.TRANSACTION_STATUS, request);
          TransactionStatusResponse body = response.getTransactionStatusResponse();
          if (body == null) {
            throw Wire.missing("TransactionStatusResponse");
          }
          if (body.getResponse() != null
              && body.getResponse().getResult() == ResultType.FAILURE
              && body.getResponse().getErrorCondition() == ErrorConditionType.NOT_FOUND) {
            return TransactionStatusResult.notFound();
          }
          exchange.requireSuccess(MessageCategoryType.TRANSACTION_STATUS, body.getResponse());
          return toTransactionStatusResult(body);
        });
  }

  private static TransactionStatusResult toTransactionStatusResult(TransactionStatusResponse body) {
    RepeatedResponseMessageBody repeated =
        body.getRepeatedMessageResponse() == null
            ? null
            : body.getRepeatedMessageResponse().getRepeatedResponseMessageBody();
    if (repeated == null) {
      return TransactionStatusResult.notFound();
    }
    String category = null;
    if (body.getRepeatedMessageResponse().getMessageHeader() != null
        && body.getRepeatedMessageResponse().getMessageHeader().getMessageCategory() != null) {
      category =
          body.getRepeatedMessageResponse().getMessageHeader().getMessageCategory().toValue();
    }
    return TransactionStatusResult.found(
        category,
        repeated.getPaymentResponse(),
        repeated.getLoyaltyResponse(),
        repeated.getStoredValueResponse(),
        repeated.getReversalResponse());
  }

  // ─── Input update ───

  @Override
  public SessionResult<Void> updateInputDisplay(DisplayPayload payload) {
    Objects.requireNonNull(payload, "payload");
    // unordered, like abort(): both exist to overlap the in-flight
    // operation occupying the operation thread — queued behind it,
    // this would wait on the very prompt it amends, and an abort on
    // the very operation it cancels
    return this.<Void>operation(
            "updateInputDisplay",
            () -> {
              NexoExchange.InFlight inFlight = exchange.currentInFlight();
              if (inFlight == null || inFlight.getCategory() != MessageCategoryType.INPUT) {
                throw invalidState(
                    "updateInputDisplay requires an input request awaiting a response");
              }
              String base64;
              try {
                base64 = DisplayPayloadHelper.toBase64(payload);
              } catch (JAXBException e) {
                throw new SessionException(
                    new SessionError(
                        SessionErrorCode.UNKNOWN,
                        "failed to serialize input update payload",
                        null,
                        e));
              }
              SaleToPOIRequest request =
                  SaleToPOIRequest.builder()
                      .messageHeader(
                          factory.header(MessageClassType.DEVICE, MessageCategoryType.INPUT_UPDATE))
                      .inputUpdate(
                          InputUpdate.builder()
                              .messageReference(
                                  MessageReference.builder()
                                      .messageCategory(MessageCategoryType.INPUT)
                                      .serviceID(inFlight.getServiceId())
                                      .saleID(factory.getSaleId())
                                      .build())
                              .outputContent(
                                  OutputContent.builder()
                                      .outputFormat(OutputFormatEnum.XHTML)
                                      .outputXHTML(base64)
                                      .build())
                              .build())
                      .build();
              try {
                // must go to the device processing the input, not through routing
                inFlight.getClient().request(factory.envelope(request));
              } catch (BiltNexoClientException e) {
                throw new SessionException(
                    new SessionError(
                        SessionErrorCode.NETWORK,
                        "input update failed: " + e.getMessage(),
                        null,
                        e));
              }
              return null;
            })
        .unordered();
  }

  // ─── Terminal (device & admin operations) ───

  @Override
  public Terminal terminal() {
    Terminal current = terminal;
    if (current != null) {
      return current;
    }
    lock.lock();
    try {
      if (terminal == null) {
        terminal =
            Terminal.builder()
                .client(client)
                .saleId(factory.getSaleId())
                .poiId(factory.getPoiId())
                .storeLocation(getStoreLocation())
                .callbackExecutor(operations.callback())
                .serviceIdProvider(serviceIdProvider)
                .serviceIdListener(serviceIdListener)
                .build();
      }
      return terminal;
    } finally {
      lock.unlock();
    }
  }

  // ─── Escape hatch ───

  @Override
  public TerminalClient getClient() {
    return client;
  }

  // ─── Internals ───

  private SessionResult<Void> endSession(boolean forced, String reason) {
    String operationName = forced ? "forceEnd" : "end";
    return operation(
        operationName,
        () -> {
          String abandonedRecovery = null;
          lock.lock();
          try {
            if (phase == SessionPhase.ENDING || phase == SessionPhase.ENDED) {
              throw invalidState("the session has already ended; create a new session");
            }
            if (moneyMovementInFlight()) {
              throw invalidState(
                  operationName + "() is not allowed while money movement " + "is in flight");
            }
            if (forced) {
              if (drainInFlight) {
                throw invalidState(
                    "forceEnd() is not allowed while settlement " + "recovery is moving money");
              }
              abandonedRecovery = unresolvedRecoverySummary();
            } else {
              requireRecoveryCompleteForEnd();
            }
            phase = SessionPhase.ENDING;
          } finally {
            lock.unlock();
          }

          if (!forced) {
            try {
              exchange.sendSessionSignal(SessionSignalCodec.end(getSessionId()));
            } catch (RuntimeException e) {
              lock.lock();
              try {
                phase = SessionPhase.OPEN;
              } finally {
                lock.unlock();
              }
              throw e;
            }
            sealSession(false);
            return null;
          }

          try {
            LOGGER.warning(
                "forceEnd() is abandoning session "
                    + getSessionId()
                    + " (reason: "
                    + reason
                    + "); unresolved recovery: "
                    + abandonedRecovery);
            exchange.sendSessionSignal(SessionSignalCodec.end(getSessionId()));
          } finally {
            // This is the escape hatch: local teardown is final even if
            // the terminal cannot acknowledge its own cleanup.
            sealSession(true);
          }
          return null;
        });
  }

  private static final String TAKE_OVER = ", or hand it to the register with abandonRecovery()";

  private void requireRecoveryCompleteForEnd() {
    if (rollbackIncomplete()) {
      throw invalidState(
          "a failed payment's rollback is incomplete; "
              + "finish the unwind with voidTransaction() before ending "
              + "the session"
              + TAKE_OVER);
    }
    if (lastPaymentVoidIncomplete) {
      throw invalidState(
          "a void of the most recent payment is partially "
              + "complete; retry voidTransaction() before ending the session"
              + TAKE_OVER);
    }
    if (lastPaymentRefundIncomplete) {
      throw invalidState(
          "a refund of the most recent payment's card payments is partially "
              + "complete; retry refund() before ending the session"
              + TAKE_OVER);
    }
    if (!priorSaleVoidReversedMovements.isEmpty()) {
      throw invalidState(
          "a prior-sale void is partially complete; retry "
              + "voidTransaction(OriginalSaleRecord) with the same original "
              + "sale record before ending the session"
              + TAKE_OVER);
    }
    if (hasCommittedRefundAllocations()) {
      throw invalidState(
          "refund allocations from a failed settlement are "
              + "committed; retry settle() with the same refund allocations "
              + "before ending the session"
              + TAKE_OVER);
    }
  }

  private String unresolvedRecoverySummary() {
    List<String> unresolved = new ArrayList<>();
    if (!standingMovements.isEmpty()) {
      unresolved.add(standingMovements.size() + " standing rollback movement(s)");
    }
    if (lastPaymentVoidIncomplete) {
      unresolved.add(guards.reversedMovements().size() + " reversed same-session void movement(s)");
    }
    if (lastPaymentRefundIncomplete) {
      unresolved.add("a partially complete refund of the most recent payment");
    }
    if (!priorSaleVoidReversedMovements.isEmpty()) {
      unresolved.add(
          priorSaleVoidReversedMovements.size() + " reversed prior-sale void movement(s)");
    }
    if (hasCommittedRefundAllocations()) {
      unresolved.add(committedRefundAllocations.size() + " committed refund allocation(s)");
    }
    return unresolved.isEmpty() ? "none" : String.join(", ", unresolved);
  }

  private void sealSession(boolean abandonRecovery) {
    lock.lock();
    try {
      if (abandonRecovery) {
        standingMovements = List.of();
        committedRefundAllocations = List.of();
        committedRefundMovements = List.of();
        lastPaymentVoidIncomplete = false;
        lastPaymentRefundIncomplete = false;
        guards.reset();
        priorSaleVoidTarget = null;
        priorSaleVoidReversedMovements = ConcurrentHashMap.newKeySet();
      }
      phase = SessionPhase.ENDED;
    } finally {
      lock.unlock();
    }
    announceEnded();
    // no further operations may run; asynchronous submissions after
    // this fail into their handlers instead of queueing forever
    operations.shutdown();
  }
}
