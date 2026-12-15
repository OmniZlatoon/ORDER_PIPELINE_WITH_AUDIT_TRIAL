-- Apply after 02-fapshi-payment.sql to support persistent hosted checkout recovery.
ALTER TABLE orders
  ADD COLUMN payment_link TEXT NULL,
  ADD INDEX idx_orders_payment_status_created_at (payment_status, created_at, order_id);
