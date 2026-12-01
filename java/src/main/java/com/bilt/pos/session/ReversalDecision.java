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

/**
 * How a reversal flow proceeds after one of its steps failed, returned by the handler registered
 * with {@link ReversalFlow#onError}.
 *
 * <p>Already-reversed steps always stand — there is no compensating re-commit. A step left standing
 * by {@link #SKIP} or {@link #ABORT} is retried by the next {@code voidTransaction()} on the same
 * session, which resumes at the first step still standing. {@link #ABANDON} instead hands the
 * half-done reversal to the register, which then finishes it on its own.
 */
public enum ReversalDecision {

  /** Re-send the failed step's request and continue from its outcome. */
  RETRY,

  /**
   * Leave this movement standing (the terminal may retry loyalty movements via store-and-forward)
   * and continue with the remaining steps. A void honors a skipped money leg the same way — the
   * remaining steps still run — but then fails as incomplete: a standing card or stored value leg
   * has no terminal-side retry, so the reversed movements stay recorded and a retried {@code
   * voidTransaction()} sends only the legs still standing. A refund flow's tender step may be
   * skipped outright: no money moves and the sale stays voidable.
   */
  SKIP,

  /**
   * Stop the flow. The failure is thrown, already-reversed steps stand, so the operation can be
   * retried. The resulting error's {@link SessionError#getReversedMovements()} identifies the
   * progress that must be persisted before resuming in another session.
   */
  ABORT,

  /**
   * Stop the flow and hand it over to the register. Always honoured, for any step. Nothing more is
   * sent; already-reversed steps stand. The flow fails with {@link SessionErrorCode#ABANDONED}, and
   * {@link ReversalFlow#onAbandoned} (and {@link SessionException#getAbandonedRecovery()}) receives
   * an {@link AbandonedRecovery} listing what was reversed and what still stands. The session drops
   * its progress for the operation and lifts the guards it placed, so {@code end()}, {@code
   * basket().clear()} and {@code settle()} work again. It also stops treating the sale as its own
   * to reverse: a later parameterless {@code voidTransaction()} or {@code refund()} of it is
   * refused, because without the progress it would reverse the reversed legs a second time. Finish
   * the reversal from the record, with {@code voidTransaction(OriginalSaleRecord)} or a {@code
   * settle()} with return lines and {@code RefundAllocation.card(amount, poiTransactionId,
   * timestamp)} allocations.
   */
  ABANDON
}
