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

import com.bilt.pos.session.internal.ReversalMovement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The mutual-exclusion guards between refunds and voids of the session's most recent successful
 * sale. Money decides both directions:
 *
 * <ul>
 *   <li>once a refund has returned money ({@link #markRefunded}, raised the moment the tender
 *       refund completes, even if a later step aborts the flow), a void is refused — it would
 *       return the full amount on top of the refund;
 *   <li>once a void has reversed a money leg, refunds are refused until the void is finished — a
 *       refund against the reversed leg would be a double return. A reversed loyalty movement alone
 *       (e.g. the award, after a refund whose tender was skipped by decision) blocks nothing: the
 *       tender stays refundable, and the recorded progress keeps a void or a retried refund from
 *       re-crediting the award.
 * </ul>
 *
 * <p>{@link #refundedInFull(String)} is the full refund's resume state: the card payments a {@code
 * refund()} already refunded in full, so a retried full refund of a sale with several card payments
 * sends only the ones still standing, and a repeated one is refused instead of refunding twice.
 *
 * <p>{@link #reversedMovements()} is the current void attempt's resume state — the sale's movements
 * already reversed, fed to and updated by {@code ReversalManager.voidMovements}. It is cleared when
 * the void completes; the terminal, not the SDK, decides whether a later void is a duplicate.
 */
final class ReversalGuards {

  private final Set<ReversalMovement.Key> reversedMovements = ConcurrentHashMap.newKeySet();
  // in refund order, so a retry can restate what earlier attempts refunded
  private final Map<String, ReversedMovement> refundedInFull =
      Collections.synchronizedMap(new LinkedHashMap<>());
  private volatile boolean refundIssued;
  // the award reversal a refund flow made, as the register sees it
  private volatile ReversedMovement awardReversal;
  private final String subject;

  /**
   * @param subject the sale as the session names it in errors
   */
  ReversalGuards(String subject) {
    this.subject = subject;
  }

  /** The sale's movements already reversed, by a void or a refund's award reversal. */
  Set<ReversalMovement.Key> reversedMovements() {
    return reversedMovements;
  }

  /** Guards {@code voidTransaction()}: refused once a refund returned money. */
  void requireNotRefunded() {
    if (refundIssued) {
      throw new SessionException(
          new SessionError(
              SessionErrorCode.INVALID_STATE,
              "the "
                  + subject
                  + " was already refunded from this session; a void "
                  + "would return the full amount on top of the refund — use "
                  + "refund(amount) for further returns, or with several card "
                  + "payments, return lines and RefundAllocation.card(amount, "
                  + "poiTransactionId, timestamp) per card payment in settle()"));
    }
  }

  /** Guards {@code refund()}: refused while a void has a money leg reversed. */
  void requireNoReversedMoneyLeg() {
    if (hasReversed(ReversalStep.STORED_VALUE_LOAD)
        || hasReversed(ReversalStep.CARD)
        || hasReversed(ReversalStep.STORED_VALUE)) {
      throw new SessionException(
          new SessionError(
              SessionErrorCode.INVALID_STATE,
              "a void of this "
                  + subject
                  + " is partially complete; finish it "
                  + "with voidTransaction() — a refund cannot mix with a "
                  + "half-reversed sale"));
    }
  }

  /** A refund moved money; the sale can no longer be voided. */
  void markRefunded() {
    refundIssued = true;
  }

  /**
   * A full refund returned the card payment {@code refund} names; it must not be refunded again.
   */
  void markRefundedInFull(ReversedMovement refund) {
    refundedInFull.put(refund.getPoiTransactionId(), refund);
  }

  /** The card payments a full refund already returned, in the order they were refunded. */
  List<ReversedMovement> refundedInFull() {
    synchronized (refundedInFull) {
      return List.copyOf(refundedInFull.values());
    }
  }

  /** Whether a full refund already returned card payment {@code poiTransactionId}. */
  boolean refundedInFull(String poiTransactionId) {
    return refundedInFull.containsKey(poiTransactionId);
  }

  /** A new payment replaced the guarded sale and all of its reversal progress. */
  void reset() {
    refundIssued = false;
    reversedMovements.clear();
    refundedInFull.clear();
    awardReversal = null;
  }

  /** A completed void no longer needs in-memory resume progress. */
  void completeVoid() {
    reversedMovements.clear();
  }

  /** Whether a refund flow already reversed the award. */
  boolean awardReversed() {
    return hasReversed(ReversalStep.AWARD);
  }

  /** A refund flow reversed the award; nothing may re-credit it. */
  void markAwardReversed(ReversedMovement reversal) {
    awardReversal = reversal;
    reversedMovements.add(ReversalMovement.key(ReversalStep.AWARD, reversal.getPoiTransactionId()));
  }

  /** The award reversal a refund flow made, or {@code null}. */
  ReversedMovement awardReversal() {
    return awardReversal;
  }

  private boolean hasReversed(ReversalStep step) {
    for (ReversalMovement.Key movement : reversedMovements) {
      if (movement.getStep() == step) {
        return true;
      }
    }
    return false;
  }
}
