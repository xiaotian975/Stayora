-- Immutable identities/amounts and completed draw outcomes, sorted deterministically.
-- Lifecycle states, inbox timing and worker leases can legitimately change after
-- startup and are checked by the business flows/invariants rather than row hashes.
SELECT JSON_ARRAY('order_identity',id,order_no,archived) FROM reserve_db.order_identity ORDER BY id;
SELECT JSON_ARRAY('order',id,order_no,user_id,hotel_id,room_type_id,room_id,checkin_ms,checkout_ms,original_amount_minor,discount_minor,payable_amount_minor,currency) FROM reserve_db.order_record ORDER BY id;
SELECT JSON_ARRAY('charge',trade_no,normal_payment_no,order_no,amount_minor,currency,captured_ms) FROM pay_db.provider_charge ORDER BY trade_no;
SELECT JSON_ARRAY('refund',refund_no,trade_no,amount_minor,currency,refunded_ms) FROM pay_db.payment_refund ORDER BY refund_no;
SELECT JSON_ARRAY('settlement',order_no,settlement_no,trade_no,amount_minor,currency,settled_ms) FROM pay_db.payment_settlement ORDER BY order_no;
SELECT JSON_ARRAY('draw',order_no,activity_id,token,candidate,result) FROM marketing_db.draw_attempt ORDER BY order_no,activity_id;
