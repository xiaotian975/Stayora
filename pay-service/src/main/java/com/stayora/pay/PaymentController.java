package com.stayora.pay;

import com.stayora.common.payment.PaymentContract;
import com.stayora.common.payment.PaymentContract.Capture;
import com.stayora.common.payment.PaymentContract.Order;
import com.stayora.common.payment.PaymentPeer;
import com.stayora.common.security.SharedSecrets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Base64;
import java.util.Collections;
import java.util.Map;

@RestController
public class PaymentController {
    private final PaymentStore payments;
    private final PaymentPeer peer;
    private final String providerSecret;
    private final RestTemplate reserve;
    private final Environment environment;
    private final int internalPort;
    private final boolean reliableMessages;
    private final FundsReconciliation reconciliation;

    public PaymentController(PaymentStore payments, Environment environment, RestTemplateBuilder builder, FundsReconciliation reconciliation,
                             @Value("${STAYORA_PAYMENT_SECRET:}") String serviceSecret,
                             @Value("${STAYORA_PROVIDER_SECRET:}") String providerSecret,
                             @Value("${STAYORA_RESERVE_URL:http://127.0.0.1:18183}") String reserveUrl,
                             @Value("${STAYORA_PAY_INTERNAL_PORT:18184}") int internalPort,
                             @Value("${STAYORA_MQ_ENABLED:false}") boolean reliableMessages) {
        this.payments = payments;
        this.environment = environment;
        this.peer = new PaymentPeer(serviceSecret);
        this.providerSecret = providerSecret;
        this.reserve = builder.rootUri(reserveUrl).setConnectTimeout(Duration.ofSeconds(2))
                .setReadTimeout(Duration.ofSeconds(5)).build();
        this.internalPort = internalPort;
        this.reliableMessages = reliableMessages;
        this.reconciliation = reconciliation;
    }

    @PostMapping("/orders/{no}/payment")
    public PaymentStore.PaymentView create(@PathVariable String no, @AuthenticationPrincipal Jwt jwt) {
        Order order;
        try {
            order = reserve.exchange("/internal/payments/orders/{no}", HttpMethod.GET,
                    new HttpEntity<>(peer.headers()), Order.class, no).getBody();
        } catch (HttpClientErrorException.NotFound absent) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        } catch (RestClientException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "RESERVE_UNAVAILABLE", failure);
        }
        if (order == null || !Long.toString(order.userId).equals(jwt.getSubject())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return payments.create(order);
    }

    @GetMapping("/orders/{no}/payment")
    public PaymentStore.PaymentView payment(@PathVariable String no, @AuthenticationPrincipal Jwt jwt) {
        try {
            return payments.view(no, Long.parseLong(jwt.getSubject()));
        } catch (NumberFormatException invalid) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    @PostMapping("/operator/orders/{no}/payment")
    public PaymentStore.PaymentView operatorPayment(@PathVariable String no) {
        Order order=reserve.exchange("/internal/payments/orders/{no}",HttpMethod.GET,new HttpEntity<>(peer.headers()),Order.class,no).getBody();
        if(order==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return payments.create(order);
    }

    @PostMapping("/provider/callback")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void callback(@RequestHeader(value = "X-Provider-Signature", required = false) String signature,
                         @RequestBody Capture notice) {
        if (notice == null || !notice.valid()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_NOTICE");
        }
        if (!SharedSecrets.matches(sign(notice).getBytes(StandardCharsets.US_ASCII), signature)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE");
        }
        payments.record(notice);
        if ("CAPTURED".equals(notice.outcome) && !reliableMessages) {
            try {
                reserve.postForLocation("/internal/payments/captures", new HttpEntity<>(notice, peer.headers()));
            } catch (RestClientException failure) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "CAPTURE_RECORDED_RETRY_DELIVERY", failure);
            }
        }
    }

    @PostMapping("/operator/simulated-payments/{no}/charge")
    public Capture simulate(@PathVariable String no, @RequestParam(defaultValue = "true") boolean deliver,
                            @RequestParam(defaultValue = "false") boolean extra) {
        requireSimulationProfile();
        Capture capture = payments.charge(no, extra);
        if (deliver) {
            callback(sign(capture), capture);
        }
        return capture;
    }

    @PostMapping("/operator/simulated-payments/trades/{trade}/deliver")
    public Capture redeliver(@PathVariable String trade) {
        requireSimulationProfile();
        Capture capture = payments.providerTrade(trade);
        callback(sign(capture), capture);
        return capture;
    }

    @PostMapping("/internal/payments/orders/{no}/close")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void close(@PathVariable String no, HttpServletRequest request) {
        requirePeer(request);
        payments.close(no);
    }

    @GetMapping("/internal/payments/orders/{no}/funds")
    public Map<String,Object> verifyFunds(@PathVariable String no, @org.springframework.web.bind.annotation.RequestParam String tradeNo,
                                         @org.springframework.web.bind.annotation.RequestParam long amountMinor,
                                         @org.springframework.web.bind.annotation.RequestParam String currency, HttpServletRequest request) {
        requirePeer(request);
        return payments.verifyFunds(no,tradeNo,amountMinor,currency);
    }

    @PostMapping("/internal/payments/orders/{no}/refund/{trade}")
    public Map<String, String> refund(@PathVariable String no, @PathVariable String trade, HttpServletRequest request) {
        requirePeer(request);
        return Collections.singletonMap("refundNo", payments.refund(no, trade));
    }

    @PostMapping("/internal/payments/orders/{no}/settle/{trade}")
    public Map<String, String> settle(@PathVariable String no, @PathVariable String trade, HttpServletRequest request) {
        requirePeer(request);
        return Collections.singletonMap("settlementNo", payments.settle(no, trade));
    }

    @PostMapping("/internal/payments/maintenance/{batch}")
    public Map<String, Integer> maintain(@PathVariable String batch, HttpServletRequest request) {
        requirePeer(request);
        return reconciliation.run(batch);
    }

    private void requirePeer(HttpServletRequest request) {
        peer.require(request.getHeader(PaymentContract.SERVICE_HEADER), request.getLocalPort(), internalPort);
    }

    private void requireSimulationProfile() {
        if (!environment.acceptsProfiles(Profiles.of("demo | test"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private String sign(Capture notice) {
        if (providerSecret.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PROVIDER_NOT_CONFIGURED");
        }
        byte[] key = SharedSecrets.requireKey(providerSecret, "STAYORA_PROVIDER_SECRET");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(notice.signedText().getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Could not compute payment signature", failure);
        }
    }
}
