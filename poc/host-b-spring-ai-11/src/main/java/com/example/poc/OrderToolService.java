package com.example.poc;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Existing Spring AI 1.1.x business service using @Tool, @PreAuthorize, and @Transactional.
 * Must NOT be modified to adopt MCP 2026-07-28.
 */
@Service
public class OrderToolService {

    private final JdbcTemplate jdbcTemplate;

    public OrderToolService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PreAuthorize("hasRole('ORDER_READ')")
    @Tool(name = "lookupOrder", description = "Look up an order status by orderId (requires ORDER_READ)")
    public String lookupOrder(@ToolParam(description = "Order identifier") String orderId) {
        String caller = SecurityContextHolder.getContext().getAuthentication().getName();
        Integer count = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM demo_orders WHERE order_id = ?", Integer.class, orderId);
        return "caller=" + caller + ",orderId=" + orderId + ",exists=" + (count != null && count > 0);
    }

    @PreAuthorize("hasRole('ORDER_WRITE')")
    @Transactional
    @Tool(name = "createOrder", description = "Create an order in a DB transaction; rolls back if failAfterInsert=true")
    public String createOrder(
            @ToolParam(description = "Order identifier") String orderId,
            @ToolParam(description = "Whether to fail after insert to test rollback") boolean failAfterInsert) {
        jdbcTemplate.update("INSERT INTO demo_orders(order_id) VALUES (?)", orderId);
        if (failAfterInsert) {
            throw new IllegalStateException("Simulated downstream failure after DB insert");
        }
        return "created:" + orderId;
    }
}
