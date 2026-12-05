package com.stayora.reserve.booking;

import com.stayora.common.payment.PaymentContract;
import com.stayora.common.payment.PaymentContract.Capture;
import com.stayora.common.payment.PaymentContract.Order;
import com.stayora.common.payment.PaymentPeer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;

@RestController
public class OrderPaymentController {
    private final OrderLifecycle orders;
    private final OrderEffects effects;
    private final PaymentPeer peer;
    private final int internalPort;
    private final Environment environment;
    private final OrderMaintenance maintenance;
    private final RoomRebuild roomRebuild;
    private final OrderFundsAudit funds;

    public OrderPaymentController(OrderLifecycle orders, OrderEffects effects, Environment environment, OrderMaintenance maintenance,
                                  RoomRebuild roomRebuild, OrderFundsAudit funds,
                                  @Value("${STAYORA_CATALOG_PORT:18183}") int internalPort,
                                  @Value("${STAYORA_PAYMENT_SECRET:}") String secret) {
        this.orders = orders;
        this.effects = effects;
        this.peer = new PaymentPeer(secret);
        this.internalPort = internalPort;
        this.environment = environment;
        this.maintenance = maintenance;
        this.roomRebuild = roomRebuild;
        this.funds = funds;
    }

    @GetMapping("/internal/payments/orders/{no}")
    public Order order(@PathVariable String no, HttpServletRequest request) {
        requirePeer(request);
        return orders.snapshot(no);
    }

    @PostMapping("/internal/payments/captures")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void capture(@RequestBody Capture notice, HttpServletRequest request) {
        requirePeer(request);
        orders.capture(notice);
    }

    @GetMapping("/internal/payments/capture-receipts/{trade}")
    public java.util.Map<String, Boolean> captureReceipt(@PathVariable String trade, HttpServletRequest request) {
        requirePeer(request);
        return java.util.Collections.singletonMap("processed", maintenance.received(trade));
    }

    @PostMapping("/internal/payments/maintenance/{batch}")
    public java.util.Map<String, Integer> maintain(@PathVariable String batch, HttpServletRequest request) {
        requirePeer(request);
        return maintenance.run(batch);
    }

    @PostMapping("/operator/rooms/rebuild")
    public java.util.Map<String, Object> rebuildRooms() {
        return roomRebuild.rebuild();
    }

    @GetMapping("/operator/funds/audits")
    public Object audits(@org.springframework.web.bind.annotation.RequestParam(defaultValue="9223372036854775807") long beforeId,
                         @org.springframework.web.bind.annotation.RequestParam(defaultValue="50") int limit) {return funds.reviews(beforeId,limit);}

    @PostMapping("/operator/maintenance/run")
    public Object inspectNow() {return maintenance.run(java.util.UUID.randomUUID().toString());}

    @PostMapping("/orders/{no}/cancel")
    public BookingStore.OrderView cancel(@PathVariable String no, @AuthenticationPrincipal Jwt token) {
        return orders.cancel(no, BookingController.userId(token));
    }

    @PostMapping("/operator/orders/{no}/checkout")
    public BookingStore.OrderView checkout(@PathVariable String no) {
        return orders.complete(no);
    }

    @PostMapping("/operator/orders/{no}/close-expired")
    public BookingStore.OrderView close(@PathVariable String no) {
        requireManualProfile();
        return orders.timeout(no);
    }

    @PostMapping("/operator/orders/{no}/deliver-effects")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deliver(@PathVariable String no) {
        requireManualProfile();
        orders.snapshot(no);
        effects.deliver(no);
    }

    private void requirePeer(HttpServletRequest request) {
        peer.require(request.getHeader(PaymentContract.SERVICE_HEADER), request.getLocalPort(), internalPort);
    }

    private void requireManualProfile() {
        if (!environment.acceptsProfiles(Profiles.of("demo | test"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }
}
