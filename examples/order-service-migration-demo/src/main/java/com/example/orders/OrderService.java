package com.example.orders;

import java.util.List;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Existing Spring Boot 3.5 + Spring AI 1.1.8 business service kept untouched
 * during migration to stateless MCP 2026-07-28 via {@code mcp-modern-boot35-starter}.
 */
@Service
public class OrderService {

    private final JdbcTemplate jdbcTemplate;

    public OrderService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    static void validateIdentifier(String field, String value) {
        if (value == null || value.isBlank()) {
            throw new OrderValidationException(field + " must not be blank");
        }
        if (value.length() > 64 || value.chars().anyMatch(Character::isISOControl)) {
            throw new OrderValidationException(field + " must be at most 64 characters without controls");
        }
    }

    @PreAuthorize("hasRole('ORDER_READ')")
    @Tool(name = "lookup_order", description = "Look up an order by its order ID.")
    public OrderRecord lookupOrder(
            @ToolParam(description = "Unique order identifier, e.g. ORD-1001") String orderId) {
        validateIdentifier("orderId", orderId);
        List<OrderRecord> rows = jdbcTemplate.query(
            "SELECT order_id, customer_code, amount_cents, status FROM orders WHERE order_id = ?",
            (rs, rowNum) -> new OrderRecord(
                rs.getString("order_id"),
                rs.getString("customer_code"),
                rs.getLong("amount_cents"),
                rs.getString("status")),
            orderId);
        if (rows.isEmpty()) {
            throw new OrderValidationException("Order not found: " + orderId);
        }
        return rows.get(0);
    }

    @PreAuthorize("hasRole('ORDER_WRITE')")
    @Transactional
    @Tool(name = "create_order", description = "Create a new order inside a database transaction.")
    public OrderRecord createOrder(
            @ToolParam(description = "Unique order identifier, e.g. ORD-2001") String orderId,
            @ToolParam(description = "Customer account code, e.g. CUST-ACME") String customerCode,
            @ToolParam(description = "Order total in cents (must be positive)") long amountCents) {
        validateIdentifier("orderId", orderId);
        validateIdentifier("customerCode", customerCode);
        // Insert first to prove @Transactional rolls back on business validation failure
        jdbcTemplate.update(
            "INSERT INTO orders (order_id, customer_code, amount_cents, status) VALUES (?, ?, ?, ?)",
            orderId, customerCode, amountCents, "PENDING");
        if (amountCents <= 0) {
            throw new OrderValidationException("amountCents must be positive");
        }
        return new OrderRecord(orderId, customerCode, amountCents, "PENDING");
    }

    @PreAuthorize("hasRole('ORDER_READ')")
    public List<OrderRecord> listAllOrders() {
        return jdbcTemplate.query(
            "SELECT order_id, customer_code, amount_cents, status FROM orders ORDER BY order_id",
            (rs, rowNum) -> new OrderRecord(
                rs.getString("order_id"),
                rs.getString("customer_code"),
                rs.getLong("amount_cents"),
                rs.getString("status")));
    }

    @PreAuthorize("hasRole('ORDER_WRITE')")
    public int countOrdersForAudit() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Integer.class);
        return count != null ? count : 0;
    }
}
