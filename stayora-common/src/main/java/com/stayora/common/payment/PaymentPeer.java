package com.stayora.common.payment;

import com.stayora.common.security.SharedSecrets;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class PaymentPeer {
    private final String secret;
    private final byte[] key;

    public PaymentPeer(String secret) {
        this.secret = secret;
        this.key = secret.isEmpty() ? null : SharedSecrets.requireKey(secret, "STAYORA_PAYMENT_SECRET");
    }

    public HttpHeaders headers() {
        if (key == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "payment peer is not configured");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set(PaymentContract.SERVICE_HEADER, secret);
        return headers;
    }

    public void require(String supplied, int localPort, int internalPort) {
        if (localPort != internalPort) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (key == null || !SharedSecrets.matches(key, supplied)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }
}
