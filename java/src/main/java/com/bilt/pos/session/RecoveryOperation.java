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

/** The half-done money operation an {@link AbandonedRecovery} hands over to the register. */
public enum RecoveryOperation {

  /**
   * A failed settlement whose abort could not reverse every committed movement. The standing
   * movements are the ones whose rollback failed.
   */
  SETTLEMENT_ROLLBACK,

  /**
   * A settlement with return lines that stopped after some of its refund allocations committed. The
   * committed refunds stand (a refund cannot be undone); the remaining allocations were not sent.
   */
  SETTLEMENT_REFUNDS,

  /** A void of the session's most recent payment that stopped part-way. */
  VOID,

  /** A void of a prior sale ({@code voidTransaction(OriginalSaleRecord)}) that stopped part-way. */
  PRIOR_SALE_VOID,

  /** A refund of the session's most recent payment that stopped part-way. */
  REFUND
}
