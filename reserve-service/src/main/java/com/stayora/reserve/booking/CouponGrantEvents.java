package com.stayora.reserve.booking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.marketing.CouponGrant;
import com.stayora.common.messaging.EventEnvelope;
import com.stayora.common.messaging.EventHandler;
import com.stayora.common.messaging.Outbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Objects;

@Component
class CouponGrantEvents implements EventHandler {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Outbox outbox;

    CouponGrantEvents(JdbcTemplate jdbc, ObjectMapper json, Outbox outbox) {
        this.jdbc = jdbc;
        this.json = json;
        this.outbox = outbox;
    }

    @Override public String group() { return "stayora-reserve-coupon-grant"; }

    @Override public String tags() { return "COUPON_GRANT_REQUESTED"; }

    @Override public boolean hasBusinessResult(EventEnvelope event) {
        try {CouponGrant grant=json.readValue(event.payload,CouponGrant.class);
            return jdbc.queryForObject("SELECT COUNT(*) FROM user_coupon WHERE grant_no=? AND coupon_code=? AND user_id=? AND discount_minor=?",
                    Long.class,event.aggregateId,grant.couponCode,grant.userId,grant.discountMinor)>0;
        } catch(JsonProcessingException invalid){throw new IllegalArgumentException("Invalid grant probe",invalid);}
    }

    @Override
    public void handle(EventEnvelope event) {
        CouponGrant grant;
        try {
            grant = json.readValue(event.payload, CouponGrant.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Invalid coupon grant payload", failure);
        }
        if (!event.aggregateId.equals(grant.grantNo) || !grant.grantNo.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
                || grant.couponCode == null || !grant.couponCode.matches("[0-9a-f-]{36}")
                || grant.userId <= 0 || grant.discountMinor <= 0 || grant.expiresMs <= 0
                || (grant.roomTypeId != null && grant.roomTypeId <= 0)) {
            throw new IllegalArgumentException("Invalid coupon grant");
        }
        jdbc.update("INSERT INTO user_coupon(grant_no,coupon_code,user_id,room_type_id,discount_minor,expires_ms,status) "
                        + "VALUES(?,?,?,?,?,?,IF(? > UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000,'AVAILABLE','EXPIRED')) "
                        + "ON DUPLICATE KEY UPDATE id=id",
                grant.grantNo, grant.couponCode, grant.userId, grant.roomTypeId, grant.discountMinor,
                grant.expiresMs, grant.expiresMs);
        Boolean same = jdbc.queryForObject("SELECT coupon_code,user_id,room_type_id,discount_minor,expires_ms "
                        + "FROM user_coupon WHERE grant_no=? FOR UPDATE",
                (row, index) -> grant.couponCode.equals(row.getString("coupon_code"))
                        && grant.userId == row.getLong("user_id")
                        && Objects.equals(grant.roomTypeId, row.getObject("room_type_id", Long.class))
                        && grant.discountMinor == row.getLong("discount_minor")
                        && grant.expiresMs == row.getLong("expires_ms"), grant.grantNo);
        if (!Boolean.TRUE.equals(same)) {
            throw new IllegalArgumentException("Conflicting coupon grant");
        }
        outbox.append("COUPON_ISSUED", grant.grantNo, grant, 0);
    }
}
