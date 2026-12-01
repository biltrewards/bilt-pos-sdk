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

import com.bilt.pos.session.settlement.OriginalSaleRecord;
import com.bilt.pos.session.settlement.RefundAllocation;
import com.bilt.pos.session.settlement.SettlementMovement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Immutable record of a half-done money operation the register took over: what already moved, and
 * what still stands. Produced by {@link ReversalDecision#ABANDON} in a void or refund (through
 * {@link ReversalFlow#onAbandoned} and {@link SessionException#getAbandonedRecovery()}), and by
 * {@link TerminalShopperSession#abandonRecovery()} for whatever recovery the session still holds.
 *
 * <p>Once handed over, the SDK keeps none of this progress and lifts the guards it placed: {@code
 * end()}, {@code basket().clear()} and {@code settle()} work again. Finishing the operation — in
 * this session or a later one — is the register's job, from this record: a void's or a failed
 * rollback's standing movements go into an {@link OriginalSaleRecord} for {@code
 * voidTransaction(originalSale)}, a refund's standing card payments into {@code
 * RefundAllocation.card(amount, poiTransactionId, timestamp)} allocations, and a settlement's
 * remaining refunds into a later {@code settle()} with the same return lines. The SDK cannot tell a
 * finished movement from a duplicate once the record is handed over.
 */
public final class AbandonedRecovery {

  private final RecoveryOperation operation;
  private final Instant abandonedAt;
  private final SessionError error;
  private final OriginalSaleRecord originalSale;
  private final List<ReversedMovement> reversedMovements;
  private final List<StandingMovement> standingMovements;
  private final List<SettlementMovement> committedRefunds;
  private final List<RefundAllocation> remainingRefunds;

  private AbandonedRecovery(Builder builder) {
    this.operation = Objects.requireNonNull(builder.operation, "operation");
    this.abandonedAt = Objects.requireNonNull(builder.abandonedAt, "abandonedAt");
    this.error = builder.error;
    this.originalSale = builder.originalSale;
    this.reversedMovements = copy(builder.reversedMovements, "reversedMovements");
    this.standingMovements = copy(builder.standingMovements, "standingMovements");
    this.committedRefunds = copy(builder.committedRefunds, "committedRefunds");
    this.remainingRefunds = copy(builder.remainingRefunds, "remainingRefunds");
  }

  private static <T> List<T> copy(List<T> list, String name) {
    return Collections.unmodifiableList(new ArrayList<>(Objects.requireNonNull(list, name)));
  }

  public static Builder builder() {
    return new Builder();
  }

  /** The operation that was left half-done. */
  public RecoveryOperation getOperation() {
    return operation;
  }

  /** When the SDK handed the operation over. */
  public Instant getAbandonedAt() {
    return abandonedAt;
  }

  /**
   * The failure that stopped the operation when the register abandoned it from {@code onError};
   * {@code null} when {@link TerminalShopperSession#abandonRecovery()} took it over afterwards.
   */
  public SessionError getError() {
    return error;
  }

  /**
   * The sale a {@link RecoveryOperation#VOID}, {@link RecoveryOperation#PRIOR_SALE_VOID} or linked
   * {@link RecoveryOperation#REFUND} was reversing; {@code null} for the other operations and for
   * an unlinked refund.
   */
  public OriginalSaleRecord getOriginalSale() {
    return originalSale;
  }

  /**
   * Movements already moved back: a void's reversed legs and a refund's refunded card payments,
   * across every attempt, and the movements a failed rollback did reverse. Empty for {@link
   * RecoveryOperation#SETTLEMENT_REFUNDS}.
   */
  public List<ReversedMovement> getReversedMovements() {
    return reversedMovements;
  }

  /**
   * Movements still standing that the operation was meant to move back. Empty for {@link
   * RecoveryOperation#SETTLEMENT_REFUNDS}, whose refunds move money forward; see {@link
   * #getRemainingRefunds()}.
   */
  public List<StandingMovement> getStandingMovements() {
    return standingMovements;
  }

  /**
   * The refund allocations a {@link RecoveryOperation#SETTLEMENT_REFUNDS} settlement committed, as
   * movements; they stand. Empty for the other operations.
   */
  public List<SettlementMovement> getCommittedRefunds() {
    return committedRefunds;
  }

  /**
   * The refund allocations a {@link RecoveryOperation#SETTLEMENT_REFUNDS} settlement had not sent
   * yet, in order: the one that failed first. Empty for the other operations.
   */
  public List<RefundAllocation> getRemainingRefunds() {
    return remainingRefunds;
  }

  @Override
  public String toString() {
    return "AbandonedRecovery["
        + operation
        + ": "
        + reversedMovements.size()
        + " reversed, "
        + standingMovements.size()
        + " standing, "
        + committedRefunds.size()
        + " committed refund(s), "
        + remainingRefunds.size()
        + " remaining refund(s)]";
  }

  /** Builder for {@link AbandonedRecovery}. */
  public static final class Builder {

    private RecoveryOperation operation;
    private Instant abandonedAt;
    private SessionError error;
    private OriginalSaleRecord originalSale;
    private List<ReversedMovement> reversedMovements = List.of();
    private List<StandingMovement> standingMovements = List.of();
    private List<SettlementMovement> committedRefunds = List.of();
    private List<RefundAllocation> remainingRefunds = List.of();

    private Builder() {}

    public Builder operation(RecoveryOperation operation) {
      this.operation = operation;
      return this;
    }

    public Builder abandonedAt(Instant abandonedAt) {
      this.abandonedAt = abandonedAt;
      return this;
    }

    public Builder error(SessionError error) {
      this.error = error;
      return this;
    }

    public Builder originalSale(OriginalSaleRecord originalSale) {
      this.originalSale = originalSale;
      return this;
    }

    public Builder reversedMovements(List<ReversedMovement> reversedMovements) {
      this.reversedMovements = reversedMovements;
      return this;
    }

    public Builder standingMovements(List<StandingMovement> standingMovements) {
      this.standingMovements = standingMovements;
      return this;
    }

    public Builder committedRefunds(List<SettlementMovement> committedRefunds) {
      this.committedRefunds = committedRefunds;
      return this;
    }

    public Builder remainingRefunds(List<RefundAllocation> remainingRefunds) {
      this.remainingRefunds = remainingRefunds;
      return this;
    }

    public AbandonedRecovery build() {
      return new AbandonedRecovery(this);
    }
  }
}
