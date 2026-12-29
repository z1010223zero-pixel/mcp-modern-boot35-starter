MERGE INTO orders (order_id, customer_code, amount_cents, status)
KEY (order_id)
VALUES ('ORD-1001', 'CUST-ACME', 12500, 'CONFIRMED');

MERGE INTO orders (order_id, customer_code, amount_cents, status)
KEY (order_id)
VALUES ('ORD-1002', 'CUST-GLOBEX', 49900, 'SHIPPED');
