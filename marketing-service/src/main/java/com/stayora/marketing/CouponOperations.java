package com.stayora.marketing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.marketing.CouponGrant;
import com.stayora.common.messaging.EventEnvelope;
import com.stayora.common.messaging.EventHandler;
import com.stayora.common.messaging.Outbox;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/operator/coupons")
class CouponOperations implements EventHandler {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Outbox outbox;
    private final boolean messagingEnabled;

    CouponOperations(JdbcTemplate jdbc, ObjectMapper json, Outbox outbox,
                     @Value("${STAYORA_MQ_ENABLED:false}") boolean messagingEnabled) {
        this.jdbc = jdbc;
        this.json = json;
        this.outbox = outbox;
        this.messagingEnabled = messagingEnabled;
    }

    @PostMapping("/templates")
    @ResponseStatus(HttpStatus.CREATED)
    public Template createTemplate(@RequestBody Template template) {
        if (template.discountMinor <= 0 || template.validityHours < 1 || template.validityHours > 8760
                || (template.roomTypeId != null && template.roomTypeId <= 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_COUPON_TEMPLATE");
        }
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO coupon_template(room_type_id,discount_minor,validity_hours) VALUES(?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setObject(1, template.roomTypeId, Types.BIGINT);
            statement.setLong(2, template.discountMinor);
            statement.setInt(3, template.validityHours);
            return statement;
        }, key);
        template.id = key.getKey().longValue();
        return template;
    }

    @PutMapping("/grants/{grantNo}")
    @Transactional
    public ResponseEntity<GrantView> issue(@PathVariable String grantNo, @RequestBody GrantRequest request) {
        validateGrantNumber(grantNo);
        if (request.userId <= 0 || request.templateId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_COUPON_GRANT");
        }
        String newCode = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO coupon_grant(grant_no,coupon_code,template_id,user_id,room_type_id,"
                        + "discount_minor,expires_ms) SELECT ?,?,t.id,?,t.room_type_id,t.discount_minor,"
                        + "UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 + t.validity_hours*3600000.0 "
                        + "FROM coupon_template t WHERE t.id=? ON DUPLICATE KEY UPDATE grant_no=coupon_grant.grant_no",
                grantNo, newCode, request.userId, request.templateId);
        GrantView result = find(grantNo, true);
        if (result.coupon.userId != request.userId || result.templateId != request.templateId) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "COUPON_GRANT_PAYLOAD_CHANGED");
        }
        if (newCode.equals(result.coupon.couponCode)) {
            if (!messagingEnabled) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "COUPON_DELIVERY_DISABLED");
            }
            outbox.append("COUPON_GRANT_REQUESTED", grantNo, result.coupon, 0);
        }
        return ResponseEntity.status(result.issued ? HttpStatus.OK : HttpStatus.ACCEPTED).body(result);
    }

    @GetMapping("/grants/{grantNo}")
    public GrantView get(@PathVariable String grantNo) {
        validateGrantNumber(grantNo);
        return find(grantNo, false);
    }

    @Override public String group() { return "stayora-marketing-coupon-receipt"; }

    @Override public String tags() { return "COUPON_ISSUED"; }

    @Override public boolean hasBusinessResult(EventEnvelope event) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM coupon_grant WHERE grant_no=? AND issued=TRUE",Long.class,event.aggregateId)>0;
    }

    @Override
    public void handle(EventEnvelope event) {
        try {
            CouponGrant receipt = json.readValue(event.payload, CouponGrant.class);
            if (!event.aggregateId.equals(receipt.grantNo)) {
                throw new IllegalArgumentException("Coupon issue receipt aggregate mismatch");
            }
            GrantView stored = find(receipt.grantNo, true);
            if (!stored.coupon.couponCode.equals(receipt.couponCode) || stored.coupon.userId != receipt.userId) {
                throw new IllegalArgumentException("Coupon issue receipt mismatch");
            }
            jdbc.update("UPDATE coupon_grant SET issued=TRUE WHERE grant_no=?", receipt.grantNo);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Invalid coupon issue receipt", failure);
        }
    }

    private GrantView find(String grantNo, boolean forUpdate) {
        List<GrantView> grants = jdbc.query("SELECT grant_no,coupon_code,template_id,user_id,room_type_id,"
                + "discount_minor,expires_ms,issued FROM coupon_grant WHERE grant_no=?" + (forUpdate ? " FOR UPDATE" : ""),
                (row, index) -> {
                    CouponGrant coupon = new CouponGrant();
                    coupon.grantNo = row.getString("grant_no");
                    coupon.couponCode = row.getString("coupon_code");
                    coupon.userId = row.getLong("user_id");
                    coupon.roomTypeId = row.getObject("room_type_id", Long.class);
                    coupon.discountMinor = row.getLong("discount_minor");
                    coupon.expiresMs = row.getLong("expires_ms");
                    return new GrantView(coupon, row.getLong("template_id"), row.getBoolean("issued"));
                }, grantNo);
        if (grants.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "COUPON_GRANT_OR_TEMPLATE_NOT_FOUND");
        }
        return grants.get(0);
    }

    private static void validateGrantNumber(String grantNo) {
        if (!grantNo.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_GRANT_NUMBER");
        }
    }

    public static class Template {
        public long id;
        public Long roomTypeId;
        public long discountMinor;
        public int validityHours;
    }

    public static class GrantRequest {
        public long templateId;
        public long userId;
    }

    public static class GrantView {
        public final CouponGrant coupon;
        public final long templateId;
        public final boolean issued;

        GrantView(CouponGrant coupon, long templateId, boolean issued) {
            this.coupon = coupon;
            this.templateId = templateId;
            this.issued = issued;
        }
    }
}
