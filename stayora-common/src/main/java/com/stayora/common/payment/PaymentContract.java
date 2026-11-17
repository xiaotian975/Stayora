package com.stayora.common.payment;

public final class PaymentContract {
    public static final String SERVICE_HEADER = "X-Stayora-Payment-Key";

    private PaymentContract() {
    }

    public static final class Order {
        public String orderNo;
        public long userId;
        public long amountMinor;
        public String currency;
        public long expiresMs;
        public String status;
    }

    public static final class Capture {
        public String orderNo;
        public String tradeNo;
        public long amountMinor;
        public String currency;
        public long capturedMs;
        public String outcome;

        public String signedText() {
            return orderNo + "\n" + tradeNo + "\n" + amountMinor + "\n" + currency + "\n" + capturedMs + "\n" + outcome;
        }

        public boolean valid() {
            return uuid(orderNo) && uuid(tradeNo) && amountMinor > 0 && capturedMs > 0 && "CNY".equals(currency)
                    && ("CAPTURED".equals(outcome) || "FAILED".equals(outcome));
        }

        private static boolean uuid(String value) {
            return value != null && value.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
        }
    }
}
