/*
 *    ____  _ _ _
 *   | __ )(_) | |_
 *   |  _ \| | | __|
 *   | |_) | | | |_
 *   |____/|_|_|\__|
 *
 *   Bilt POS SDK
 */
package com.bilt.pos.session.basket;

import com.bilt.pos.nexo.model.TransactionIdentificationType;
import com.bilt.pos.session.settlement.SettlementType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * An immutable snapshot of the session's basket.
 *
 * <p>Basket mutators on {@code SessionBasket} return a fresh snapshot; instances never change and
 * can be held freely by register code.
 *
 * <p>The payment breakdown fields ({@code rebateTotal}, {@code pointDiscountTotal}, {@code
 * storedValueTotal}, {@code cardPaymentTotal}, {@code pointRedemptionTotal}, {@code
 * externalPaymentTotal}) are zero during cart-building and populated on the snapshots produced
 * during and after payment orchestration.
 */
public final class Basket {

  private static final int MONEY_SCALE = 2;

  private final String cartId;
  private final TransactionIdentificationType saleTransactionID;
  private final List<BasketLineItem> items;
  private final BigDecimal taxTotal;
  private final BigDecimal originalTotal;
  private final BigDecimal discountTotal;
  private final BigDecimal subtotal;
  private final BigDecimal grandTotal;
  private final BigDecimal rebateTotal;
  private final BigDecimal pointDiscountTotal;
  private final BigDecimal storedValueTotal;
  private final BigDecimal cardPaymentTotal;
  private final BigDecimal pointRedemptionTotal;
  private final BigDecimal externalPaymentTotal;
  private final Instant updatedAt;

  private Basket(Builder builder) {
    this.cartId = builder.cartId;
    this.saleTransactionID =
        builder.saleTransactionID == null
            ? TransactionIdentificationType.builder()
                .transactionID(UUID.randomUUID().toString())
                .timeStamp(Instant.now().toString())
                .build()
            : builder.saleTransactionID;
    this.items = Collections.unmodifiableList(new ArrayList<>(builder.items));
    this.taxTotal = builder.taxTotal != null ? builder.taxTotal : lineTaxTotal();
    this.originalTotal = builder.originalTotal;
    this.discountTotal = builder.discountTotal;
    this.subtotal =
        builder.subtotal == null
            ? builder.originalTotal.subtract(builder.discountTotal)
            : builder.subtotal;
    this.grandTotal = builder.grandTotal;
    this.rebateTotal = builder.rebateTotal;
    this.pointDiscountTotal = builder.pointDiscountTotal;
    this.storedValueTotal = builder.storedValueTotal;
    this.cardPaymentTotal = builder.cardPaymentTotal;
    this.pointRedemptionTotal = builder.pointRedemptionTotal;
    this.externalPaymentTotal = builder.externalPaymentTotal;
    this.updatedAt = builder.updatedAt;
  }

  /** Builder for SDK-internal construction of snapshots. */
  public static Builder builder() {
    return new Builder();
  }

  /** Stable identifier of this cart within the session. */
  public String getCartId() {
    return cartId;
  }

  /**
   * The sale transaction identity shared by every wire request of this basket's checkout —
   * identify, payment, loyalty, stored value, and their reversals all carry it so the sale reads as
   * one transaction end to end. Retries reuse it; a new basket mints a new one. Returns a copy: the
   * nexo model types are mutable, and mutating the shared instance would split the sale's records.
   */
  public TransactionIdentificationType getSaleTransactionID() {
    return TransactionIdentificationType.builder()
        .transactionID(saleTransactionID.getTransactionID())
        .timeStamp(saleTransactionID.getTimeStamp())
        .build();
  }

  /** Line items, in insertion order. Never {@code null}. */
  public List<BasketLineItem> getItems() {
    return items;
  }

  /**
   * Total tax across the basket. A basket built without one carries the sum of its lines' tax
   * amounts, so it is not read as an explicit zero override.
   */
  public BigDecimal getTaxTotal() {
    return taxTotal;
  }

  /** Signed gross item value before register discounts and tax. */
  public BigDecimal getOriginalTotal() {
    return originalTotal;
  }

  /** Signed total of register-applied line discounts. */
  public BigDecimal getDiscountTotal() {
    return discountTotal;
  }

  /** Signed item value after register discounts and before tax. */
  public BigDecimal getSubtotal() {
    return subtotal;
  }

  /** {@code subtotal + taxTotal}. */
  public BigDecimal getGrandTotal() {
    return grandTotal;
  }

  /** Total of committed rebates; populated during payment. */
  public BigDecimal getRebateTotal() {
    return rebateTotal;
  }

  /** Monetary value of redeemed points; populated during payment. */
  public BigDecimal getPointDiscountTotal() {
    return pointDiscountTotal;
  }

  /** Amount charged to a stored value card; populated during payment. */
  public BigDecimal getStoredValueTotal() {
    return storedValueTotal;
  }

  /**
   * Amount charged to payment cards; populated during payment. Points the terminal spent inside a
   * card payment are not part of it: see {@link #getPointRedemptionTotal()}.
   */
  public BigDecimal getCardPaymentTotal() {
    return cardPaymentTotal;
  }

  /**
   * Value of the points the terminal spent as payment (implicit loyalty: points payments and the
   * points part of card payments); populated during payment. It is a tender, like the card and
   * stored value totals. The explicit loyalty redemption reduces the basket instead: see {@link
   * #getPointDiscountTotal()}.
   */
  public BigDecimal getPointRedemptionTotal() {
    return pointRedemptionTotal;
  }

  /** Amount collected through register-managed tenders; populated during payment. */
  public BigDecimal getExternalPaymentTotal() {
    return externalPaymentTotal;
  }

  /** When this snapshot was produced. */
  public Instant getUpdatedAt() {
    return updatedAt;
  }

  /** The line with the given session-assigned item ID, or {@code null}. */
  public BasketLineItem getItem(String itemId) {
    for (BasketLineItem item : items) {
      if (item.getItemId().equals(itemId)) {
        return item;
      }
    }
    return null;
  }

  /** The line with the given register reference, or {@code null}. */
  public BasketLineItem getItemByReference(String reference) {
    Objects.requireNonNull(reference, "reference");
    for (BasketLineItem item : items) {
      if (reference.equals(item.getReference())) {
        return item;
      }
    }
    return null;
  }

  /**
   * The line with the given SKU, or {@code null}. When the SKU is present with multiple types, a
   * unique sale line is returned. If multiple sale lines exist, or multiple non-sale lines exist
   * without a sale line, the SKU is ambiguous and this method throws; use itemId or reference
   * instead.
   */
  public BasketLineItem getItemBySku(String sku) {
    Objects.requireNonNull(sku, "sku");
    BasketLineItem sale = null;
    BasketLineItem nonSale = null;
    boolean multipleNonSales = false;
    for (BasketLineItem item : items) {
      if (item.getSku().equals(sku)) {
        if (item.isSale()) {
          if (sale != null) {
            throw ambiguousSku(sku);
          }
          sale = item;
        } else if (nonSale == null) {
          nonSale = item;
        } else {
          multipleNonSales = true;
        }
      }
    }
    if (sale != null) {
      return sale;
    }
    if (multipleNonSales) {
      throw ambiguousSku(sku);
    }
    return nonSale;
  }

  /**
   * The line in this snapshot with the same identity as a line of another snapshot, or {@code
   * null}: the line with the same reference when {@code line} has one, otherwise the unreferenced
   * line with the same SKU and type. This is how the basket keys its lines, so it pairs lines
   * across snapshots for {@link BasketChange} and {@code SessionBasket.replace}.
   *
   * @throws IllegalArgumentException if more than one line here matches, which a session basket
   *     never produces but a register-built snapshot can
   */
  public BasketLineItem getCounterpart(BasketLineItem line) {
    Objects.requireNonNull(line, "line");
    return getCounterpart(line.getReference(), line.getSku(), line.getType());
  }

  /** The line a register item would upsert into under the {@link #getCounterpart} rules. */
  public BasketLineItem getCounterpart(BasketItem item) {
    Objects.requireNonNull(item, "item");
    return getCounterpart(item.getReference(), item.getSku(), item.getType());
  }

  /**
   * Every line under the key {@link #getCounterpart} matches it by, for diffing a whole basket in
   * one pass instead of a scan per line.
   *
   * @throws IllegalArgumentException if two lines share a key
   */
  Map<String, BasketLineItem> counterpartIndex() {
    Map<String, BasketLineItem> index = new HashMap<>();
    for (BasketLineItem item : items) {
      String reference = item.getReference();
      if (index.put(counterpartKey(reference, item.getSku(), item.getType()), item) != null) {
        throw reference != null ? ambiguousReference(reference) : ambiguousSku(item.getSku());
      }
    }
    return index;
  }

  /** The index key {@link #getCounterpart} would find {@code line} under. */
  static String counterpartKey(BasketLineItem line) {
    return counterpartKey(line.getReference(), line.getSku(), line.getType());
  }

  private static String counterpartKey(String reference, String sku, BasketItemType type) {
    return reference != null ? "reference\0" + reference : "sku\0" + sku + "\0" + type;
  }

  private BasketLineItem getCounterpart(String reference, String sku, BasketItemType type) {
    BasketLineItem match = null;
    for (BasketLineItem item : items) {
      boolean matches =
          reference != null
              ? reference.equals(item.getReference())
              : item.getReference() == null && item.getSku().equals(sku) && item.getType() == type;
      if (!matches) {
        continue;
      }
      if (match != null) {
        throw reference != null ? ambiguousReference(reference) : ambiguousSku(sku);
      }
      match = item;
    }
    return match;
  }

  private static IllegalArgumentException ambiguousSku(String sku) {
    return new IllegalArgumentException(
        "more than one basket item has SKU "
            + sku
            + "; use itemId or reference to address a specific line");
  }

  private static IllegalArgumentException ambiguousReference(String reference) {
    return new IllegalArgumentException("more than one basket item has reference " + reference);
  }

  public boolean isEmpty() {
    return items.isEmpty();
  }

  /** Number of lines (not total quantity). */
  public int getItemCount() {
    return items.size();
  }

  /** Whether the basket contains at least one sale line. */
  public boolean hasSaleLines() {
    return hasLines(BasketItemType.SALE);
  }

  /** Whether the basket contains at least one return line. */
  public boolean hasReturnLines() {
    return hasLines(BasketItemType.RETURN);
  }

  /** Whether the basket contains at least one register-originated credit line. */
  public boolean hasCreditLines() {
    return hasLines(BasketItemType.CREDIT);
  }

  /** Sale lines in this basket, with returns and register-originated credits removed. */
  public Basket salePortion() {
    if (!hasReturnLines() && !hasCreditLines()) {
      return this;
    }
    return filteredPortion(EnumSet.of(BasketItemType.SALE));
  }

  /**
   * The amount collected from the customer under separate settlement: sale lines reduced by
   * register-originated credits, with returns removed.
   */
  public Basket chargePortion() {
    if (!hasReturnLines()) {
      return this;
    }
    return filteredPortion(EnumSet.of(BasketItemType.SALE, BasketItemType.CREDIT));
  }

  /**
   * Merchandise return lines in this basket. Register-originated credits are available separately
   * through {@link #creditPortion()}.
   */
  public Basket returnPortion() {
    return filteredPortion(EnumSet.of(BasketItemType.RETURN));
  }

  /** Register-originated credits in this basket. */
  public Basket creditPortion() {
    return filteredPortion(EnumSet.of(BasketItemType.CREDIT));
  }

  /** Positive amount represented by all return lines. */
  public BigDecimal returnTotal() {
    return returnPortion().getGrandTotal().abs();
  }

  /**
   * Positive monetary refund allocation required by the selected settlement mode. {@link
   * SettlementType#REFUND_THEN_CHARGE} returns the full value of the return lines. {@link
   * SettlementType#NET} returns only a negative basket's refund difference, or zero when the charge
   * side covers it.
   */
  public BigDecimal getRefundAmount(SettlementType settlementType) {
    Objects.requireNonNull(settlementType, "settlementType");
    if (settlementType == SettlementType.NET) {
      return grandTotal.signum() < 0 ? grandTotal.abs() : BigDecimal.ZERO;
    }
    return returnTotal();
  }

  /**
   * Returns a full-basket snapshot whose sale and credit lines and payment breakdown totals come
   * from {@code settledChargePortion}, while this basket's return lines remain present. Used after
   * a separate settlement, where only the charge portion went through payment orchestration but the
   * final result still needs to describe the whole register basket.
   */
  public Basket withSettledChargePortion(Basket settledChargePortion) {
    Objects.requireNonNull(settledChargePortion, "settledChargePortion");
    if (!hasReturnLines()) {
      return settledChargePortion;
    }
    List<BasketLineItem> mergedItems = new ArrayList<>();
    for (BasketLineItem line : items) {
      BasketLineItem settledLine = settledChargePortion.getItem(line.getItemId());
      mergedItems.add(settledLine != null ? settledLine : line);
    }
    Basket returns = returnPortion();
    BigDecimal mergedOriginalTotal =
        settledChargePortion.getOriginalTotal().add(returns.getOriginalTotal());
    BigDecimal mergedDiscountTotal =
        settledChargePortion.getDiscountTotal().add(returns.getDiscountTotal());
    BigDecimal mergedSubtotal = settledChargePortion.getSubtotal().add(returns.getSubtotal());
    BigDecimal mergedTaxTotal = settledChargePortion.getTaxTotal().add(returns.getTaxTotal());
    return Basket.builder()
        .cartId(cartId)
        .saleTransactionID(saleTransactionID)
        .items(mergedItems)
        .originalTotal(mergedOriginalTotal)
        .discountTotal(mergedDiscountTotal)
        .subtotal(mergedSubtotal)
        .taxTotal(mergedTaxTotal)
        .grandTotal(mergedSubtotal.add(mergedTaxTotal))
        .rebateTotal(settledChargePortion.getRebateTotal())
        .pointDiscountTotal(settledChargePortion.getPointDiscountTotal())
        .storedValueTotal(settledChargePortion.getStoredValueTotal())
        .cardPaymentTotal(settledChargePortion.getCardPaymentTotal())
        .pointRedemptionTotal(settledChargePortion.getPointRedemptionTotal())
        .externalPaymentTotal(settledChargePortion.getExternalPaymentTotal())
        .build();
  }

  private Basket filteredPortion(Set<BasketItemType> types) {
    List<BasketLineItem> filteredItems = new ArrayList<>();
    BigDecimal filteredOriginalTotal = BigDecimal.ZERO;
    BigDecimal filteredDiscountTotal = BigDecimal.ZERO;
    BigDecimal filteredSubtotal = BigDecimal.ZERO;
    BigDecimal filteredLineTaxTotal = BigDecimal.ZERO;
    for (BasketLineItem line : items) {
      if (types.contains(line.getType())) {
        filteredItems.add(line);
        filteredOriginalTotal = filteredOriginalTotal.add(line.getOriginalTotal());
        filteredDiscountTotal = filteredDiscountTotal.add(line.getDiscountTotal());
        filteredSubtotal = filteredSubtotal.add(line.getSubtotal());
        filteredLineTaxTotal = filteredLineTaxTotal.add(line.getTaxAmount());
      }
    }
    BigDecimal filteredTaxTotal =
        filteredTaxTotal(types, filteredLineTaxTotal, !filteredItems.isEmpty());
    return Basket.builder()
        .cartId(cartId)
        .saleTransactionID(saleTransactionID)
        .items(filteredItems)
        .originalTotal(filteredOriginalTotal)
        .discountTotal(filteredDiscountTotal)
        .subtotal(filteredSubtotal)
        .taxTotal(filteredTaxTotal)
        .grandTotal(filteredSubtotal.add(filteredTaxTotal))
        .updatedAt(updatedAt)
        .build();
  }

  private BigDecimal filteredTaxTotal(
      Set<BasketItemType> types, BigDecimal filteredLineTaxTotal, boolean hasFilteredItems) {
    if (!hasFilteredItems) {
      return BigDecimal.ZERO;
    }
    if (taxTotal.compareTo(lineTaxTotal()) == 0) {
      return filteredLineTaxTotal;
    }
    if (typesCoverBasket(types)) {
      return taxTotal;
    }

    // A basket-level override supersedes item tax, so splitting the
    // basket must preserve that override instead of falling back to
    // per-line taxes. Treat it as net basket tax and split by signed
    // subtotals; the refund side therefore receives a negative share.
    if (subtotal.compareTo(BigDecimal.ZERO) == 0) {
      return types.contains(BasketItemType.SALE) ? taxTotal : BigDecimal.ZERO;
    }
    BigDecimal filteredSubtotal = BigDecimal.ZERO;
    for (BasketItemType type : types) {
      filteredSubtotal = filteredSubtotal.add(subtotal(type));
    }
    return taxTotal.multiply(filteredSubtotal).divide(subtotal, MONEY_SCALE, RoundingMode.HALF_UP);
  }

  private boolean typesCoverBasket(Set<BasketItemType> types) {
    for (BasketLineItem line : items) {
      if (!types.contains(line.getType())) {
        return false;
      }
    }
    return true;
  }

  private BigDecimal lineTaxTotal() {
    BigDecimal total = BigDecimal.ZERO;
    for (BasketLineItem line : items) {
      total = total.add(line.getTaxAmount());
    }
    return total;
  }

  private BigDecimal subtotal(BasketItemType type) {
    BigDecimal total = BigDecimal.ZERO;
    for (BasketLineItem line : items) {
      if (line.getType() == type) {
        total = total.add(line.getSubtotal());
      }
    }
    return total;
  }

  private boolean hasLines(BasketItemType type) {
    for (BasketLineItem line : items) {
      if (line.getType() == type) {
        return true;
      }
    }
    return false;
  }

  /** Builder for {@link Basket}. Intended for SDK use. */
  public static final class Builder {

    private String cartId;
    private TransactionIdentificationType saleTransactionID;
    private List<BasketLineItem> items = new ArrayList<>();
    private BigDecimal taxTotal;
    private BigDecimal originalTotal = BigDecimal.ZERO;
    private BigDecimal discountTotal = BigDecimal.ZERO;
    private BigDecimal subtotal;
    private BigDecimal grandTotal = BigDecimal.ZERO;
    private BigDecimal rebateTotal = BigDecimal.ZERO;
    private BigDecimal pointDiscountTotal = BigDecimal.ZERO;
    private BigDecimal storedValueTotal = BigDecimal.ZERO;
    private BigDecimal cardPaymentTotal = BigDecimal.ZERO;
    private BigDecimal pointRedemptionTotal = BigDecimal.ZERO;
    private BigDecimal externalPaymentTotal = BigDecimal.ZERO;
    private Instant updatedAt = Instant.now();

    private Builder() {}

    public Builder cartId(String cartId) {
      this.cartId = cartId;
      return this;
    }

    public Builder saleTransactionID(TransactionIdentificationType saleTransactionID) {
      this.saleTransactionID = saleTransactionID;
      return this;
    }

    public Builder items(List<BasketLineItem> items) {
      this.items = items;
      return this;
    }

    public Builder taxTotal(BigDecimal taxTotal) {
      this.taxTotal = taxTotal;
      return this;
    }

    public Builder originalTotal(BigDecimal originalTotal) {
      this.originalTotal = originalTotal;
      return this;
    }

    public Builder discountTotal(BigDecimal discountTotal) {
      this.discountTotal = discountTotal;
      return this;
    }

    public Builder subtotal(BigDecimal subtotal) {
      this.subtotal = subtotal;
      return this;
    }

    public Builder grandTotal(BigDecimal grandTotal) {
      this.grandTotal = grandTotal;
      return this;
    }

    public Builder rebateTotal(BigDecimal rebateTotal) {
      this.rebateTotal = rebateTotal;
      return this;
    }

    public Builder pointDiscountTotal(BigDecimal pointDiscountTotal) {
      this.pointDiscountTotal = pointDiscountTotal;
      return this;
    }

    public Builder storedValueTotal(BigDecimal storedValueTotal) {
      this.storedValueTotal = storedValueTotal;
      return this;
    }

    public Builder cardPaymentTotal(BigDecimal cardPaymentTotal) {
      this.cardPaymentTotal = cardPaymentTotal;
      return this;
    }

    public Builder pointRedemptionTotal(BigDecimal pointRedemptionTotal) {
      this.pointRedemptionTotal = pointRedemptionTotal;
      return this;
    }

    public Builder externalPaymentTotal(BigDecimal externalPaymentTotal) {
      this.externalPaymentTotal = externalPaymentTotal;
      return this;
    }

    public Builder updatedAt(Instant updatedAt) {
      this.updatedAt = updatedAt;
      return this;
    }

    public Basket build() {
      return new Basket(this);
    }
  }
}
