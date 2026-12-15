/*
 *    ____  _ _ _
 *   | __ )(_) | |_
 *   |  _ \| | | __|
 *   | |_) | | | |_
 *   |____/|_|_|\__|
 *
 *   Bilt POS SDK
 *
 *   Internal API — subject to change without notice.
 */
package com.bilt.pos.session.internal;

import com.bilt.pos.nexo.model.MessageCategoryType;
import com.bilt.pos.nexo.model.Response;
import com.bilt.pos.nexo.model.ResultType;
import com.bilt.pos.nexo.model.SaleData;
import com.bilt.pos.nexo.model.SaleToPOIRequest;
import com.bilt.pos.nexo.model.SaleToPOIResponse;
import com.bilt.pos.nexo.model.TransactionIdentificationType;
import com.bilt.pos.session.SessionError;
import com.bilt.pos.session.SessionErrorCode;
import com.bilt.pos.session.SessionException;
import java.util.function.Supplier;

/**
 * Sends one logical request as nexo §4.7.5.2 and §4.7.5.4 ask of the Sale: a request sent with no
 * answer is resolved by {@code TransactionStatus}, and a new {@code ServiceID} is minted for it
 * only once the terminal reports the original not found. The terminal takes a new {@code ServiceID}
 * as a new operation, so resending a refund or reversal whose answer was lost could move money
 * twice.
 *
 * <p>Use one instance per logical request, across its retries. When the status exchange fails too,
 * the request stays unresolved: {@link #serviceId} keeps returning its {@code ServiceID}, and
 * {@link #send} asks {@code TransactionStatus} for it again instead of sending it.
 */
public final class ResolvingSender {

  private final NexoExchange exchange;
  private String unresolvedServiceId;
  private SessionException lostAnswer;

  public ResolvingSender(NexoExchange exchange) {
    this.exchange = exchange;
  }

  /**
   * Whether a failure with no response received leaves the request's outcome unknown: the request
   * may have reached the terminal and run.
   */
  static boolean answerLost(SessionError error) {
    return error.getCode() == SessionErrorCode.NETWORK
        || error.getCode() == SessionErrorCode.TIMEOUT
        || error.getCode() == SessionErrorCode.TERMINAL_ERROR;
  }

  /** Whether the last request was sent and its outcome is still unknown. */
  public boolean unresolved() {
    return unresolvedServiceId != null;
  }

  /** The {@code ServiceID} to send under: the unresolved request's, else a fresh one from mint. */
  public String serviceId(Supplier<String> mint) {
    return unresolvedServiceId != null ? unresolvedServiceId : mint.get();
  }

  /**
   * Sends {@code request} and returns its response, or the terminal's repeated response when its
   * answer was lost or refused as a "Repeated Message" ({@code MessageFormat}, which may hide a
   * request already processed); for the unresolved request, asks {@code TransactionStatus} without
   * sending it. The terminal reporting it not found throws the original failure, now definitive.
   *
   * @throws SessionException when the request failed, or its outcome is still unknown
   */
  public SaleToPOIResponse send(MessageCategoryType category, SaleToPOIRequest request) {
    String serviceId = request.getMessageHeader().getServiceID();
    if (!serviceId.equals(unresolvedServiceId)) {
      try {
        SaleToPOIResponse response = exchange.sendExpectingBody(category, request);
        Response result = result(category, response);
        if (result == null
            || result.getResult() != ResultType.FAILURE
            || !NexoExchange.isMessageFormatRefusal(NexoExchange.toError(category, result))) {
          return response;
        }
        lostAnswer = new SessionException(NexoExchange.toError(category, result));
      } catch (SessionException e) {
        if (!answerLost(e.getError())) {
          throw e;
        }
        lostAnswer = e;
      }
      unresolvedServiceId = serviceId;
    }
    SaleToPOIResponse recovered;
    try {
      recovered =
          exchange.recoverByTransactionStatus(serviceId, category, saleTransaction(request));
    } catch (SessionException statusFailure) {
      throw new SessionException(
          Wire.annotated(
              statusFailure.getError(),
              "could not resolve "
                  + category.toValue()
                  + " request "
                  + serviceId
                  + ", its outcome is unknown: "
                  + statusFailure.getError().getMessage(),
              statusFailure));
    }
    SessionException lost = lostAnswer;
    unresolvedServiceId = null;
    lostAnswer = null;
    if (recovered == null) {
      throw new SessionException(
          Wire.annotated(
              lost.getError(),
              lost.getError().getMessage()
                  + "; TransactionStatus reports "
                  + category.toValue()
                  + " request "
                  + serviceId
                  + " not found, so it did not run",
              lost));
    }
    return recovered;
  }

  /** The in-body result of a {@code category} response, or {@code null} without one. */
  private static Response result(MessageCategoryType category, SaleToPOIResponse response) {
    switch (category) {
      case PAYMENT:
        return response.getPaymentResponse() == null
            ? null
            : response.getPaymentResponse().getResponse();
      case LOYALTY:
        return response.getLoyaltyResponse() == null
            ? null
            : response.getLoyaltyResponse().getResponse();
      case STORED_VALUE:
        return response.getStoredValueResponse() == null
            ? null
            : response.getStoredValueResponse().getResponse();
      case REVERSAL:
        return response.getReversalResponse() == null
            ? null
            : response.getReversalResponse().getResponse();
      default:
        return null;
    }
  }

  /** The request's {@code SaleData.SaleTransactionID}, or {@code null} without one. */
  private static TransactionIdentificationType saleTransaction(SaleToPOIRequest request) {
    SaleData saleData =
        request.getPaymentRequest() != null
            ? request.getPaymentRequest().getSaleData()
            : request.getLoyaltyRequest() != null
                ? request.getLoyaltyRequest().getSaleData()
                : request.getStoredValueRequest() != null
                    ? request.getStoredValueRequest().getSaleData()
                    : request.getReversalRequest() != null
                        ? request.getReversalRequest().getSaleData()
                        : null;
    return saleData == null ? null : saleData.getSaleTransactionID();
  }
}
