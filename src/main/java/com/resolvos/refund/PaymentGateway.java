package com.resolvos.refund;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Pays refunds. A real implementation must treat calls with the same idempotency key as one
 * payment: after a crash or timeout the call is repeated with the same key and amount.
 */
public interface PaymentGateway {

    enum Outcome {
        /** The money was sent. */
        SUCCEEDED,
        /** The gateway definitively refused; no money was or will be sent. */
        DECLINED,
        /** Accepted but not final, or not known. The money may have been sent. */
        PENDING
    }

    record PaymentResult(Outcome outcome, String gatewayRef, String errorMessage) {
        public static PaymentResult success(String gatewayRef) {
            return new PaymentResult(Outcome.SUCCEEDED, gatewayRef, null);
        }

        public static PaymentResult failure(String errorMessage) {
            return new PaymentResult(Outcome.DECLINED, null, errorMessage);
        }

        public static PaymentResult pending(String errorMessage) {
            return new PaymentResult(Outcome.PENDING, null, errorMessage);
        }
    }

    /** An exception is treated as {@link Outcome#PENDING}, never as a decline. */
    PaymentResult processRefund(UUID tenantId, UUID ticketId, BigDecimal amount, String idempotencyKey);
}
