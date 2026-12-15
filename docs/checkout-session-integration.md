---
---

# TerminalShopperSession — Integration Guide

`TerminalShopperSession` is a higher-level abstraction on top of [`BiltNexoTerminalClient`](./integration.md). It provides a terminal-side session bracket for loyalty-enabled operations — member identification, cart management, terminal display, settlement orchestration (refund allocations, rebate redemption, point redemption, stored value, card charge), reward award, refunds, and voids.

You keep working with one object for the whole transaction instead of hand-assembling nexo messages. The raw nexo client is still available via `session.getClient()` as an escape hatch.

`TerminalShopperSession` extends `ShopperSession`. The basket, member, context, and widget API that both session types share, and the `RetailMedia` widget, are covered in the [ShopperSession Integration Guide](./shopper-session-integration.md).

* TOC
{:toc}

---

## Before you begin

Make sure you have:

1. Ordered a terminal and boarded it to a store.
2. Read and understood the [Integration Guide](./integration.md).
3. Created a `BiltNexoTerminalClient` for your terminal.

---

## Mental model

A few principles explain most of the behavior:

- **A session is bracketed on the terminal, not bound to one transaction.** The builder's `start()` announces the session to the terminal and only hands out the `TerminalShopperSession` once the terminal acknowledged — an unstarted session never exists. The register may run multiple settlements, refunds, voids, stored-value operations, and prompts sequentially inside that bracket. `end()` tells the terminal to discard the session-scoped data and seals the session; it cannot be restarted.
- **The session owns the basket.** Items, tax, and totals live in one place, and `Basket` is the single source of truth. Every mutation returns the updated basket.
- **nexo underneath.** Every session operation maps to a standard nexo 3.0 message, but the SDK hides much more than message serialization: it manages the complexity of communicating with the terminal, and it orchestrates settlement when the transaction has returns, exchanges, or multiple tenders — sequencing refund allocations, rebates, point redemption, stored value, card, loyalty award, and reversal — so the register doesn't have to coordinate the wire calls itself.
- **Terminal operations are lazy.** Methods returning a `SessionResult` or `SettlementFlow` send nothing until you call `.execute()` (asynchronous, handlers deliver the outcome), `.executeSync()`, `.get()`, or `.getOrNull()` (blocking). Register handlers first, then execute — a chain without a terminal method never reaches the terminal. See [lazy execution](#lazy-execution).
- **Cart-building is local + auto-display.** The basket surface lives on `session.basket()`: `addItem` / `removeItem` / `updateItemQuantity` update the local basket and return the updated `Basket` immediately — pure local compute, safe to call from a UI thread. With `autoDisplay=true` (the default) each mutation also enqueues an **asynchronous, conflated** `DisplayRequest` push: pushes run on the session's operation lane (ordered against settlement — a `settle()` executed after ring-up queues behind the pending push and waits at most one roundtrip), and a fast ring-up conflates to the newest snapshot, so the customer display skips straight to the current state instead of replaying every tap. Automatic display failures — cart pushes and the final settlement display refresh — are best-effort: logged, never interrupting the checkout, and reported through the builder's `onBackgroundError` handler when one is registered. The terminal may independently evaluate offers while items are scanned, but those offers are **only committed during `settle()`**.
- **`settle()` supports separate and net movement,** with explicit callbacks for committed refund/charge movements and blocking callbacks after each loyalty/stored-value charge step so the register can update its own model and recompute tax, then return the total that feeds the next step. `SettlementType.REFUND_THEN_CHARGE` is the backward-compatible default. `SettlementType.NET` sends only the signed basket difference: a charge, a refund, or no monetary movement. Loyalty runs only for identified members and can be disabled; stored value runs only when a gift card is registered; card runs whenever a positive balance remains.
- **Errors and aborts roll back cleanly.** If a charge-side step fails or `abort()` is called mid-sequence, everything already committed by that charge sequence (rebates, points, stored value) is reversed in the opposite order — basket intact, `settle()` retryable. Refund allocation failures are not recovered in-run; committed refund allocation movements stand, and the register retries `settle()` with the same committed allocation prefix. An abort is a register maneuver, not an abandonment; `end()` closes a recovered session, while `forceEnd(reason)` is the explicit last resort when recovery cannot be completed.

### ServiceIDs for crash recovery

Every Nexo request carries a `ServiceID`, which [Transaction Status](./verify-transaction-status.md) uses to look the request up after a crash. By default the SDK mints random 10-character alphanumeric ids. To know them yourself, set either or both on the builder (`Terminal.builder()` takes the same two):

```java
TerminalShopperSession.builder()
    // ...
    .serviceIdProvider(() -> laneIds.next())                       // 1-10 alphanumeric characters
    .serviceIdListener((serviceId, category) -> journal.append(serviceId, category))
```

- `serviceIdProvider` mints the id of every request the session sends: settlement legs and their retries, reversal legs, Transaction Status polls, aborts, displays, input and session signals. It only mints; it does not track what the id is used for.
- `serviceIdListener` is told each id and its message category after it is minted and before the request is sent.
- An id that is not 1-10 alphanumeric characters, or a provider or listener that throws, fails the call with `INVALID_STATE`, and the request is not sent.
- Both can be called from threads other than the operation thread (abort, input updates, `terminal()` operations), so they must be thread-safe.

The money-moving steps also hand you their id before they are sent, which is usually all a register has to persist:

- settlement: `beforeStep` sees `ctx.getServiceId()`, the id the step is then sent with. A retry calls `beforeStep` again with a new id. Committed movements report it as `SettlementMovement.getServiceId()` (`null` for external tenders the SDK did not send), and failures as `SettlementFailure.getServiceId()`;
- refund and void: `ReversalFlow.beforeStep` (see [Refund and void](#refund-and-void)).

Transaction Status looks the original up by `ServiceID` and `SaleID`, so store the session's `saleId` with each id. `getTransactionStatus(serviceId)` references this session's `SaleID`; from a session with another one, name the original's:

```java
session.getTransactionStatus(
        serviceId, TransactionStatusOptions.builder().originalSaleId("POS-LANE-3").build())
    .executeSync();
```

### Built-in loyalty handling

Loyalty is where a checkout gets complicated: identifying the member, looking up their offers and point balance, deciding what applies, committing rebates and redemptions, interleaving all of that with the actual payment, awarding points at the end, and unwinding everything correctly if anything fails. Most of that complexity is handled for you — it happens seamlessly as part of the normal session and `settle()` flow. Concretely:

- **You don't have to identify a member.** The register never needs to call `identifyMember()` unless it specifically wants the member ID for its own purposes. The customer can identify themselves at the terminal, and loyalty still works end to end.
- **No loyalty service to call, no orchestration to write.** You don't reach out to a separate loyalty service or sequence loyalty calls against the card charge yourself. The session drives rebate → redemption → stored value/card charge → award (and the matching reversals) internally.
- **You only handle cart updates when an applied offer forces one** — for example, recomputing tax on the discounted subtotal inside `onRebatesRedeemed`. If a jurisdiction doesn't require that, you can skip the callback entirely and take the defaults.
- **The rest just happens.** Offer evaluation, point redemption, award, and Store-and-Forward when loyalty is briefly unreachable all occur in the background without register involvement.

---

## The end-to-end flow

```mermaid
sequenceDiagram
    participant R as Register
    participant S as TerminalShopperSession
    participant T as Terminal (POI)

    R->>S: builder().start()…get()
    S->>T: Admin(SessionStart)
    Note right of T: session announced
    S-->>R: started session

    R->>S: addItem(item)
    Note over S: upsert into basket
    S->>T: DisplayRequest
    Note right of T: (auto-display)
    S-->>R: updated Basket
    Note over R,T: … repeat per scan / tax change …

    R->>S: settle()…execute()
    S->>T: LoyaltyRequest(Rebate)
    Note right of T: offers committed
    S-->>R: onRebatesRedeemed
    R->>S: updated total
    S->>T: LoyaltyRequest(Redemption)
    Note right of T: points redeemed
    S-->>R: onPointsRedeemed
    R->>S: updated total
    S->>T: PaymentRequest<br/>(StoredValue instrument, if a card was registered)
    Note right of T: gift card charged
    S-->>R: onGiftCardPayment
    R->>S: updated total

    S->>T: PaymentRequest
    Note right of T: card approved
    S->>T: StoredValueRequest
    Note right of T: purchased cards activated/loaded
    S->>T: LoyaltyRequest(Award)
    Note right of T: points earned (SAF)
    S->>T: DisplayRequest (receipt)
    S-->>R: onSuccess(result)

    R->>S: end()…execute()
    S->>T: Admin(SessionEnd)
    Note right of T: session data discarded
```

The terminal forwards loyalty requests to POS Loyalty for offer evaluation, redemption, and award; when loyalty is briefly unreachable the award is stored and forwarded by the terminal.

---

## The settlement sequence explained

`settle()` returns a `SettlementFlow` — a chainable builder where the register hooks into each step, executed when you call `.execute()` / `.get()` / `.getOrNull()`. `beforeStep` is called before every terminal movement or register-recorded external refund with a `SettlementContext`; it is a chance to persist pending state and return the sale transaction ID to use for that step. The default `REFUND_THEN_CHARGE` sequence is:

1. **Refund allocations** (if the basket has return lines) — the register supplies the allocation split in `SettlementOptions`, and the SDK executes or records each card, stored value, external, point, rebate, or award refund movement → `onCardRefunded` / `onGiftCardRefunded` / `onExternalRefunded` / `onPointsRefunded` / `onRebateRefunded` / `onAwardRefunded`
2. **Rebate redemption** (identified members, if enabled, sale lines only) — terminal commits applicable offers/coupons → `onRebatesRedeemed`
3. **Point redemption** (identified members, if enabled and a balance remains) — terminal redeems points for monetary value → `onPointsRedeemed`
4. **Stored value fulfillment** (for each supplied fulfillment targeting a referenced sale line) — terminal activates or reloads the purchased card before collecting payment → `onStoredValueLoaded`. A failed load prevents the tender charges; aborting a later charge failure reverses completed loads.
5. **Stored value charge** (if a card was registered and a balance remains) — terminal charges the gift card → `onGiftCardPayment`
6. **Card charge** (if a balance remains) — terminal processes the card for the remaining amount → `onCardCharged`; after a failure, the register may satisfy this final tender externally (for example, with cash) → `onExternallyPaid`. With `SettlementOptions.cardPayments(...)` the remaining amount is split over several card payments, each its own step → `onCardCharged` once per payment (see [split card payments](#variant-split-card-payments)). A card that approves less than it was asked for goes to `onPartialCardApproval` when one is registered (see [Variant: partial card approval](#variant-partial-card-approval))
7. **Award** — terminal submits the loyalty award (Store-and-Forward if loyalty is down) → `onAwarded`
8. `onSuccess` / `onError` / `onAbandoned`

`SettlementOptions.loyalty(SettlementLoyalty)` chooses who handles loyalty, and with it the card charge's Nexo `PaymentTransaction.TransactionConditions.LoyaltyHandling`:

| `SettlementLoyalty` | SDK loyalty steps | `LoyaltyHandling` | Terminal behaviour |
| --- | --- | --- | --- |
| `explicit()` (default) | rebates, points, award | `Forbidden` | No hosted checkout and no automatic earn; the SDK's Award earns |
| `explicit(steps)` | only `steps` (`REBATES`, `POINTS`, `AWARD`) | `Forbidden` | As above |
| `forbidden()` (= `explicit` with no steps) | none | `Forbidden` | No loyalty |
| `implicit()` | none | absent | May offer Bilt hosted checkout at amount confirmation when the shopper is Bilt-identified; points are earned automatically |

The Nexo payment cannot tell rebates, points and award apart, so implicit handling always covers all three.

With `SettlementType.NET`, the SDK uses the complete signed basket instead. A positive total enters the loyalty/stored-value/card charge sequence for only that difference. A negative total skips the charge sequence and executes refund allocations for only the absolute difference. A zero total sends no monetary movement. Award-reversal allocations remain bookkeeping movements and are retained even when the return value is fully absorbed by a net charge.

**Callbacks are synchronous and blocking.** The total-returning callbacks run on the calling thread, and the `BigDecimal` they return becomes the total passed to the next step. This is deliberate: some jurisdictions tax the discounted price, so the register may need to recompute tax after each discount and feed the corrected total forward. That total → tax → total pipeline only works if the steps are sequential. Movement callbacks are also synchronous, but they report movement observations instead of changing the running total.

Treat charge-side movement callbacks as provisional until settlement succeeds. `abort()` can unwind them, while retry, skip, or external replacement can reverse only a partially committed failed step before continuing. Earlier completed steps remain committed. Every movement the SDK reverses successfully is reported again through `onMovement` as a reversal notice: `SettlementMovement.isReversal()` is true, `getReversedMovement()` is the movement it reverses, and its `ServiceID` and POI reference are the reversal request's. A reversed card payment also goes to `onCardChargeReversed`. A movement whose reversal failed gets no notice; it stays standing for `voidTransaction()`. Notices never enter the ledger: the reversed movement leaves `SettlementResult.getMovements()` and `SettlementFailure.getCommittedMovements()` instead. Refund allocation movements are durable because the SDK never unwinds them; for the final successful transaction ledger, use `SettlementResult.getMovements()` from `onSuccess` or the blocking result.

**Defaults when a callback isn't registered:**

| Step | Default |
| --- | --- |
| `beforeStep` | Returns the basket's shared sale transaction ID (`ctx.getDefaultTransactionId()`). Every checkout carries one sale transaction tuple — transaction ID and timestamp minted once per basket — and returning it keeps the step on that shared identity; a returned override applies to that step only. `ctx.getServiceId()` is the `ServiceID` the step is then sent with. |
| `onRebatesRedeemed` | Accept rebates. New total = previous − rebate amount. |
| `onPointsRedeemed` | Accept points. New total = previous − monetary value. |
| `onGiftCardPayment` | Accept charge. New total = previous − amount charged. |
| `onPartialCardApproval` | Keep the partial charge and send another card request for the shortfall, up to `SettlementFlow.MAX_AUTOMATIC_CARD_REQUESTS` (3) card requests per settlement, the one that came back partial included. When the last one is partial too, the card step fails as `DECLINED` to `onError`. Cashback sales never get a follow-up. |
| `onMovement` and per-movement callbacks (`onCardChargeReversed` included) | No-op. |
| `onSuccess` | No-op (the result is still available via `.get()`). |
| `onError` | For charge-side failures, `SettlementRecovery.abort()` — roll back and fail the settlement. Refund allocation failures notify `onError`, but the returned recovery decision is ignored. |
| `onAbandoned` | No-op (the record is still available from `SessionException.getAbandonedSettlement()`). |

**Abort / error recovery.** `abort()` returns a lazy `SessionResult<Void>` like every terminal operation — `abort().execute()` returns immediately, `abort().executeSync()` blocks for the roundtrip — and is deliberately **unordered**: it exists to interrupt the operation occupying the session's operation lane, so it overtakes whatever is in flight instead of queueing behind the very thing it cancels (`updateInputDisplay` shares this lane for the same reason). It is operation-scoped: it interrupts the in-flight operation and the session continues. If it fires mid-settlement (e.g. after rebates committed but before card charge), the session reverses the committed charge-side movements — rebate refunds, redemption refunds, stored-value loads, and tender reversals — and leaves the basket intact so `settle()` can retry (the thrown error carries the `ABORTED` code); each reversal that goes through is reported as a reversal notice through `onMovement` (and `onCardChargeReversed` for a card payment). If a reversal fails, `voidTransaction()` finishes the unwind. Refund allocations that have already committed are reported in `SettlementResult` movements and are not automatically re-charged as compensation. Aborted prompts (input, PIN, identification) deliver their aborted/cancelled outcome; with nothing in flight `abort()` is a no-op. `abort()` is safe to call from any thread. An operation that completes on the terminal despite a racing abort always delivers its outcome — a prompt was genuinely answered, money may have genuinely moved, and the register must know.

For a charge-side error with a known outcome, `onError` receives a `SettlementFailure` before any register-directed recovery or unwind. If a terminal request's outcome is indeterminate (no answer, or a `MessageFormat` refusal such as nexo's "Repeated Message" for a ServiceID the terminal has already seen), the SDK first resolves its `ServiceID` with TransactionStatus; a repeated response that belongs to another sale leaves it unresolved. A recovered success is consumed as the step result and settlement continues without calling `onError`; `NOT_FOUND` or a recovered failure reaches `onError` with `DEFINITIVE` certainty. If TransactionStatus itself cannot resolve the request, `onError` receives an `INDETERMINATE` failure. The failure identifies the step, outstanding amount, and committed movement ledger, and its returned `SettlementRecovery` controls the next action:

- `SettlementRecovery.abort()` (the default) — roll back committed charge-side steps in reverse order and fail. The same basket remains available for a `settle()` retry. If the rollback itself was incomplete, a retried `settle()` first finishes the standing reversals — and refuses to start if one still cannot go through.
- `SettlementRecovery.retry()` — retry only the failed step after a definitive failure. If TransactionStatus could not resolve the original request and the failure remains `INDETERMINATE`, retry checks TransactionStatus again and never resends that request. Earlier successful rebate, point, stored-value load, and tender steps stay committed. There is no SDK retry limit; the register decides when to choose another action.
- `SettlementRecovery.skip()` — skip a definitively failed optional rebate, point, or stored-value charge and continue. Required final tender and stored-value fulfillment steps cannot be skipped, and an indeterminate request cannot be skipped.
- `SettlementRecovery.external(ExternalPayment)` — after the final card tender definitively fails, record a register-managed tender such as cash and continue. Its amount must exactly equal `failure.getAmountDue()`; cashback transactions and indeterminate failures cannot use this substitution. Because TransactionStatus reconciliation happens before `onError`, a recovered card charge can never be silently replaced by the external tender.
- `SettlementRecovery.abandon()` — stop without further TransactionStatus, retry, or unwind. Automatic TransactionStatus reconciliation may already have occurred before `onError`. `onAbandoned` (and `SessionException.getAbandonedSettlement()` for blocking calls) receives the basket, failure, outstanding amount, and committed ledger. The SDK clears this attempt's recovery state but does not consume or clear the basket, so another `settle()` can start immediately. This is an unguarded manual takeover: the register must reconcile the abandoned movements first or risk duplicate discounts and payments.

If the terminal reports `IN_PROGRESS`, the SDK makes up to five TransactionStatus checks, waiting a jittered 800–1200 ms between checks, before reporting an unresolved failure. A register-directed `retry()` then starts another bounded status check; it does not resend the original money-moving request. A register-directed `abort()` of a request TransactionStatus could not resolve, whether it still reported `IN_PROGRESS` or the status check failed, sends a nexo Abort for that request, then checks TransactionStatus again, up to 30 times, for its final outcome: a request approved after all is reversed with the rest of the unwind, and one whose outcome stays unknown is reported as still standing, for `voidTransaction()` to resolve and reverse later.

Refund allocation failures are terminal for that settlement run. The `onError` handler is still called so the register can display/log the failure, but its returned `SettlementRecovery` is ignored. Retry with the same committed allocation prefix so already-committed refund allocation movements are preserved and not resent.

**A failed award never reverses a completed charge:** the checkout completes with the failure reported in `SettlementResult.getWarnings()`, and the terminal retries the award via Store-and-Forward.

---

## Session lifetime and repeated operations

`TerminalShopperSession` has no public transaction state machine. The register owns the business flow, while the SDK enforces only concrete safety constraints:

- Terminal operations run sequentially in submission order. A settlement or void already in flight cannot be started again re-entrantly.
- A successful settlement consumes its basket. Calling `settle()` again or mutating that basket fails before another payment can be sent.
- Call `session.basket().clear()` to begin another settlement in the same session. It creates a fresh empty basket with a new cart ID and clears the stored-value card selected for the previous basket. The identified member remains attached.
- A failed settlement does not consume the basket. The register may correct it and retry. If refund allocations committed, the retry must retain the same allocation prefix; if rollback is incomplete, the retry first finishes it. An abandoned settlement also leaves the basket immediately reusable, but transfers all duplicate-prevention and reconciliation responsibility to the register.
- `refund()` and parameterless `voidTransaction()` refer to the most recent successful settlement in this session. Persist `SettlementResult.toOriginalSaleRecord()` when an older settlement may need to be referenced later.
- `voidTransaction(OriginalSaleRecord)` is independent of the current basket and can target an older settlement anywhere inside the open session. A record containing any movement of the most recent settlement is refused; use parameterless `voidTransaction()` so its refund/void guards remain authoritative. A partially failed prior-sale void must still be retried on the same session instance so its in-memory progress is retained.
- A successful `end()` permanently seals the session and is refused while money or required recovery is unresolved. `forceEnd(reason)` may explicitly abandon recovery and seals the local session even if the terminal rejects its end signal.

---

## Start a session

```java
TerminalShopperSession session = TerminalShopperSession.builder()
    .client(client)                       // required
    .saleId("POS-LANE-3")                 // required — your POS identifier (SaleID)
    .poiId("VictaLane-275839164")         // required — target terminal (POIID)
    .currency("USD")                      // required
    .storeLocation("STR-0142")            // optional — sent as SaleTerminalData.TotalsGroupID
    .start()                              // lazy, like every terminal operation
    .get();                               // announces the session; throws if refused
```

The builder's `start()` announces the session to the terminal (the [session start signal](./session-start-end.md)) and yields the `TerminalShopperSession` once the terminal acknowledged. It is lazy like every other operation — chain `onSuccess`/`onError` and finish with `execute()`, `get()`, or `getOrNull()`. A refused start hands out no session; call `start()` again for a fresh attempt. And if your `onSuccess` handler itself throws, the just-started session is ended on the terminal (best-effort) before the exception propagates — a `start()` whose execution threw never leaves a terminal-side session behind.

A session represents one terminal interaction bracket and may contain multiple register-orchestrated transactions. Sessions are intended for use from a single register thread (`abort()` may be called from any thread).

### End the session

```java
session.end().execute();          // or in a handler-style chain, or .get()
```

`end()` sends the [session end signal](./session-start-end.md) — the terminal discards the session-scoped data it accumulated. After that no session operation runs and the bracket cannot be restarted; create a new session for another bracket. The independent `Terminal` facade remains usable. Rules:

- Refused while settlement or void money movement is in flight.
- Refused while a failed settlement's rollback is incomplete — finish the unwind with `voidTransaction()` first.
- Refused while refund allocations from a failed settlement have committed — retry `settle()` with the same refund allocations first.
- If the end signal itself fails, the session remains open and `end()` can be retried.
- A concurrent `abort()` never cancels an in-flight `end()` — like an in-flight void, the end exchange always settles (cancelling cleanup would only strand terminal-side session data).

When recovery cannot be completed, use the explicit forced path only after recording the incident and its transaction references for reconciliation:

```java
session.forceEnd("operator escalated incomplete refund recovery").get();
```

`forceEnd(reason)` bypasses incomplete rollback, committed-refund, and partial-void guards, logs the reason and abandoned recovery categories, sends the terminal End signal best-effort, and permanently seals the local session. It still refuses while settlement, void, or recovery money movement is actively on the wire. If the End signal fails, the returned `SessionResult` reports the terminal error but this Java session remains ended; create a new session rather than retrying it. A new session has none of the abandoned duplicate-movement protection, so any later financial recovery must use progress persisted by the register.

`TerminalShopperSession` is `AutoCloseable`: `close()` is a best-effort normal `end()` (failures and lifecycle refusals are logged, an already-ended session is left alone), so try-with-resources attempts terminal cleanup even on exception paths. It never calls `forceEnd()` or silently abandons recovery:

```java
try (TerminalShopperSession session = TerminalShopperSession.builder()....start().get()) {
    // scan, settle, ...
}   // Admin(SessionEnd) sent here
```

### Lazy execution

Every terminal operation is **lazy**: methods returning a `SessionResult`, `SettlementFlow`, or `ReversalFlow` send nothing until you invoke one of the terminal methods:

- `execute()` — run **asynchronously** on the session's operation thread (a single thread per session, so operations run in submission order) and deliver the outcome to the registered `onSuccess`/`onError`/`onComplete` handlers; returns immediately;
- `executeSync()` — run blocking; the operation still takes its turn on the session's operation thread (queueing behind anything in flight — a sync call never races an async one), handlers dispatched on the calling thread;
- `get()` — run and return the value, throwing `SessionException` on failure (waits for an in-flight `execute()` to settle);
- `getOrNull()` — like `get()`, but returns `null` on failure.

Always end a fluent chain with one of these — a chain without them never reaches the terminal:

```java
session.requestConfirmation("Would you like a receipt?")
    .onSuccess(confirmed -> { if (confirmed) register.printReceipt(); })
    .onError(e -> register.showError(e.getMessage()))
    .execute();
```

Under `execute()`, handlers are delivered through the **callback executor** — configure a session-wide one with the builder's `callbackExecutor(...)` (e.g. Android's main-thread executor, so handlers may touch UI directly) or override per call with `callbackOn(executor)`. For `SettlementFlow` and `ReversalFlow`, whose handlers are part of the settlement/reversal negotiation (step handlers return the running total, charge-side `onError` returns the recovery decision, reversal `onError` returns the step decision), the flow thread **waits for each handler's answer**: the handlers steer the sequence exactly as if they ran inline, just physically on your thread — keep them quick (settlement is paused while they run), and never block the callback thread on the flow's own `get()`. Handlers **may** invoke further session operations synchronously — an operation started from inside a handler runs inline, as part of the operation being handled (asking the cashier a blocking `requestConfirmation` from `onRebatesRedeemed` works). What must be avoided is blocking the callback executor's thread on a session call **outside** a handler while operations are in flight: an in-flight operation may need that thread for its handlers before it can finish, and both sides would wait forever. From that thread — teardown included — use `execute()` with `onComplete`; prefer `end().execute()` over the blocking `close()` for UI-driven teardown.

`onComplete(...)` registers a cleanup hook that runs exactly once on every completion path — success, failure, even an operation rejected because the session had already ended. Use it for the cleanup that must not leak: re-enabling buttons, releasing claims.

---

## Quick start (minimal)

```java
TerminalShopperSession session = TerminalShopperSession.builder()
    .client(client)
    .saleId("POS-LANE-3")
    .poiId("VictaLane-275839164")
    .currency("USD")
    .storeLocation("STR-0142")
    .start()
    .get();

session.basket().addItem(BasketItem.sale("KRK-CNDL-LRG-VAN", "Large Vanilla Candle", 1, new BigDecimal("24.99")));

session.settle()
    .onSuccess(result -> register.printReceipt(result.getMerchantReceipt()))
    .onError(error -> {
        register.showError(error.getMessage());
        return SettlementRecovery.abort();
    })
    .execute();

session.end().execute();   // the terminal discards its session data
```

---

## Full integration example

```java
// --- Setup ---
BiltNexoTerminalClient client = BiltNexoTerminalClient.builder()
    .endpoint("https://192.168.1.42:8443/nexo")
    .securityKey(key)
    .build();

TerminalShopperSession session = TerminalShopperSession.builder()
    .client(client)
    .saleId("POS-LANE-3")
    .poiId("VictaLane-275839164")
    .currency("USD")
    .storeLocation("STR-0142")
    .start()
    .get();

// --- 1. Identify member (optional — customer can also do it on the terminal) ---
session.identifyMember()
    .onSuccess(member -> {
        if (member.getStatus() == IdentifyStatus.FOUND) {
            register.showMember(member.getMemberId());
            register.showRewards(member.getRewards());
        }
        // NOT_FOUND / CANCELLED / SUSPENDED → guest checkout, no action needed
    })
    .onError(error -> register.showError(error.getMessage()))
    .execute();

// --- 2. Scan items ---
Basket basket = session.basket().addItem(BasketItem.sale("KRK-CNDL-LRG-VAN", "Large Vanilla Candle", 2, new BigDecimal("24.99")));
register.setTotal(basket.getGrandTotal());  // $49.98

basket = session.basket().addItem(BasketItem.sale("KRK-FRAME-5X7-BLK", "5x7 Black Frame", 1, new BigDecimal("14.99")));
register.setTotal(basket.getGrandTotal());  // $64.97

// Scan same candle again — upserts, now qty 3
basket = session.basket().addItem(BasketItem.sale("KRK-CNDL-LRG-VAN", "Large Vanilla Candle", 1, new BigDecimal("24.99")));
register.setTotal(basket.getGrandTotal());  // $89.96

// --- 3. Tax ---
session.basket().setTaxRateBySku("KRK-CNDL-LRG-VAN", new BigDecimal("0.08875"));
session.basket().setTaxRateBySku("KRK-FRAME-5X7-BLK", new BigDecimal("0.08875"));
// Or: session.basket().setTaxTotal(new BigDecimal("7.98"));

// --- 4. Settle ---
session.settle()
    .beforeStep(ctx -> {
        String id = "TXN-" + ctx.getStep() + "-" + register.nextSequence();
        register.logPending(id, ctx.getStep(), ctx.getCurrentTotal());
        return id;
    })
    .onRebatesRedeemed(rebates -> {
        register.showMessage("Saved $" + rebates.getTotalRebateAmount());
        // Recalculate tax on the discounted subtotal if the jurisdiction requires it
        BigDecimal newTax = taxCalculator.compute(rebates.getUpdatedBasket());
        return rebates.getSuggestedTotal()
            .subtract(session.basket().snapshot().getTaxTotal())
            .add(newTax);
    })
    .onPointsRedeemed(points -> {
        register.showMessage(points.getPointsUsed() + " points applied");
        return points.getSuggestedTotal();
    })
    .onSuccess(result -> {
        register.printReceipt(result.getMerchantReceipt());
        register.showMessage("Earned " + result.getTotalPointsEarned() + " points!");
        for (EarnedReward r : result.getEarnedRewards()) {
            register.showMessage("Earned: " + r.getDescription());
        }
    })
    .onError(error -> {
        register.showError(error.getMessage());
        return SettlementRecovery.abort();
    })
    .execute();

// --- 5. End the session (the terminal discards its session data) ---
session.end().execute();
```

### Variant: gift card split tender

```java
session.setStoredValueCard("6006491260550218157");
// or, for scanned/swiped cards and provider routing:
session.setStoredValueCard(StoredValueCard.scanned("6006491260550218157").withProvider("givex"));
session.settle()
    .onGiftCardPayment(gc -> {
        register.showMessage("Gift card: -$" + gc.getAmountCharged()
            + " (remaining: $" + gc.getRemainingCardBalance() + ")");
        return gc.getSuggestedTotal();   // remainder goes to the card payment
    })
    .onSuccess(result -> {
        register.showMessage(
            "GC: $" + result.getStoredValueAmountUsed() +
            " | Card: $" + result.getCardAmountCharged());
        register.printReceipt(result.getMerchantReceipt());
    })
    .execute();
```

When the gift card balance is insufficient, the charge is a partial authorization and the remainder flows to the card payment step.

### Card payments on the result

`SettlementResult.getCardPayments()` lists every card payment the settlement made, in order, as `CardPaymentResult`s: the amount, POI transaction ID and timestamp, approval code, acquirer transaction ID, payment brand, masked PAN when the terminal reports it, the customer and merchant receipts, and whether the terminal approved less than it was asked for. `getCardAmountCharged()` is their sum. A gift card payment is never a card payment: the stored value payment of a split tender, or of a gift-card-only sale, stays on `getStoredValuePoiTransactionId()`, and a gift-card-only sale has no card payments. Point redemptions are not card money either: see [Point redemptions](#point-redemptions-explicit-and-implicit-loyalty).

Without [split card payments](#variant-split-card-payments), `settle()` makes one card payment, so the list holds at most one entry. Registers that print or persist card payments should still read the list: the single-payment getters (`getPoiTransactionId()`, `getApprovalCode()`, `getPaymentBrand()`, `getCustomerReceipt()`, `getMerchantReceipt()` and the like) describe the first card payment only. Where that payment's response lacks a value they keep the stored value payment's, and a gift-card-only sale reports its stored value payment there, as before.

```java
for (CardPaymentResult card : result.getCardPayments()) {
    register.printReceipt(card.getMerchantReceipt());
    journal.recordCard(card.getPoiTransactionId(), card.getPoiTransactionTimestamp(), card.getAmount());
}
```

### Variant: split card payments

The shopper pays with several cards: "$20 on this card, the rest on the next". Plan the fixed amounts with `SettlementOptions.cardPayments(...)`; one more card payment always follows for the remainder.

```java
session.settle(SettlementOptions.builder()
        .cardPayments(CardPayment.of(new BigDecimal("20.00")))  // $20 on the first card, the rest on the next
        .build())
    .onCardCharged(m -> register.showMessage("Card: $" + m.getAmount()))  // once per card payment
    .onError(failure -> {
        if (failure.getError().getCode() == SessionErrorCode.CARD_PAYMENTS_EXCEED_TOTAL) {
            return SettlementRecovery.abort();  // the plan leaves nothing for the last card
        }
        // a later card payment failed: the earlier ones stay committed, cash covers the rest
        return SettlementRecovery.external(ExternalPayment.cash(failure.getAmountDue()));
    })
    .onSuccess(result -> {
        for (CardPaymentResult payment : result.getCardPayments()) {
            register.printReceipt(payment.getMerchantReceipt());
        }
    })
    .execute();
```

- **The plan applies to the card amount**, what is left after rebates, points and the gift card. It is known only when the card step starts, so the check runs there: the planned amounts must add up to less than the card amount. Otherwise the card step fails before any card is charged, and `onError` gets `CARD_PAYMENTS_EXCEED_TOTAL` with the whole card amount as `getAmountDue()`. Only `abort()` and `abandon()` are valid then; a retry would refuse the same plan again. When rebates, points or the gift card leave nothing for the cards, no card payment runs and the plan doesn't apply. A planned amount must be positive and in whole cents. `build()` refuses `cardPayments` together with `cashback`, and with `SettlementLoyalty.implicit()`: with implicit loyalty the terminal books the whole sale's earn when card payment 1 is approved, before the sale is paid, and keeps it if a later card fails and the sale is aborted, and its hosted checkout can lower card payment 1 below its planned amount. Use explicit loyalty (the default), whose award runs once after every tender.
- **Each card payment is its own step:** its own `beforeStep`, `ServiceID`, TransactionStatus recovery, `onCardCharged` and movement. Payment 1 is a normal payment; every later one is a nexo split payment (`SplitPaymentFlag`, `PaidAmount`, see [Make a payment](./make-payment.md#split-payments)). Each carries the whole adjusted basket as its sale items.
- **One sale transaction.** Every card payment of the settlement uses card payment 1's `SaleTransactionID`, as nexo requires. `beforeStep` still runs before each later payment with that ID as `ctx.getDefaultTransactionId()`; returning `null` or that ID keeps it, and returning any other ID fails that card payment before anything is sent, as a throwing `beforeStep` does: `onError` gets an `INVALID_STATE` failure with the amount still due and the card payments already committed, and `retry()` calls `beforeStep` again. For a split payment, `ctx.getCurrentTotal()` is what the card phase still owes (the same as `onError`'s `getAmountDue()`), and `ctx.getStepAmount()` is what this request is about to charge, that payment's own share. For every other step the two are equal.
- **A failure on a later card payment** reaches `onError` with `getAmountDue()` = that payment's amount plus everything after it. `retry()` resends that payment, with the same split fields and sale transaction. `external(payment)` must equal `getAmountDue()`; it keeps the earlier card payments and ends the card phase. `abort()` reverses every committed step, every card payment included, newest first. `skip()` is invalid, as for any card payment. The earlier card payments stay committed unless the register aborts.
- **A short card payment is followed up.** A card that approves less than it was asked for keeps its charge, and the shortfall goes on another card request: automatically without `onPartialCardApproval`, or as the register decides with it (see [Variant: partial card approval](#variant-partial-card-approval)).
- **The result** lists every payment in `getCardPayments()`, in order, and `getCardAmountCharged()` is their sum. The single-payment getters (`getPoiTransactionId()`, `getApprovalCode()`, receipts) return the first card payment. The award covers every tender. A same-session `voidTransaction()` reverses every card payment, newest first; `refund()` refunds each one in full, and `refund(amount)` is refused.

### Variant: partial card approval

A card can approve less than it was asked for: the terminal answers `Partial` with an `AuthorizedAmount` below the `RequestedAmount`, for example when a debit or prepaid card has $60 of a $100 sale. The payment is committed and `onCardCharged` fires either way.

**Without a handler**, the SDK keeps the partial charge and asks for the shortfall on another card request right away, as `anotherCard()` does. It sends at most `SettlementFlow.MAX_AUTOMATIC_CARD_REQUESTS` (3) card requests for shortfalls per settlement, counting the request that came back partial as the first, so at most two automatic follow-ups. Planned card payments and requests the register retries from `onError` don't count. When the last request allowed comes back partial too, the card step fails as `DECLINED` to `onError`, and `amountDue` is that request's amount plus whatever is still due after it. The earlier card payments stay committed: `abort()`, the default, reverses them all, while `retry()` and `external()` first reverse only that last partial charge.

Unlike planned card payments, follow-ups for a partial approval, automatic or from the handler, also work with `SettlementLoyalty.implicit()`: the terminal books no earn on a partial approval, only on the payment that completes the sale.

**Register `onPartialCardApproval`** to decide at the counter what happens to every shortfall instead. A registered handler replaces the automatic follow-ups entirely and has no limit:

```java
session.settle()
    .onCardCharged(m -> register.showMessage("Card: $" + m.getAmount()))   // the partial $60 too
    .onPartialCardApproval(partial -> {
        int choice = register.askShopper(
            "Card approved $" + partial.getApproved() + " of $" + partial.getRequested()
                + " — $" + partial.getShortfall() + " still due");
        switch (choice) {
            case ANOTHER_CARD: return PartialApprovalDecision.anotherCard();
            case CASH:         return PartialApprovalDecision.external(
                                   ExternalPayment.cash(partial.getAmountDue(), drawer.reference()));
            default:           return PartialApprovalDecision.abort();   // reverse every card payment
        }
    })
    .onSuccess(result -> result.getCardPayments().forEach(card ->
        register.printReceipt(card.getMerchantReceipt())))
    .execute();
```

The handler runs after the partial payment's movement and `onCardCharged`, and receives a `PartialCardApproval`: `getApproved()`, `getRequested()`, `getShortfall()`, `getAmountDue()` (everything the card phase still owes, the shortfall plus any card payments still to come), `getCardPayments()` (every card payment committed so far, this one last; there is no SDK cap, so count them to limit the cards per sale) and `getMovement()`. It returns a `PartialApprovalDecision`:

| Decision | Effect |
| --- | --- |
| `anotherCard()` | Charges the shortfall as a new card payment right away, then continues with the planned payments. If that card is partial too, the handler is asked again. |
| `addToNext()` | Adds the shortfall to the next card payment: the next amount planned with `SettlementOptions.cardPayments`, or the remainder payment. Refused on the last card payment of the settlement; use `anotherCard()` there. |
| `external(ExternalPayment)` | Records a register-managed payment such as cash for everything still due → `onExternallyPaid`, and ends the card phase. Every card payment stays. The amount must equal `getAmountDue()`. |
| `abort()` | The normal abort unwind: reverses every committed charge-side step, every card payment included, newest first, and fails the settlement as `DECLINED`. `onError` is not called afterwards: the register chose the abort. |

**Card brand rules require a partial approval that the sale does not complete to be reversed.** When the shopper cannot pay the shortfall, return `abort()`; never leave a partial charge standing on a sale the register then cancels.

Every card payment after the first is a nexo split payment, as with planned card payments: `PaymentData.SplitPaymentFlag=true`, `PaymentType=Normal`, `AmountsReq.PaidAmount` = what the earlier payment requests of this sale authorized (stored value and card, the partial approvals included), and the first card payment's `SaleTransactionID`. The result lists each card payment in `SettlementResult.getCardPayments()`, the partial one with `isPartialApproval()`; `getCardAmountCharged()` is their sum. `toOriginalSaleRecord()` keeps every card payment, and `voidTransaction()` reverses them all.

The handler is **not** called:

- on a sale with cashback. A partial there, including a refused cashback (`Partial` with `CashBackAmount=0`), fails as `DECLINED` as it does without a handler.
- for an authorization of zero, which is a decline.

A decision the settlement cannot carry out (`addToNext()` on the last card payment, an `external()` amount other than `getAmountDue()`) is refused like an invalid `SettlementRecovery`: the settlement fails with `INVALID_STATE`, and the committed card payments stay guarded until `voidTransaction()` or a retried `settle()` reverses them. A handler that throws or returns `null` is reported to `onError` like a throwing step handler: `retry()` asks the handler again, `abort()` unwinds, `abandon()` hands the settlement to the register, and any other recovery is refused.

### Point redemptions: explicit and implicit loyalty

A point redemption is a point redemption, however the sale made it, and the SDK reports both kinds the same way. Which kind it was decides only the terminal request that returns the points:

- **Explicit loyalty** (`SettlementLoyalty.explicit()`, the default): the settlement's own Redemption step redeems the member's points before the payments (see [the settlement sequence](#the-settlement-sequence-explained)). It reduces the basket (`Basket.getPointDiscountTotal()`). A void reverses it whole, and a refund asks for an amount, both with a `LoyaltyRequest` RedemptionRefund.
- **Implicit loyalty** (`SettlementLoyalty.implicit()`): the terminal spends Bilt Rewards points inside a card payment request and reports their value as `pointRedemptionAmount` in the response's `AdditionalResponse` (see [Make a payment](./make-payment.md#points-inside-a-payment)). A terminal that does not send the key is read as all card, as before.
  - **Multi-tender on (the terminal's default): split legs.** The points come back as a payment of their own, a `Partial` with no card in it. The existing [partial path](#variant-partial-card-approval) collects the rest: `onPartialCardApproval` is asked, with `PartialCardApproval.isPointRedemption()` true and `getPointRedemption()` the points leg, so tell the shopper "Bilt Rewards paid $40", not "card approved $40". `getCardPayments()` there lists card payments only. Without the handler the SDK sends a card request for the rest; the points leg counts as one of the `MAX_AUTOMATIC_CARD_REQUESTS` (3) requests, so at most two card requests follow it. The later card requests are split payments whose `PaidAmount` includes the points. A void reverses this payment, and a refund returns any part of it, with the payment's own `ReversalRequest` or `PaymentRequest(Refund)`.
  - **Multi-tender off: one payment.** A single card payment covers points and card. `CardPaymentResult.getAmount()` is everything it authorized, `getPointRedemptionAmount()` the points part and `getCardAmount()` the card part. The points are part of that card payment, not a redemption of their own: refund them with the card.

```java
session.settle(SettlementOptions.builder().loyalty(SettlementLoyalty.implicit()).build())
    .onPartialCardApproval(partial -> {
        if (partial.isPointRedemption()) {
            register.showMessage("Bilt Rewards paid $" + partial.getPointRedemptionAmount()
                + " — $" + partial.getShortfall() + " still due");
        }
        return PartialApprovalDecision.anotherCard();
    })
    .onSuccess(result -> {
        for (PointRedemption points : result.getPointRedemptions()) {
            journal.recordPoints(points.getSource(), points.getPoiTransactionId(), points.getAmount());
        }
        for (CardPaymentResult card : result.getCardPayments()) {
            journal.recordCard(card.getPoiTransactionId(), card.getCardAmount());
        }
    })
    .execute();
```

On the result:

| | |
| --- | --- |
| `getPointRedemptions()` | Every redemption, as a `PointRedemption`: its `getSource()` (`LOYALTY` or `PAYMENT`), amount, POI transaction ID and timestamp, and for the explicit one the points. The explicit one comes first. None of them is in `getCardPayments()`. |
| `getPointRedemptionAmount()` | Every redemption plus the points part of every card payment. |
| `getCardAmountCharged()` | Card money only: the sum of `getCardAmount()`. |
| `getAuthorizedAmount()` | Everything the terminal authorized in payments, points spent inside them included. |
| `getFinalBasket()` | `getCardPaymentTotal()` excludes the points, `getPointRedemptionTotal()` holds the points spent as payment, and `getPointDiscountTotal()` the explicit redemption. |
| Single-payment getters | The first card payment's. A sale the terminal's points paid in full has no card payment and reports its points leg there, as a gift-card-only sale reports its gift card. |

`onCardCharged` and `onCardChargeReversed` fire for the terminal's points legs too, since they are the card step's payment requests: the movement's `getPointRedemptionAmount()` tells them apart (equal to `getAmount()` for a points leg, the points part of a mixed payment, `null` for a card).

**Voids and refunds.** `toOriginalSaleRecord()` keeps every redemption: `OriginalSaleRecord.getPointRedemptions()` lists them as `PointRedemptionRecord`s, and a mixed payment's points part stays on `CardPaymentRecord.getPointRedemptionAmount()`. `voidTransaction()` reverses the card payments newest first, then the points payments, the stored value payment, the explicit redemption, the rebate and the award. Both kinds of redemption are `ReversalStep.REDEMPTION`; `ReversalContext.getPointRedemptionSource()` and `ReversedMovement.getPointRedemptionSource()` tell them apart. A points payment is a money leg: by default a failed reversal of it aborts the void, and once reversed it blocks a `refund()` until the void is finished. The explicit redemption stays a loyalty leg, skipped by default when a money leg anchors the void, as before.

`refund()` refunds the card payments, then the points payments; the explicit redemption is reversed by `voidTransaction()`, as before. Both report the points under `TenderType.POINT_REDEMPTION`: `VoidResult.getPointRedemptionReversals()`, `RefundResult.getPointRedemptionRefunds()`, and entries in `getReversedAmountByTender()` / `getRefundedAmountByTender()`, whose sum is the reversed or refunded amount. A mixed payment's reversal or full refund has two entries with its POI ID, `CARD` for the card part and `POINT_REDEMPTION` for the points part. A partial refund of a mixed payment is split only when the terminal reports `pointRedemptionAmount` on the refund; otherwise it is listed as `CARD`. `TenderMovement.getPointRedemptionAmount()` is zero when a leg returned no points and `null` only when that is unknown. `refund(amount)` is refused on a sale with a card and a points payment, as it is with several cards.

### Variant: skip unavailable loyalty

```java
session.settle()
    .onSuccess(result -> register.printReceipt(result.getMerchantReceipt()))
    .onError(error -> {
        if (error.getCode() == SessionErrorCode.LOYALTY_UNAVAILABLE) {
            register.showMessage("Loyalty unavailable; continuing without this step...");
            return SettlementRecovery.skip();
        }
        register.showError("Settlement failed: " + error.getMessage());
        return SettlementRecovery.abort();
    })
    .execute();
```

---

## Identify a member

```java
session.identifyMember()                     // terminal prompts the customer
    .onSuccess(member -> {
        if (member.getStatus() == IdentifyStatus.FOUND) {
            register.showMember(member.getMemberId());
            register.showRewards(member.getRewards());
        }
        // NOT_FOUND / CANCELLED / SUSPENDED → guest checkout, no action needed
    })
    .onError(error -> register.showError(error.getMessage()))
    .execute();
```

Identification is optional — the flow works for guests. Outcomes that simply leave the checkout without a member (`NOT_FOUND`, `SUSPENDED`, `CANCELLED`) are delivered to `onSuccess` with the corresponding `IdentifyStatus`; `onError` fires only for real failures.

For a POS-driven lookup without a terminal prompt (identifier already on file), hand the session a member pending resolution. All lookups use `Keyed` entry mode: PHONE → PhoneNumber; EMAIL and ACCOUNT_NUMBER → AccountNumber. ACCOUNT_NUMBER covers any other customer-known handle, including usernames and loyalty card numbers.

```java
session.identifyMember(Member.idResolver().lookup(LookupType.PHONE, "555-867-5309")).execute();
session.identifyMember(Member.idResolver().lookup(LookupType.ACCOUNT_NUMBER, "98234")).execute();
```

### POS-provided member

When the register already knows who the shopper is, attach the member directly — at any time, before or after scanning, on a terminal session or a local one. The already-resolved loyalty member id attaches immediately as FOUND; on a terminal session a background `BalanceInquiry` sends `AccountNumber` + `File` and upgrades it with balance, brand and rewards on a FOUND reply. A NOT_FOUND or SUSPENDED reply leaves it attached and reports `DECLINED` through `onBackgroundError`; cancellation leaves it unchanged. Local sessions send nothing for a resolved id. For an enterprise loyalty program this is the id used with that program's API.

A pending member is resolved in the background on the session's operation lane (on a terminal session through the same `BalanceInquiry` as above), so a `settle()` executed afterwards charges against the resolved member. Until it resolves, the visit is a guest's. `null` signs the shopper out.

```java
session.member(Member.id("mbr_8f2a"));                          // attaches immediately
session.member(Member.idResolver().lookup(LookupType.PHONE, "+12015550123"));      // resolved in the background
session.member(null);                                           // signed out

Member current = session.member();                              // resolved or pending, null when none
if (current != null && current.isResolved()) { register.showMember(current.memberId()); }
```

Every change of the member — attached by the register, found by a terminal prompt or lookup, resolved in the background, or cleared — is announced through the builder's `onMemberChanged(member -> ...)` handler on the callback executor, with `null` for a sign-out. A lookup that finds nobody clears the member; one that fails reports through `onBackgroundError` and leaves the member pending. Whatever member is attached last wins, so a stale lookup never overwrites a member set after it.

---

## Build the basket

The session owns the basket. Adding an item whose SKU is already present increments its quantity (upsert). Every mutation is local compute returning the updated `Basket` synchronously; with `autoDisplay` (default on) it also enqueues an asynchronous refresh of the customer display with an itemised virtual receipt — conflated, so rapid scanning sends the newest snapshot rather than one roundtrip per item, and ordered on the session's operation lane, so a `settle()` executed after ring-up runs after the display is current. A failed automatic refresh, including the final display refresh after settlement, never interrupts the checkout; register `onBackgroundError` on the builder to observe those failures.

```java
Basket basket = session.basket().addItem(BasketItem.sale("KRK-CNDL-LRG-VAN", "Large Vanilla Candle", 2, new BigDecimal("24.99")));
register.setTotal(basket.getGrandTotal());   // 49.98

session.basket().addItem(BasketItem.sale("KRK-FRAME-5X7-BLK", "5x7 Black Frame", 1, new BigDecimal("14.99")));

// Tax — item-level rate, item-level fixed amount, or basket-level override
session.basket().setTaxRateBySku("KRK-CNDL-LRG-VAN", new BigDecimal("0.08875"));
session.basket().setTaxAmountBySku("KRK-FRAME-5X7-BLK", new BigDecimal("2.50"));
// session.basket().setTaxTotal(new BigDecimal("7.98"));   // overrides item-level computation

// Batch changes with a single display update
session.basket().mutate(m -> m
    .updateItemQuantityBySku("KRK-CNDL-LRG-VAN", 3)
    .removeItemBySku("KRK-FRAME-5X7-BLK"));
```

### One basket, three updaters

Whether the register calls `addItem` or pushes its whole cart is a choice of updater over the same basket, not a different concept. All three styles apply atomically, return the updated `Basket`, and end in exactly one `BasketChange` (the type behind the display push and any future basket observer): `previous()`, `current()`, a `source()` of `INCREMENTAL`, `BATCH`, `REPLACE` or `CLEAR`, and a line-level diff (`added`, `removed`, `quantityChanged`, `priceChanged`, `discountsChanged`, `taxChanged`, `taxTotalChanged`). A change that leaves the basket as it was is not reported, and so pushes nothing.

- **Incremental** — one call per register action, as above. Each call is one change.
- **Batched** — `mutate(m -> ...)` applies several mutations as one change, with one display update.
- **Snapshot** — `replace(...)` for a POS that owns its own cart: push the current cart after every change and let the SDK diff it against the previous basket.

```java
// The register's cart is the source of truth; hand the whole thing over after each change.
List<BasketItem> items = pos.cart().lines().stream()
    .map(line -> BasketItem.builder()
        .reference(line.id())                 // stable per line: pairs across snapshots
        .sku(line.sku()).description(line.name())
        .quantity(line.qty()).unitPrice(line.price())
        .taxRate(line.taxRate())
        .build())
    .collect(Collectors.toList());
Basket basket = session.basket().replace(items);

// Or with a Basket the register assembled or received earlier
session.basket().replace(snapshot);
```

`replace()` pairs snapshot lines with the current basket the way the basket keys them — by `reference` when a line has one, otherwise by SKU and item type among the unreferenced lines — and keeps the item ids of paired lines, so anything the register recorded by `itemId` stays valid; new lines get new ids. Two unreferenced lines with the same SKU and type, or two lines with the same reference, are ambiguous and rejected with `IllegalArgumentException`, leaving the basket untouched; give such lines references. Tax follows the items: `replace(List<BasketItem>)` uses each item's `taxRate`/`taxAmount` and keeps a standing `setTaxTotal()` override only when no item carries tax, while `replace(Basket)` takes the snapshot's `taxTotal` as the override only when it differs from the sum of its lines' tax amounts. Description, category and metadata are not part of the diff, so a snapshot that changes only those is treated as unchanged.

After `settle()` succeeds, that basket is consumed and cannot be charged or modified again. Start another transaction inside the same session explicitly — or, for a snapshot-style register, just `replace()` the next cart: on a consumed basket `replace()` starts a fresh cart with a new cart id exactly as `clear()` does (same guards; the split-tender gift card selection is dropped), reporting every line of the new cart as added.

```java
session.basket().clear();  // new cart ID; also clears the selected split-tender gift card
session.basket().addItem(BasketItem.sale("NEXT-SKU", "Next item", 1, new BigDecimal("12.00")));
session.settle().execute();
```

The identified member stays attached across `clear()`. Re-identifying later changes the member for future work but does not rewrite a completed settlement: same-session `refund()` and `voidTransaction()` use the member ID captured when their target payment settled. A failed settlement does not consume the basket, so correct or retry it without clearing. If a same-session void fails after reversing any movement, retry `voidTransaction()` on that session before clearing the basket, settling another transaction, or ending the session; those operations are refused so the in-memory resume progress cannot be discarded.

**Tax computation rules:** explicit item `taxAmount` wins; else item `taxRate` × `originalTotal`; else $0. `basket.taxTotal` is the sum of item amounts unless `setTaxTotal()` overrides it. `grandTotal = originalTotal + taxTotal`.

### Session context

Alongside the basket, every session carries a small `SessionContext` — what the POS knows about the checkout that a shopper-facing widget may use: a `CheckoutPhase` and free-form string attributes, plus the lane identifiers the session was built with (`saleId()`, `currency()`, `storeLocation()`, and on a terminal session `poiId()`). Widgets use the phase for eligibility — a retail media widget, for example, shows media only in the phases the retailer declares eligible and clears its surface on leaving one — and attributes as targeting and policy input. Widget-specific tuning does not live here; it lives on the widget.

```java
// Pre-seed on the builder (both session types) ...
TerminalShopperSession session = TerminalShopperSession.builder()
    .client(client).saleId("POS-LANE-3").poiId("VictaLane-275839164").currency("USD")
    .phase(CheckoutPhase.SCANNING)                 // the default
    .attribute("lane-type", "pharmacy")
    .start()
    .get();

// ... and update at any time, from any thread. Pure local compute; nothing reaches the terminal.
session.context().attribute("cashier-assisted", "true");
session.context().phase(CheckoutPhase.MEMBER_IDENTIFIED);   // e.g. when the shopper signs in
session.context().removeAttribute("cashier-assisted");      // or attribute("cashier-assisted", null)

CheckoutPhase phase = session.context().phase();
Map<String, String> attributes = session.context().attributes();   // unmodifiable copy
SessionContextSnapshot snapshot = session.context().snapshot();     // one consistent, immutable view
```

A `TerminalShopperSession` moves the phase itself around settlement: `TENDERING` when `settle()` begins executing, `COMPLETE` when it succeeds, and back to whatever phase the checkout was in when the settlement began if it fails or is aborted (`SCANNING` unless the POS had set something else). `basket().clear()` returns it to `SCANNING` for the next transaction. `MEMBER_IDENTIFIED` is never set automatically; set it yourself when the shopper signs in. A local `ShopperSession` has no automatic transitions at all — the POS owns the phase there. Like the basket, the context refuses writes after `end()`; it stays readable.

---

## Refund and void

`TerminalShopperSession` can still reverse the positive sale it took itself: `refund()` and `voidTransaction()` work on the session's most recent completed pure-sale settlement, no references needed. Returns from an earlier sale are handled in `settle(...)` by adding return lines to the basket and supplying register-selected `RefundAllocation`s in `SettlementOptions`. A pure older-sale void uses `voidTransaction(OriginalSaleRecord)` — see [Reversing a prior sale](#reversing-a-prior-sale-originalsalerecord) below.

- `refund()` / `refund(amount)` — linked refunds of the most recent successful settlement's card payments; also reverse the loyalty award when one ran, best-effort by default. `refund()` sends one full refund per card payment, newest first; if it stops part-way, its error lists the card payments already refunded in `getReversedMovements()`, the session refuses `basket().clear()`, another `settle()` and `end()` until a retried `refund()` succeeds, and that retry sends only the card payments still standing, and once every card payment was refunded in full another `refund()` is refused. `refund(amount)` works on a payment with one card payment; with several it is refused (`INVALID_STATE`), because the amount does not say which card to return to — ring return lines into `settle(...)` with one `RefundAllocation.card(amount, poiTransactionId, timestamp)` per card payment instead (see [Item-based refunds](#item-based-refunds-in-settlement)). Repeated partial refunds against the same payment are allowed (the acquirer enforces the cumulative limit), but once a linked refund has returned money, that payment can no longer be voided from the session: a void would return the full amount on top of the refund. Refunds cover the card payments + award only; the sale's committed rebate and redemption movements are reversed by `voidTransaction()`.
- `refundUnlinked(amount)` — payment-only, not tied to a prior transaction, no loyalty reversal, and does not alter the latest settlement's refund/void guards.
- `voidTransaction()` — reverses every movement the completed pure-sale settlement committed, in order: each card payment (newest first) and the stored value leg (nexo `ReversalRequest`), then the redemption, rebate, and award (their `LoyaltyRequest` refund types). A checkout fully covered by rewards has no money leg; voiding it refunds the loyalty movements alone. When a failed settlement's rollback was incomplete (the error names the movements still standing), `voidTransaction()` on that session finishes the unwind by retrying the reversals that did not go through. After a successful void the SDK discards its resume progress; a later void or linked refund is sent to the terminal, which owns already-voided transaction enforcement.

Every card payment a void reverses or a refund returns gets its own terminal reference and receipts. `VoidResult.getCardReversals()` and `RefundResult.getCardRefunds()` list them as `TenderMovement`s in the order they were sent (newest card payment first): the tender type (`CARD` there), the original POI transaction, the amount, the reversal's or refund's own POI transaction and timestamp, the approval code (refunds), the `ServiceID`, and the customer and merchant receipts. Print and store each one. A void also reverses the stored value leg of a split tender or a gift-card-only sale; `VoidResult.getStoredValueReversal()` is that leg's `TenderMovement` (tender type `STORED_VALUE`) with its own receipts, or `null`. `getReversedAmountByTender()` / `getRefundedAmountByTender()` break the total down by money tender: one `TenderAmount` (`CARD`, `STORED_VALUE`, or `EXTERNAL`; the POI transaction it returned; the amount) per card payment and one for a stored value leg. Loyalty reversals are not tenders and are not listed. When there is any entry, the entries sum to `getReversedAmount()` / `getRefundedAmount()`. A leg whose amount the terminal does not echo counts the card payment's recorded amount; if that is unknown too, the entry's amount and the total are `null`, never a partial sum. The single-value getters (`getPoiTransactionId()`, the receipts, `getServiceId()`) describe the first leg sent.

```java
VoidResult voided = session.voidTransaction().get();
for (TenderMovement card : voided.getCardReversals()) {
    register.printReceipt(card.getMerchantReceipt());
    journal.recordReversal(card.getOriginalPoiTransactionId(), card.getPoiTransactionId(), card.getAmount());
}
```

Both return a `ReversalFlow` — lazy like every session operation (`execute()` / `get()` / `getOrNull()`). When a step fails, the `onError` handler decides how to proceed:

```java
session.voidTransaction()
    .onError((step, error) -> step == ReversalStep.AWARD
            ? ReversalDecision.SKIP      // leave it standing (terminal retries via SAF)
            : ReversalDecision.ABORT)    // stop; reversed legs stand, session restores
    .onSuccess(result -> register.printVoidReceipt(result))
    .execute();
```

To record each leg's `ServiceID` before it is sent, add `beforeStep`. It runs before every void or refund leg, and again with a new id before a retry:

```java
session.voidTransaction()
    .beforeStep(ctx -> journal.append(ctx.getStep(), ctx.getServiceId()))
    .execute();
```

If `beforeStep` throws, that leg fails without being sent and goes to `onError`; without a handler the flow aborts. `ReversedMovement.getServiceId()` and `VoidResult.getServiceId()` report the ids afterwards.

`RETRY` re-sends the failed step, `SKIP` leaves the movement standing and continues, `ABORT` stops the flow (already-reversed steps always stand — there is no compensating re-commit; a later `voidTransaction()` resumes at the first movement still standing). While a same-session void has this resume progress, `basket().clear()`, another `settle()`, and `end()` are refused. Without a handler the default policy applies: money-leg failures abort; loyalty failures are skipped when a money leg anchors the void, and abort when the loyalty movements are the substance of the void.

---

## Reversing a prior sale (OriginalSaleRecord)

Every movement of a completed sale can be voided from a fresh process — days later, long after the checkout session is gone — by persisting the references from the sale's `SettlementResult` and supplying them as an `OriginalSaleRecord`:

| Movement | Persist from `SettlementResult` | `OriginalSaleRecord.Builder` fields |
|---|---|---|
| Card payments | `getCardPayments()`: each one's `getPoiTransactionId()`, `getPoiTransactionTimestamp()`, `getAmount()`, `getPointRedemptionAmount()` | `addCardPayment(CardPaymentRecord)` / `cardPayments(list)`, in the order they were made |
| Points payments (implicit loyalty) | the `PAYMENT` entries of `getPointRedemptions()`: each one's `getPoiTransactionId()`, `getPoiTransactionTimestamp()`, `getAmount()` | `addPointRedemption(PointRedemptionRecord.payment(...))` / `pointRedemptions(list)`, in the order they were made |
| Stored value (gift card) leg | `getStoredValuePoiTransactionId()` / `getStoredValuePoiTransactionTimestamp()` | `storedValuePoiTransactionId` / `storedValuePoiTransactionTimestamp` |
| Rebate (coupons) | `getRebatePoiTransactionId()` / `getRebatePoiTransactionTimestamp()` | `rebatePoiTransactionId` / `rebatePoiTransactionTimestamp` |
| Redemption (points, explicit loyalty) | `getRedemptionPoiTransactionId()` / `getRedemptionPoiTransactionTimestamp()` / `getPointsMonetaryValue()` | `redemptionPoiTransactionId` / `redemptionPoiTransactionTimestamp` / `redemptionAmount`, or `addPointRedemption(PointRedemptionRecord.loyalty(...))` |
| Award | `getAwardPoiTransactionId()` / `getAwardPoiTransactionTimestamp()` | `awardPoiTransactionId` / `awardPoiTransactionTimestamp` |
| Member | `IdentifyResult.getMemberId()` (or POS records) | `memberId` |

`SettlementResult.toOriginalSaleRecord(memberId)` builds the record with every one of these references; persist that when you can. To rebuild it from your own storage:

```java
OriginalSaleRecord.Builder builder = OriginalSaleRecord.builder();
for (StoredCard card : stored.cards) {             // in the order they were charged
    builder.addCardPayment(CardPaymentRecord.builder()
            .poiTransactionId(card.txnId)
            .poiTransactionTimestamp(card.ts)
            .amount(card.amount)
            .build());
}
OriginalSaleRecord originalSale = builder
        .storedValuePoiTransactionId(stored.giftCardTxnId)
        .storedValuePoiTransactionTimestamp(stored.giftCardTs)
        .rebatePoiTransactionId(stored.rebateTxnId)
        .rebatePoiTransactionTimestamp(stored.rebateTs)
        .redemptionPoiTransactionId(stored.redemptionTxnId)
        .redemptionPoiTransactionTimestamp(stored.redemptionTs)
        .awardPoiTransactionId(stored.awardTxnId).awardPoiTransactionTimestamp(stored.awardTs)
        .memberId(stored.memberId)
        .build();

try (TerminalShopperSession session = TerminalShopperSession.builder()
        .client(client)
        .saleId("POS-LANE-3")
        .poiId("VictaLane-275839164")
        .currency("USD")
        .start()
        .get()) {
    session.voidTransaction(originalSale).execute();   // cards (newest first), gift card, redemption, rebate, award
}
```

A gift-card-only sale's record has no card payments: its payment is in the stored value fields only. Records persisted before card payment lists keep working, and one whose card reference equals its stored value reference (how a gift-card-only sale used to be recorded) is read as the stored value payment only and voided once: `cardPoiTransactionId` / `cardPoiTransactionTimestamp` on the builder record a single card payment (with no amount), and `getCardPoiTransactionId()` / `getCardPoiTransactionTimestamp()` return the first card payment's reference. Used together with the list, the single-card setters replace the first entry's reference.

Only the movements you supply references for are reversed: a sale with no card leg (rewards covered everything) is voided by its loyalty references alone, and the loyalty refunds are then strict rather than best-effort. The award is reversed only by its own reference; if `awardPoiTransactionId` was not persisted, no award reversal is sent. The same `ReversalFlow` decision handling applies as on `TerminalShopperSession`. If the record includes any POI transaction ID from this session's most recent settlement, the call is refused; use parameterless `voidTransaction()` so an in-progress partial void or prior refund cannot be bypassed.

If a prior-sale void partially fails after reversing one or more legs, retry that void on the same `TerminalShopperSession` instance. The reversed-movement progress is held in memory so the retry resumes at the first still-standing movement — with several card payments, at the first card payment not yet reversed; `end()` is refused until the void finishes because a new session created with the same `OriginalSaleRecord` has no memory of that progress and would send the full void sequence again.

### Item-based refunds in settlement

To refund specific items of a prior sale, add them to the checkout basket as return lines and settle with allocations chosen by the register. The allocations can split one return amount across card, the original stored value tender, store credit, external tender such as cash, points, and rebate restoration:

```java
try (TerminalShopperSession session = TerminalShopperSession.builder()
        .client(client)
        .saleId("POS-LANE-3")
        .poiId("VictaLane-275839164")
        .currency("USD")
        .start()
        .get()) {
    session.basket().addItem(BasketItem.returnItem(
            "KRK-CNDL-LRG-VAN", "Large Vanilla Candle", 1, new BigDecimal("24.99")));
    session.basket().addItem(BasketItem.sale(
            "KRK-FRAME-5X7-BLK", "5x7 Black Frame", 1, new BigDecimal("34.99")));

    session.settle(SettlementOptions.builder()
            .addRefund(RefundAllocation.card(
                    new BigDecimal("10.00"), originalSale))
            .addRefund(RefundAllocation.storedValue(
                    new BigDecimal("9.99"), originalSale))
            .addRefund(RefundAllocation.external(
                    new BigDecimal("5.00")))
            .build())
            .execute();
}
```

`RefundAllocation.card(amount, originalSale)` targets the record's card payment, so it needs a record with exactly one; with several it throws `IllegalArgumentException`. Point redemptions are not card payments. Refund one with `RefundAllocation.pointRedemption(amount, redemption)`, with a record from `originalSale.getPointRedemptions()` or rebuilt with `PointRedemptionRecord.loyalty(poiTransactionId, timestamp, amount, memberId)` or `PointRedemptionRecord.payment(poiTransactionId, timestamp, amount)` (persist `getSource()` to know which), or `pointRedemption(amount, originalSale)` when the record holds exactly one. The record's source decides the request: a points payment is refunded with a `PaymentRequest(Refund)`, and an explicit redemption with a `LoyaltyRequest` RedemptionRefund that carries the amount (`TotalAmount`). The terminal decides whether part of a redemption can be returned: it may refuse, which fails the allocation with nothing counted. The SDK checks every answer against the allocation. A terminal that returns another amount (an older terminal that reverses the whole redemption, or a program that returns all the points left once a refund passes the card part) has moved the points anyway: the settlement fails with `INVALID_STATE`, and the refund is committed for what the terminal reported. A loyalty refund whose answer reports no amount counts the allocation's, with a warning. A loyalty refund's movement also carries what the terminal reports about the redemption: `getPoints()` is the points it restored to the member (`pointsRestored`; points that expired since are not restored), and `getRemainingRefundableAmount()` what is still refundable on the redemption after it, zero once it is fully refunded. Either is `null` when the terminal does not report it. A void reports the same two on the explicit redemption's entry in `VoidResult.getPointRedemptionReversals()`, as `TenderMovement.getPointsRestored()` and `getRemainingRefundableAmount()`. Either kind counts in `getPointRedemptionRefundedAmount()` and `getLoyaltyRefundedAmount()`, not `getCardRefundedAmount()`. Points the terminal spent inside a card payment are refunded with that card (`RefundAllocation.card(...)`), which reports the points part the terminal returns. Pick the card payments to return to and add one `RefundAllocation.card(amount, poiTransactionId, timestamp)` for each:

```java
for (CardPaymentRecord card : originalSale.getCardPayments()) {
    options.addRefund(RefundAllocation.card(
            amountFor(card), card.getPoiTransactionId(), card.getPoiTransactionTimestamp()));
}
```

The basket is free-form — which items may be returned, and in what quantities, is the register's decision. Under the default `REFUND_THEN_CHARGE` option, the SDK verifies that allocation totals match the return value but does not decide how much should go to each tender type.

### Net settlement

Select `SettlementType.NET` to move only the difference between sale and return lines:

```java
session.basket().addItem(BasketItem.sale(
        "NEW-ITEM", "New item", 1, new BigDecimal("15.00")));
session.basket().addItem(BasketItem.returnItem(
        "RETURN-ITEM", "Return item", 1, new BigDecimal("40.00")));

Basket basket = session.basket().snapshot();
BigDecimal refund = basket.getRefundAmount(SettlementType.NET); // $40 - $15 = $25

SettlementOptions options = SettlementOptions.builder()
        .settlementType(SettlementType.NET)
        // The register chooses destinations totaling the $25 difference.
        .addRefund(RefundAllocation.card(
                refund.subtract(new BigDecimal("15.00")), originalSale))
        .addRefund(RefundAllocation.storedValue(
                new BigDecimal("15.00"), originalSale))
        .build();

session.settle(options).execute();
```

The amount is known before settlement: `Basket.getRefundAmount(SettlementType.NET)` returns the positive refund difference, or zero when the basket is payment-dominant or balanced. The same method with `REFUND_THEN_CHARGE` returns the full return value. Supply monetary allocations totaling exactly the amount returned for the selected mode. The register owns the split across original card, stored value, store credit, or external tender.

For terminal-backed refund allocations (`card`, `cardUnlinked`, `storedValue`), the SDK sends itemization on the first `PaymentRequest(Refund)` leg. A separate refund sends return-side magnitudes. A net refund sends the mixed basket with return lines positive and purchase lines negative, so the itemization sums to the refund difference. Additional terminal refund legs are amount-only because refund allocations are tender-level, not line-level; this keeps split refunds from duplicating receipt lines.

Use `RefundAllocation.storedValue(amount, originalSale)` when refunding back to the original stored value tender; the SDK sends a linked `PaymentRequest(Refund)` against the stored value leg's POI transaction reference and does not need the card number. Use `RefundAllocation.storeCredit(card, amount)` when the refund should be issued as store credit onto a supplied stored value card; the SDK sends a `StoredValueRequest(Load)`. Use `RefundAllocation.external(amount)` for register-managed refunds such as cash from the drawer; it counts toward the required allocation total, produces an `EXTERNAL_REFUND` movement, and sends no terminal request.

**Return and credit lines.** `BasketItem.returnItem(...)` represents merchandise coming back and is resolved through refund allocations. `BasketItem.credit(...)` represents register-originated value such as an offer or customer-service credit; it reduces the sale-side charge and never requires a refund allocation. Quantities and unit prices stay positive because the item type determines the sign. Credits cannot exceed the sale-side value because they do not create customer payouts. Under `REFUND_THEN_CHARGE`, the SDK refunds all returns and separately charges sales less credits; `NET` moves only the signed basket difference.

### Register discounts

Register-known discounts belong on the item and remain distinct from terminal-applied rebates:

```java
BasketItem discounted = BasketItem.sale("SKU-1", "Offer item", 1, new BigDecimal("20.00"))
        .withDiscount(BasketDiscount.offer(
                "OFFER-42", "Complimentary item", new BigDecimal("20.00")));
session.basket().addItem(discounted);

// Offers discovered after the item was rung can replace the line's discounts.
session.basket().setDiscountsBySku("SKU-1", List.of(
        BasketDiscount.offer("OFFER-43", "Member offer", new BigDecimal("5.00"))));
```

Discounts may reduce a line to exactly zero, never below zero. The basket exposes gross `originalTotal`, signed `discountTotal`, and post-discount `subtotal`; rate-based tax is calculated from the subtotal.

### Sell and fulfill a gift card

The basket owns the commercial line and `SettlementOptions` owns the card-specific terminal instruction. A stable reference joins them, so the face value has one source of truth:

```java
session.basket().addItem(BasketItem.sale(
        "GIFT-CARD", "Gift card", 1, new BigDecimal("50.00"))
        .withReference("gift-card-1"));

SettlementOptions options = SettlementOptions.builder()
        .addFulfillment(StoredValueLoad.activate(
                "gift-card-1", StoredValueCard.scanned("6006491260550218157")))
        .build();

SettlementResult result = session.settle(options)
        .onStoredValueLoaded(movement -> register.persist(movement))
        .get();
```

Settlement first funds the basket, then activates or reloads each supplied fulfillment. A fulfillment must target an existing referenced sale line with a positive original total, and a line can have at most one fulfillment. The basket does not otherwise classify gift-card products or require fulfillment; that decision belongs to the register. If fulfillment fails, committed loads and charge-side funding are unwound in reverse order. `SettlementResult.getStoredValueLoads()` carries persistable references; whole-sale voids reverse those loads before reversing their funding. A line discount can reduce the customer price, including to zero, while fulfillment still loads the line's original value.

To issue a merchant-funded gift card, offset the load line with a credit. The credit reduces the charge to zero but does not require a refund allocation; the fulfillment still loads the card's full face value:

```java
session.basket().addItem(BasketItem.sale(
        "GIFT-CARD", "Customer service gift card", 1, new BigDecimal("50.00"))
        .withReference("gift-card-1"));
session.basket().addItem(BasketItem.credit(
        "GOODWILL", "Customer service credit", 1, new BigDecimal("50.00")));

session.settle(SettlementOptions.builder()
        .addFulfillment(StoredValueLoad.activate(
                "gift-card-1", StoredValueCard.scanned("6006491260550218157")))
        .build()).execute();
```

---

## Stored value card operations

Beyond split-tender payment, the session covers the full gift card lifecycle (see the wire-level guides: [activate](./gift-card-activate.md), [load](./gift-card-load.md), [deactivate](./gift-card-deactivate.md), [balance](./gift-card-balance-inquiry.md)):

```java
StoredValueCard card = StoredValueCard.scanned("6006491260550218157").withProvider("givex");

session.storedValueBalance(card).onSuccess(b -> register.show(b.getBalance())).execute();
session.storedValueActivate(card, new BigDecimal("25.00")).execute();  // ZERO activates empty
session.storedValueLoad(card, new BigDecimal("10.00")).execute();
session.storedValueUnload(card, new BigDecimal("5.00")).execute();     // cash-out
session.storedValueDeactivate(card).execute();                         // permanent

// Reverse a prior stored value operation by its terminal reference
session.storedValueReverse(result.getPoiTransactionId(), result.getPoiTransactionTimestamp()).execute();
```

`storedValueReserve(...)` and `storedValueDuplicate(...)` complete the nexo verb set; provider support for reserve, duplicate, and deactivate varies — confirm with your stored value provider.

---

## Customer input and display

The session wraps the nexo input operations (see [Collect input](./input-request.md) for the underlying messages):

```java
session.requestDigitString("Enter your zip code").onSuccess(zip -> ...).execute();
session.requestDecimalString("Enter tip amount").onSuccess(tip -> ...).execute();
session.requestConfirmation("Print receipt?", ConfirmationOptions.withButtons("Print", "No thanks")).execute();
session.requestMenuEntry("Select tip", List.of("15%", "18%", "20%", "No tip")).execute();
session.requestSignature("Please sign below").onSuccess(sig -> ...).execute();
session.requestAmountConfirmation(basket.getGrandTotal(), "Confirm total").execute();
session.requestPinEntry(PinOptions.builder().timeout(Duration.ofSeconds(30)).build()).execute();
```

`updateDisplay(basket)` refreshes the itemised receipt manually; `updateDisplay(payload)` sends a custom [display payload](./display-helpers.md). Both are lazy `SessionResult<Void>`s like every other terminal operation — finish with `.execute()` (asynchronous) or `.executeSync()` — and a failure is delivered through the call's own `onError` (unlike automatic display refreshes, whose failures report through the builder's `onBackgroundError`):

```java
session.updateDisplay(DisplayPayloadHelper.standby("Welcome!"))
    .onError(e -> log.warn("display update failed: {}", e))
    .execute();
```

While an input prompt is awaiting a response, `updateInputDisplay(payload)` — safe from another thread, like `abort()` — replaces its display content (nexo `InputUpdate`). The device operations that used to sit alongside it — sound, printing, diagnostics, totals — live on [`Terminal`](#terminal-device--admin-operations-without-a-session), one call away via `session.terminal()`.

---

## External display

Setting an external display client routes all display/input calls (`updateDisplay`, `requestConfirmation`, etc.) to a separate screen driven by its own client, while payment, card read, and PIN entry still go to the terminal. The external display client runs on the machine the display is attached to (the register or another device).

```java
TerminalShopperSession session = TerminalShopperSession.builder()
    .client(client)
    .saleId("POS-LANE-3")
    .poiId("VictaLane-275839164")
    .externalDisplayClient(externalDisplayClient)
    .currency("USD")
    .storeLocation("STR-0142")
    .start()
    .get();

session.updateDisplay(basket).execute();            // goes to the external display
session.updateDisplay(promotionalPayload).execute();
```

---

## Terminal (device & admin operations without a session)

Diagnostics, totals, reconciliation, printing, and sound are SERVICE/DEVICE-class nexo messages that carry no session reference on the wire, so they don't need — or belong to — a session. They live on `Terminal`, which has no bracket: `build()` sends nothing, and `close()` sends nothing (it only stops the object accepting operations).

```java
Terminal terminal = Terminal.builder()
    .client(client)
    .saleId("POS-LANE-3")
    .poiId("VictaLane-275839164")
    .storeLocation("STR-0142")     // optional; the TotalsGroupID getTotals() filters by
    .callbackExecutor(uiExecutor)  // optional; same semantics as the session builders
    .build();                      // sends nothing

terminal.diagnose().onSuccess(d -> register.showStatus(d.getPoiStatus())).execute();
terminal.getTotals().onSuccess(t -> register.showTotals(t)).execute();      // running totals
terminal.reconcile().execute();                                             // closes the period
terminal.print(PrintPayload.text("THANK YOU")).execute();
terminal.playSound("chime-approved", 80).execute();
terminal.stopSound().execute();
```

Use it for a connectivity ping before the first checkout, end-of-day reconciliation with no customer present, or a receipt reprint after the session that took the payment has ended. Operations are lazy `SessionResult`s like everything else — nothing is sent until `execute()`/`executeSync()`/`get()`/`getOrNull()`.

Mid-checkout, `session.terminal()` returns a cached `Terminal` built from the session's client, identifiers, and callback executor. It is deliberately independent of the session: it has its own operation thread and exchange, so its operations don't queue behind an in-flight settlement (a connectivity check mid-settlement works), they keep working after `end()`, and `session.abort()` never targets them. Its `close()` likewise doesn't touch the session.

---

## Common entry points (cheat sheet)

Not the full API — just the methods you'll reach for most. Everything returning a `SessionResult` or `SettlementFlow` is lazy: finish the chain with `.execute()`, `.get()`, or `.getOrNull()`.

| Task | Call |
| --- | --- |
| Start a session | `TerminalShopperSession.builder()...start().get()` |
| End the session (terminal discards its data) | `session.end()` |
| Abandon an unrecoverable session | `session.forceEnd(reason)` |
| Prompt customer to identify | `session.identifyMember()` |
| POS-driven member lookup (no prompt) | `session.identifyMember(Member.idResolver().lookup(LookupType.PHONE, "..."))` |
| Attach a member the register knows | `session.member(Member.id("..."))`, `session.member(Member.idResolver().lookup(LookupType.ACCOUNT_NUMBER, "..."))`, `session.member(null)` |
| Current member (resolved or pending) | `session.member()` |
| Add / remove / update item | `session.basket().addItem(item)`, `.removeItemBySku(sku)`, `.updateItemQuantityBySku(sku, qty)` |
| Apply or clear line discounts | `session.basket().setDiscountsBySku(sku, discounts)` / `.setDiscounts(itemId, List.of())` |
| Batch edits, one display update | `session.basket().mutate(m -> ...)` |
| Set tax | `session.basket().setTaxRateBySku(...)`, `.setTaxAmountBySku(...)`, `.setTaxTotal(...)` |
| Basket snapshot | `session.basket().snapshot()` |
| Start another basket in the same session | `session.basket().clear()` |
| Register gift card for split tender | `session.setStoredValueCard(cardNumber)` |
| Keep a partial card approval and collect the rest | `settle().onPartialCardApproval(partial -> PartialApprovalDecision.anotherCard())` |
| Hear when the SDK reverses a card payment it reported | `settle().onCardChargeReversed(reversal -> ...)` (every step's reversals: `onMovement` with `isReversal()`) |
| Gift card lifecycle | `storedValueBalance / Activate / Load / Unload / Deactivate / Reverse` |
| Read card without charging | `session.acquireCard()` |
| Settle | `session.settle()` → `.beforeStep / .onRebatesRedeemed / .onPointsRedeemed / .onGiftCardPayment / .onCardRefunded / .onGiftCardRefunded / .onExternalRefunded / .onSuccess / .onError` → `.execute()` |
| Sync settle | `session.settle().get()` |
| Refund | `refund()`, `refund(amount)`, `refundUnlinked(amount)` |
| Item-based refund of a prior sale | `basket().addItem(BasketItem.returnItem(...))` + `session.settle(SettlementOptions.builder().addRefund(...).build())` |
| Register-originated credit | `basket().addItem(BasketItem.credit(...))` (reduces sales; no refund allocation) |
| Sell a gift card | referenced `BasketItem.sale(...).withReference(...)` + `SettlementOptions.builder().addFulfillment(StoredValueLoad.activate/reload(...))` |
| Void a completed txn | `session.voidTransaction()` or `session.voidTransaction(originalSaleRecord)` |
| Cancel in-progress op | `session.abort().execute()` (safe from any thread; overtakes the operation lane) |
| Refresh customer display manually | `session.updateDisplay(basket)` / `.updateDisplay(payload)` → `.execute()` |
| Observe automatic display failures | `builder.onBackgroundError(handler)` |
| Collect customer input | `requestConfirmation / requestDigitString / requestMenuEntry / ...` |
| Device & admin ops (no session needed) | `Terminal.builder()...build()` → `diagnose / getTotals / reconcile / print / playSound / stopSound` |
| Device & admin ops mid-checkout | `session.terminal().diagnose()` etc. |
| Drop to raw nexo | `session.getClient()` |

**Upsert:** `addItem` with a SKU already in the basket increments its quantity. Use `updateItemQuantityBySku` to set an absolute quantity.

---

## Next steps

- [Integration Guide](./integration.md) — the underlying client, certificates, and raw nexo messages.
- [ShopperSession Integration Guide](./shopper-session-integration.md) — the basket, member, context, and widget API shared with `ShopperSession`, and the RetailMedia widget.
- [Make a payment](./make-payment.md) — the wire-level payment exchange the session drives for you.
- [Identify a loyalty member](./loyalty-identify-member.md) — wire-level identification details.
- [Receipt helpers](./receipt-helpers.md) — working with the structured receipt data on results.
