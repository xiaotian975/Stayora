package com.stayora.common.messaging;
import org.springframework.transaction.support.TransactionTemplate;
public class Outbox {
    private final TransactionTemplate tx;
    public Outbox(TransactionTemplate tx) { this.tx=tx; }
    public void claimAfterAcknowledging() { tx.executeWithoutResult(status -> { }); }
    public void sentBatch() { tx.executeWithoutResult(status -> { }); }
    public void consumeBatch() { tx.executeWithoutResult(status -> { }); }
}
