package com.example.orders;

/**
 * Domain business validation error explicitly allowlisted in {@link OrderMcpConfig}
 * so clients receive a clear {@code BUSINESS_ERROR: ...} message without leaking
 * internal database or stack-trace details.
 */
public class OrderValidationException extends RuntimeException {

    public OrderValidationException(String message) {
        super(message);
    }
}
