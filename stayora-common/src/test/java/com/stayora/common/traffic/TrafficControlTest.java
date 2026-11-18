package com.stayora.common.traffic;

import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowRuleManager;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class TrafficControlTest {
    @After
    public void clearRules() {
        FlowRuleManager.loadRules(Collections.emptyList());
        ParamFlowRuleManager.loadRules(Collections.emptyList());
        DegradeRuleManager.loadRules(Collections.emptyList());
    }

    @Test
    public void isolatesHotspotsAndRejectsBeforeBusinessWork() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        try {
            TrafficControl traffic = new TrafficControl(metrics, true, 1000, 1, 1000, 1, 3, 1);
            AtomicInteger calls = new AtomicInteger();
            traffic.request(TrafficControl.BOOKING, "1:101", calls::incrementAndGet);
            try {
                traffic.request(TrafficControl.BOOKING, "1:101", calls::incrementAndGet);
                fail("Expected a hotspot rejection");
            } catch (ResponseStatusException blocked) {
                assertEquals(429, blocked.getStatus().value());
            }
            traffic.request(TrafficControl.BOOKING, "2:201", calls::incrementAndGet);
            assertEquals(2, calls.get());
        } finally {
            metrics.close();
        }
    }

    @Test
    public void opensOnFailuresAndAllowsRecoveryProbe() throws InterruptedException {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        try {
            TrafficControl traffic = new TrafficControl(metrics, true, 1000, 1000, 1000, 1000, 3, 1);
            AtomicInteger calls = new AtomicInteger();
            for (int i = 0; i < 3; i++) {
                try {
                    traffic.dependency("payment.peer", () -> {
                        calls.incrementAndGet();
                        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Injected failure");
                    });
                    fail("Expected dependency failure");
                } catch (ResponseStatusException failure) {
                    assertEquals(503, failure.getStatus().value());
                }
            }
            try {
                traffic.dependency("payment.peer", calls::incrementAndGet);
                fail("Expected circuit to reject the call");
            } catch (ResponseStatusException blocked) {
                assertEquals(503, blocked.getStatus().value());
            }
            assertEquals(3, calls.get());
            Thread.sleep(1200);
            assertEquals(Integer.valueOf(4), traffic.dependency("payment.peer", calls::incrementAndGet));
        } finally {
            metrics.close();
        }
    }
}
