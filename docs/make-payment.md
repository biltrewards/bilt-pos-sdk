---
---

# Make a payment

Make an in-person card payment on a Bilt-connected terminal.

When your POS app initiates a payment request, it is routed to the terminal, which prompts the shopper to present their card and verify the payment. The terminal then sends the payment to Adyen for processing and your integration receives the result.

---

## Before you begin

Make sure you have:

1. Ordered a terminal and boarded it to a store.
2. Read and understood the [Integration Guide](./integration.md).

---

## Make a payment request

To initiate a card payment, send a Terminal API request from your POS app. The terminal will then prompt the shopper to swipe, insert, or tap their card and, if required, enter their PIN or signature.

1. Send a Terminal API payment request with the following `MessageHeader` fields:

    - **`ProtocolVersion`** — `3.0`
    - **`MessageClass`** — `Service`
    - **`MessageCategory`** — `Payment`
    - **`MessageType`** — `Request`
    - **`ServiceID`** — Unique ID, 1–10 alphanumeric characters, unique within 48 hours per terminal.
    - **`SaleID`** — Your POS system identifier.
    - **`POIID`** — Target terminal ID, format: `[model]-[serial]`.

   And the following `PaymentRequest` fields:

    - **`SaleData.SaleTransactionID.TransactionID`** — Your reference for this payment. We recommend using a unique value per transaction. This appears as the merchant reference in reports.
    - **`SaleData.SaleTransactionID.TimeStamp`** — Date and time of the request in UTC format.
    - **`PaymentTransaction.AmountsReq.Currency`** — The transaction currency code (e.g. `USD`).
    - **`PaymentTransaction.AmountsReq.RequestedAmount`** — The final transaction amount.

   Example request:

   ```json
   {
     "SaleToPOIRequest": {
       "MessageHeader": {
         "ProtocolVersion": "3.0",
         "MessageClass": "Service",
         "MessageCategory": "Payment",
         "MessageType": "Request",
         "ServiceID": "SVC-00842",
         "SaleID": "BiltPOS-Lane3",
         "POIID": "VictaLane-275839164"
       },
       "PaymentRequest": {
         "SaleData": {
           "SaleTransactionID": {
             "TransactionID": "TXN-20260302-00391",
             "TimeStamp": "2026-03-02T14:35:00+00:00"
           }
         },
         "PaymentTransaction": {
           "AmountsReq": {
             "Currency": "USD",
             "RequestedAmount": 94.50
           }
         }
       }
     }
   }
   ```

2. The request is routed to the terminal. The shopper presents their card and verifies the payment.

3. Once the shopper interaction is complete, the payment is sent to Adyen for processing and your integration receives the result.

---

## Split payments

To pay one sale with several cards, send one payment request per card. The first is a normal payment request. Every later one is a split payment, and adds:

- **`PaymentData.SplitPaymentFlag`** — `true`.
- **`PaymentData.PaymentType`** — `Normal`. Split payments can't be another payment type.
- **`PaymentTransaction.AmountsReq.PaidAmount`** — The sum already authorized by the earlier payment requests of this sale (gift card and card payments). Required when `SplitPaymentFlag` is set.
- **`PaymentTransaction.AmountsReq.RequestedAmount`** — This payment's share, not the sale total.

Every payment request of the sale uses the **same `SaleData.SaleTransactionID`**, the first payment's, and a new `ServiceID`. Each may carry the whole basket as `SaleItem`s.

Example second payment, after $20 on the first card of a $94.50 sale:

```json
{
  "SaleToPOIRequest": {
    "MessageHeader": {
      "ProtocolVersion": "3.0",
      "MessageClass": "Service",
      "MessageCategory": "Payment",
      "MessageType": "Request",
      "ServiceID": "SVC-00843",
      "SaleID": "BiltPOS-Lane3",
      "POIID": "VictaLane-275839164"
    },
    "PaymentRequest": {
      "SaleData": {
        "SaleTransactionID": {
          "TransactionID": "TXN-20260302-00391",
          "TimeStamp": "2026-03-02T14:35:00+00:00"
        }
      },
      "PaymentTransaction": {
        "AmountsReq": {
          "Currency": "USD",
          "RequestedAmount": 74.50,
          "PaidAmount": 20.00
        }
      },
      "PaymentData": {
        "PaymentType": "Normal",
        "SplitPaymentFlag": true
      }
    }
  }
}
```

With the Java SDK, `SettlementOptions.cardPayments(...)` sends these for you: see [split card payments](./checkout-session-integration.md#variant-split-card-payments).

### Points inside a payment

With implicit loyalty, the terminal can pay part or all of a payment with the member's Bilt Rewards points. nexo has no field for points spent inside a payment, so the terminal reports them in `AdditionalResponse` as **`pointRedemptionAmount`**: the value of the points, in the payment's currency with two decimals. `AuthorizedAmount` still includes the points, so the card paid `AuthorizedAmount − pointRedemptionAmount`. The key is absent when no points were spent; treat a response without it as all card.

- **Multi-tender on (the default):** the terminal answers the points as a payment of their own, a `Result=Partial` response with `pointRedemptionAmount` equal to `AuthorizedAmount` and no card, acquirer data or receipt. Its `POITransactionID` references the points for a later void or refund. Collect the rest with split payments, as above: `PaidAmount` includes the points.
- **Multi-tender off:** one payment covers points and card. `pointRedemptionAmount` is the points part of `AuthorizedAmount`.

A reversal or refund of such a payment reports what went back as points the same way, when the terminal knows it. With the Java SDK, see [point redemptions](./checkout-session-integration.md#point-redemptions-explicit-and-implicit-loyalty).

---

## Payment response

The result is returned in the API response. The main payment result is in `PaymentResponse.Response.Result`.

### Successful payment

When a payment succeeds:

- The terminal display shows that the transaction is approved.
- Your integration receives a result containing:

    - **`POIData.POITransactionID.TransactionID`** — the transaction identifier.
    - **`PaymentResponse.Response.Result`** — `Success`. Other possible values are `Partial` for a successful partial payment, or `Failure` for a declined payment.
    - **`PaymentResponse.Response.AdditionalResponse`** — URL-encoded key-value pairs containing additional transaction data. See [AdditionalResponse fields](#additionalresponse-fields) below.
    - **`PaymentReceipt`** — receipt data in XML format containing HTML, plain text, and structured fields. See [Receipt format](./receipt-format.md) for details.

  Example response:

  ```json
  {
    "SaleToPOIResponse": {
      "MessageHeader": {
        "ProtocolVersion": "3.0",
        "MessageClass": "Service",
        "MessageCategory": "Payment",
        "MessageType": "Response",
        "ServiceID": "SVC-00842",
        "SaleID": "BiltPOS-Lane3",
        "POIID": "VictaLane-275839164"
      },
      "PaymentResponse": {
        "Response": {
          "Result": "Success",
          "AdditionalResponse": "tidUsed=VictaLane-275839164&..."
        },
        "POIData": {
          "POITransactionID": {
            "TransactionID": "4rKV001726384910000.AJ7F2M9KR43TPQB8",
            "TimeStamp": "2026-03-02T14:35:12+00:00"
          }
        },
        "PaymentResult": {
          "PaymentType": "Normal",
          "AmountsResp": {
            "Currency": "USD",
            "AuthorizedAmount": 94.50
          }
        }
      }
    }
  }
  ```

The `PaymentResult` includes `PaymentInstrumentData.CardData.PaymentBrand`, which identifies the card network used. See [Payment brands](./payment-brands.md) for the full list of possible values.

You can also view the payment details in the Bilt dashboard under **Transactions > Payments**.

### Failed payment

When a payment fails, the result includes `Result: Failure` along with information on why it failed.

- The terminal display shows **Declined**.
- Your integration receives a result containing:

    - **`POIData.POITransactionID.TransactionID`** — the transaction identifier for the failed attempt.
    - **`PaymentResponse.Response.Result`** — `Failure`.
    - **`PaymentResponse.Response.ErrorCondition`** — the reason for failure. For example, `Refused` means the card issuer declined the transaction; `Cancel` means the transaction was cancelled on the terminal.

  Example response:

  ```json
  {
    "SaleToPOIResponse": {
      "MessageHeader": {
        "ProtocolVersion": "3.0",
        "MessageClass": "Device",
        "MessageCategory": "Payment",
        "MessageType": "Response",
        "ServiceID": "SVC-00842",
        "SaleID": "BiltPOS-Lane3",
        "POIID": "VictaLane-275839164"
      },
      "PaymentResponse": {
        "Response": {
          "Result": "Failure",
          "ErrorCondition": "Refusal",
          "AdditionalResponse": "Transaction declined."
        },
        "POIData": {
          "POITransactionID": {
            "TransactionID": "0f17480f-e013-4714-9508-f9681fd5ba8d",
            "TimeStamp": "2026-03-03T19:12:53-05:00"
          }
        },
        "SaleData": {
          "SaleTransactionID": {
            "TransactionID": "c6b793da-d0d6-4119-965e-c8bf3f692501",
            "TimeStamp": "2026-03-03T19:12:52.533469-05:00"
          }
        },
        "PaymentResult": {},
        "PaymentReceipt": [
          {
            "DocumentQualifier": "SaleReceipt",
            "OutputContent": {
              "OutputFormat": "XHTML",
              "OutputXHTML": "<?xml version=\"1.0\" encoding=\"UTF-8\"?><r:receipt xmlns:r=\"urn:bilt:receipt:v1\" type=\"MERCHANT\" version=\"1.0\"><r:htmlReceipt>...</r:htmlReceipt><r:plainTextReceipt>...</r:plainTextReceipt><r:receiptData>...</r:receiptData></r:receipt>"
            }
          },
          {
            "DocumentQualifier": "CustomerReceipt",
            "OutputContent": {
              "OutputFormat": "XHTML",
              "OutputXHTML": "<?xml version=\"1.0\" encoding=\"UTF-8\"?><r:receipt xmlns:r=\"urn:bilt:receipt:v1\" type=\"CUSTOMER\" version=\"1.0\"><r:htmlReceipt>...</r:htmlReceipt><r:plainTextReceipt>...</r:plainTextReceipt><r:receiptData>...</r:receiptData></r:receipt>"
            }
          }
        ]
      }
    }
  }
  ```

For a full list of failure reasons and what they mean, see [Refusal reasons](./refusal-reasons.md). For general guidance on handling failed requests, see [Handle responses](./error-scenarios.md).
> **Testing tip:** while building a test integration you can simulate a declined payment by setting the last three digits of `RequestedAmount` to `123` — for example `41.23` or `101.23`.

---

## AdditionalResponse fields

The `AdditionalResponse` field contains URL-encoded key-value pairs with additional transaction data. Parse it by splitting on `&` and then on `=` for each pair.

| Field | Description | Example values |
|-------|-------------|----------------|
| `authorizationResult` | The authorization result from the payment processor. | `Approved`, `Declined`, `PartialApproval` |
| `accountType` | The card account type used for the transaction. Useful for determining if a credit or debit card was used. | `CREDIT`, `DEBIT`, `PINLESS_DEBIT`, `PLCC`, `ALTERNATE_TYPE` |
| `currentBalance` | For stored value cards, the remaining balance after the transaction. | `45.00` |
| `pointRedemptionAmount` | The part of `AuthorizedAmount` the terminal paid with the member's points (implicit loyalty); absent when none. Equal to `AuthorizedAmount` for a payment points paid in full. See [Points inside a payment](#points-inside-a-payment). | `40.00` |
| `signatureBase64` | Base64-encoded signature image if the transaction required signature capture. | `iVBORw0KGgoAAAANSUhEUgAA...` |
| `failureReason` | Human-readable description of why the transaction failed (only present on failures). | `Card declined`, `Insufficient funds` |

Example parsing in JavaScript:

```javascript
const additionalResponse = "authorizationResult=Approved&accountType=CREDIT";
const params = new URLSearchParams(additionalResponse);
const accountType = params.get("accountType"); // "CREDIT"
```

---

## Next steps

- [Cancel, reverse, or refund a payment](./undo-payment.md) — cancel, void, or refund a payment.
- [Verify payment status](./verify-transaction-status.md) — verify the status of a transaction when you don't receive a result, for example due to a connection issue. We strongly recommend implementing this to avoid unnecessary refunds or duplicate payments.
- [Cancel a payment](./cancel-payment.md) — abort a payment while it is in progress.
