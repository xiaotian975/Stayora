package com.stayora.pay;

import com.stayora.common.messaging.Outbox;
import com.stayora.common.payment.PaymentPeer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
class FundsReconciliation {
    private static final Logger LOG = LoggerFactory.getLogger(FundsReconciliation.class);
    private static final String NOW = "UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000";
    private final JdbcTemplate jdbc;
    private final PaymentStore payments;
    private final Outbox outbox;
    private final RestTemplate reserve;
    private final PaymentPeer peer;

    FundsReconciliation(JdbcTemplate jdbc, PaymentStore payments, Outbox outbox, RestTemplateBuilder builder,
                        @Value("${STAYORA_RESERVE_URL:http://127.0.0.1:18183}") String address,
                        @Value("${STAYORA_PAYMENT_SECRET:}") String secret) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.outbox = outbox;
        this.reserve = builder.rootUri(address).setConnectTimeout(Duration.ofSeconds(2))
                .setReadTimeout(Duration.ofSeconds(3)).build();
        this.peer = new PaymentPeer(secret);
    }

    Map<String, Integer> run(String batch) {
        List<String> due = jdbc.queryForList("SELECT trade_no FROM provider_charge WHERE reconciliation='PENDING' "
                + "AND next_check_ms<=" + NOW + " ORDER BY next_check_ms,trade_no LIMIT 100", String.class);
        int checked = 0;
        int confirmed = 0;
        int replayed = 0;
        long bound = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (String trade : due) {
            if (System.nanoTime() >= bound) { break; }
            if (jdbc.update("UPDATE provider_charge SET next_check_ms=" + NOW + "+10000,reconcile_batch=?, "
                            + "reconcile_attempts=reconcile_attempts+1 WHERE trade_no=? AND reconciliation='PENDING' "
                            + "AND next_check_ms<=" + NOW, batch, trade) == 0) {
                continue;
            }
            checked++;
            try {
                payments.record(payments.providerTrade(trade));
                Map<?, ?> result = reserve.exchange("/internal/payments/capture-receipts/{trade}", HttpMethod.GET,
                        new HttpEntity<>(peer.headers()), Map.class, trade).getBody();
                if (result != null && Boolean.TRUE.equals(result.get("processed"))) {
                    jdbc.update("UPDATE provider_charge SET reconciliation='CONFIRMED',reconcile_error=NULL "
                            + "WHERE trade_no=? AND reconcile_batch=?", trade, batch);
                    confirmed++;
                } else {
                    String eventId = jdbc.queryForObject("SELECT outbox_event_id FROM payment_capture WHERE trade_no=?",
                            String.class, trade);
                    if (eventId != null && outbox.replayUnconfirmed(eventId)) {
                        replayed++;
                    }
                    pending(trade, batch, "Capture receipt pending");
                }
            } catch (RuntimeException failure) {
                pending(trade, batch, failure.toString());
            }
        }
        Map<String, Integer> result = new LinkedHashMap<>();
        result.put("checked", checked);
        result.put("confirmed", confirmed);
        result.put("replayed", replayed);
        return result;
    }

    private void pending(String trade, String batch, String error) {
        int updated = jdbc.update("UPDATE provider_charge SET reconcile_error=? "
                        + "WHERE reconciliation='PENDING' AND trade_no=? AND reconcile_batch=?",
                error.substring(0, Math.min(480, error.length())), trade, batch);
        if (updated != 0 && jdbc.queryForObject("SELECT reconcile_attempts FROM provider_charge WHERE trade_no=?",
                Integer.class, trade) == 8) {
            LOG.error("Unconfirmed capture tradeNo={} batchId={} reason={}", trade, batch, error);
        }
    }
}
