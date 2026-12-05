package com.stayora.reserve.booking;

import com.stayora.common.BatchDrain;
import com.stayora.common.payment.PaymentPeer;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;

@Service
public class OrderFundsAudit {
    private static final Logger LOG = LoggerFactory.getLogger(OrderFundsAudit.class);
    private final JdbcTemplate jdbc;
    private final RestTemplate pay;
    private final PaymentPeer peer;
    private final TransactionTemplate tx;
    private final OrderLocation locations;

    public OrderFundsAudit(JdbcTemplate jdbc, TransactionTemplate tx, OrderLocation locations, RestTemplateBuilder builder,
                           @Value("${STAYORA_PAY_URL:http://127.0.0.1:18184}") String address,
                           @Value("${STAYORA_PAYMENT_SECRET:}") String secret) {
        this.jdbc=jdbc; this.tx=tx; this.locations=locations; this.peer=new PaymentPeer(secret);
        this.pay=builder.rootUri(address).setConnectTimeout(java.time.Duration.ofSeconds(1))
                .setReadTimeout(java.time.Duration.ofSeconds(2)).build();
    }

    public int run(String batch) {
        long cutoff=jdbc.queryForObject("SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000",Long.class);
        return BatchDrain.run(8000, () -> {
            jdbc.update("INSERT IGNORE INTO order_funds_audit(order_id) SELECT o.id FROM order_record o "
                    + "LEFT JOIN order_funds_audit a ON a.order_id=o.id WHERE a.order_id IS NULL "
                    + "AND o.status IN ('PAID','COMPLETED') ORDER BY o.id LIMIT 100");
            return jdbc.queryForList("SELECT a.order_id FROM order_funds_audit a JOIN order_record o ON o.id=a.order_id "
                    + "WHERE a.next_check_ms<=? AND o.status IN ('PAID','COMPLETED') ORDER BY a.next_check_ms,a.order_id LIMIT 100",Long.class,cutoff);
        }, id -> inspect(id,batch,cutoff));
    }

    private void inspect(long id,String batch,long cutoff) {
        if (jdbc.update("UPDATE order_funds_audit SET next_check_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000+30000,"
                + "batch_id=?,attempts=attempts+1 WHERE order_id=? AND next_check_ms<=?",batch,id,cutoff)!=1) return;
        Map<String,Object> order=jdbc.queryForMap("SELECT order_no,paid_trade_no,payable_amount_minor,currency FROM order_record WHERE id=?",id);
        String state="RETRY", reason="PAYMENT_VERIFICATION_UNAVAILABLE";
        if(order.get("paid_trade_no")==null || order.get("paid_trade_no").toString().trim().isEmpty()) {
            state="REVIEW_REQUIRED"; reason="MISSING_CAPTURE_TRADE";
        } else try {
            Map<?,?> result=pay.exchange("/internal/payments/orders/{no}/funds?tradeNo={trade}&amountMinor={amount}&currency={currency}",
                    HttpMethod.GET,new HttpEntity<>(peer.headers()),Map.class,order.get("order_no"),order.get("paid_trade_no"),
                    order.get("payable_amount_minor"),order.get("currency")).getBody();
            if(result!=null) { state=Boolean.TRUE.equals(result.get("verified"))?"VERIFIED":"REVIEW_REQUIRED"; reason=String.valueOf(result.get("reason")); }
        } catch(RuntimeException unavailable) { LOG.warn("Funds verification deferred orderNo={}",order.get("order_no")); }
        final String outcome=state, detail=reason;
        tx.executeWithoutResult(status -> {
            String table=locations.lockId(id);
            Map<String,Object> current=jdbc.queryForMap("SELECT status,paid_trade_no FROM "+table+" WHERE id=? FOR UPDATE",id);
            if(!java.util.Objects.equals(current.get("paid_trade_no"),order.get("paid_trade_no"))) return;
            if(!java.util.Arrays.asList("PAID","COMPLETED").contains(current.get("status"))) return;
            jdbc.update("UPDATE order_funds_audit SET status=IF(?='RETRY' AND status='REVIEW_REQUIRED',status,?),"
                    + "reason=IF(?='RETRY' AND status='REVIEW_REQUIRED',reason,?),expected_trade_no=?,checked_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000,"
                    + "next_check_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000+? WHERE order_id=? AND batch_id=?",
                    outcome,outcome,outcome,detail,order.get("paid_trade_no"),"VERIFIED".equals(outcome)?60000:30000,id,batch);
        });
        if("REVIEW_REQUIRED".equals(state)) LOG.error("Funds require review orderNo={} reason={}",order.get("order_no"),reason);
    }

    public List<Map<String,Object>> reviews(long before,int limit) {
        if(limit<1||limit>100||before<1) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);
        return jdbc.queryForList("SELECT a.*,o.order_no,o.status AS order_status,o.payable_amount_minor FROM order_funds_audit a "
                + "JOIN order_record o ON o.id=a.order_id WHERE a.order_id<? ORDER BY a.order_id DESC LIMIT ?",before,limit);
    }
}
