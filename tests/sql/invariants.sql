SELECT 'overlapping_active_room_occupancies' AS check_name, COUNT(*) AS violations
FROM reserve_db.room_occupancy a JOIN reserve_db.room_occupancy b
 ON a.id<b.id AND a.room_id=b.room_id AND a.active=TRUE AND b.active=TRUE
 AND a.start_ms<b.end_ms AND b.start_ms<a.end_ms
UNION ALL
SELECT 'active_orders_without_exact_occupancy', COUNT(*)
FROM reserve_db.orders o WHERE o.status IN ('PENDING_PAYMENT','PAID')
AND (SELECT COUNT(*) FROM reserve_db.room_occupancy r
 WHERE r.order_id=o.id AND r.active=TRUE AND r.room_id=o.room_id
 AND r.start_ms=o.checkin_ms AND r.end_ms=o.checkout_ms)<>1
UNION ALL
SELECT 'terminal_orders_with_active_occupancy', COUNT(*)
FROM reserve_db.order_record o JOIN reserve_db.room_occupancy r ON r.order_id=o.id
WHERE o.status IN ('CANCELLED','CLOSED_TIMEOUT','COMPLETED') AND r.active=TRUE
UNION ALL
SELECT 'invalid_order_identity_location', COUNT(*)
FROM reserve_db.order_identity i
LEFT JOIN reserve_db.orders o ON o.id=i.id
LEFT JOIN reserve_db.orders_history h ON h.id=i.id
WHERE (i.archived=FALSE AND (o.id IS NULL OR h.id IS NOT NULL OR o.order_no<>i.order_no))
 OR (i.archived=TRUE AND (h.id IS NULL OR o.id IS NOT NULL OR h.order_no<>i.order_no))
UNION ALL
SELECT 'incorrect_refund_amount', COUNT(*)
FROM pay_db.payment_refund r JOIN pay_db.provider_charge c ON c.trade_no=r.trade_no
WHERE r.amount_minor<>c.amount_minor OR r.currency<>c.currency
UNION ALL
SELECT 'refunded_and_settled_same_charge', COUNT(*)
FROM pay_db.payment_refund r JOIN pay_db.payment_settlement s ON s.trade_no=r.trade_no
UNION ALL
SELECT 'invalid_settlement_order', COUNT(*)
FROM pay_db.payment_settlement s JOIN reserve_db.order_record o ON o.order_no=s.order_no
WHERE o.status<>'COMPLETED' OR o.paid_trade_no<>s.trade_no OR o.payable_amount_minor<>s.amount_minor
UNION ALL
SELECT 'locked_coupon_owner_mismatch', COUNT(*)
FROM reserve_db.user_coupon c LEFT JOIN reserve_db.order_record o ON o.order_no=c.locked_order_no
WHERE c.status='LOCKED' AND (o.id IS NULL OR o.user_id<>c.user_id OR o.coupon_id<>c.id OR o.status<>'PENDING_PAYMENT')
UNION ALL
SELECT 'prize_inventory_ledger_mismatch', COUNT(*)
FROM marketing_db.draw_activity a
WHERE a.available_stock<0 OR a.available_stock>a.initial_stock
OR a.available_stock<>a.initial_stock+COALESCE((SELECT SUM(l.delta) FROM marketing_db.prize_ledger l WHERE l.activity_id=a.id),0)
UNION ALL
SELECT 'cancelled_order_with_usable_prize', COUNT(*)
FROM marketing_db.draw_attempt a JOIN marketing_db.draw_order o ON o.order_no=a.order_no
WHERE o.status='CANCELLED' AND a.result IN ('PENDING_REWARD','ACTIVE');
