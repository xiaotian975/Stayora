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

    @Test public void marketingCircuitsOpenWithoutRepeatingTheBusinessCallAndRecover() throws InterruptedException {
        SimpleMeterRegistry metrics=new SimpleMeterRegistry();
        try {
            TrafficControl guard=new TrafficControl(metrics,true,1000,1000,1000,1000,2,1);
            for(String resource:java.util.Arrays.asList("marketing.peer","marketing.inventory")) {
                AtomicInteger calls=new AtomicInteger();
                for(int i=0;i<2;i++)try{guard.dependency(resource,()->{calls.incrementAndGet();throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);});fail();}catch(ResponseStatusException expected){}
                try{guard.dependency(resource,calls::incrementAndGet);fail();}catch(ResponseStatusException blocked){assertEquals(503,blocked.getStatus().value());}
                assertEquals(2,calls.get());Thread.sleep(1200);
                assertEquals(Integer.valueOf(3),guard.dependency(resource,calls::incrementAndGet));
            }
        } finally {metrics.close();}
    }

    @Test public void fundsReadOpensPaymentCircuitWithoutBlockingReserveSnapshot() throws java.io.IOException {
        clearRules();
        SimpleMeterRegistry metrics=new SimpleMeterRegistry();
        AtomicInteger fundsCalls=new AtomicInteger();
        com.sun.net.httpserver.HttpServer server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),8);
        server.createContext("/",exchange->{
            try {
                boolean funds=exchange.getRequestURI().getPath().endsWith("/funds");
                if(funds)fundsCalls.incrementAndGet();
                byte[] body="snapshot".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(funds?503:200,body.length);
                exchange.getResponseBody().write(body);
            } finally {exchange.close();}
        });
        server.start();
        try {
            TrafficControl guard=new TrafficControl(metrics,true,1000,1000,1000,1000,2,1);
            org.springframework.web.client.RestTemplate http=new org.springframework.web.client.RestTemplate();
            guard.dependencyProtection().customize(http);
            String base="http://127.0.0.1:"+server.getAddress().getPort();
            String funds=base+"/internal/payments/orders/order/funds?tradeNo=trade";
            for(int i=0;i<3;i++)try{http.getForObject(funds,String.class);fail("Expected failure or circuit rejection");}
                catch(ResponseStatusException expected){assertEquals(503,expected.getStatus().value());}
            assertEquals("snapshot",http.getForObject(base+"/internal/payments/orders/order",String.class));
            assertEquals(1.0,metrics.get("stayora.traffic.blocked").tag("resource","payment.peer").counter().count(),0.0);
            assertEquals(2,fundsCalls.get());
        } finally {server.stop(0);metrics.close();}
    }
}
