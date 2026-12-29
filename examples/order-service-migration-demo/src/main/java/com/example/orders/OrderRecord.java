package com.example.orders;

public record OrderRecord(
    String orderId,
    String customerCode,
    long amountCents,
    String status
) {
}
