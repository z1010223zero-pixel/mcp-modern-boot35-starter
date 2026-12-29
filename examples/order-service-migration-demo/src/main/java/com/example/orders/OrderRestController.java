package com.example.orders;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Existing Spring WebMVC REST API demonstrating clean coexistence with
 * {@code /mcp} on the same Spring Boot 3.5.16 Tomcat Servlet container.
 */
@RestController
@RequestMapping("/api/orders")
public class OrderRestController {

    private final OrderService orderService;

    public OrderRestController(OrderService orderService) {
        this.orderService = orderService;
    }

    @GetMapping
    public List<OrderRecord> listOrders() {
        return orderService.listAllOrders();
    }

    @GetMapping("/{orderId}")
    public OrderRecord getOrder(@PathVariable String orderId) {
        return orderService.lookupOrder(orderId);
    }

    @ExceptionHandler(OrderValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public java.util.Map<String, String> handleValidation(OrderValidationException ex) {
        return java.util.Map.of("error", ex.getMessage());
    }
}
