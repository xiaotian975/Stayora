package com.stayora.common.traffic;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.EntryType;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.param.ParamFlowRuleManager;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.boot.web.client.RestTemplateCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Configuration(proxyBeanMethods = false)
@org.springframework.context.annotation.Import(PeerTransport.class)
public class TrafficControl {
    public static final String BOOKING = "stayora.booking";
    public static final String CALENDAR = "stayora.calendar";
    private final boolean enabled;
    private final MeterRegistry metrics;

    public TrafficControl(MeterRegistry metrics,
                          @Value("${STAYORA_TRAFFIC_ENABLED:false}") boolean enabled,
                          @Value("${STAYORA_BOOKING_QPS:200}") double booking,
                          @Value("${STAYORA_BOOKING_HOT_QPS:30}") double bookingHot,
                          @Value("${STAYORA_CALENDAR_QPS:500}") double calendar,
                          @Value("${STAYORA_CALENDAR_HOT_QPS:100}") double calendarHot,
                          @Value("${STAYORA_CIRCUIT_MIN_REQUESTS:5}") int minRequests,
                          @Value("${STAYORA_CIRCUIT_WINDOW_SECONDS:5}") int openSeconds) {
        this.enabled = enabled;
        this.metrics = metrics;
        if (!enabled) {
            return;
        }
        if (booking <= 0 || bookingHot <= 0 || calendar <= 0 || calendarHot <= 0
                || minRequests < 1 || openSeconds < 1) {
            throw new IllegalArgumentException("Traffic thresholds must be positive");
        }
        FlowRuleManager.loadRules(Arrays.asList(flow(BOOKING, booking), flow(CALENDAR, calendar)));
        ParamFlowRuleManager.loadRules(Arrays.asList(hot(BOOKING, bookingHot), hot(CALENDAR, calendarHot)));
        List<DegradeRule> circuits = new ArrayList<>();
        for (String dependency : Arrays.asList("catalog.read", "payment.peer", "reserve.peer", "marketing.peer", "marketing.inventory")) {
            DegradeRule rule = new DegradeRule(dependency);
            rule.setGrade(RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO);
            rule.setCount(0.5);
            rule.setMinRequestAmount(minRequests);
            rule.setStatIntervalMs(10000);
            rule.setTimeWindow(openSeconds);
            circuits.add(rule);
        }
        DegradeRuleManager.loadRules(circuits);
    }

    public <T> T request(String resource, String hotspot, Supplier<T> work) {
        return invoke(resource, hotspot, HttpStatus.TOO_MANY_REQUESTS, work);
    }

    public <T> T dependency(String resource, Supplier<T> work) {
        return invoke(resource, "dependency", HttpStatus.SERVICE_UNAVAILABLE, work);
    }

    private <T> T invoke(String resource, String hotspot, HttpStatus blockedStatus, Supplier<T> work) {
        if (!enabled) {
            return work.get();
        }
        Entry entry = null;
        try {
            entry = SphU.entry(resource, EntryType.OUT, 1, hotspot);
            return work.get();
        } catch (BlockException blocked) {
            metrics.counter("stayora.traffic.blocked", "resource", resource).increment();
            throw new ResponseStatusException(blockedStatus, "TRAFFIC_PROTECTED", blocked);
        } catch (RuntimeException failure) {
            boolean infrastructureFailure = failure instanceof RestClientException
                    || (failure instanceof ResponseStatusException
                    && ((ResponseStatusException) failure).getStatus().is5xxServerError());
            if (entry != null && infrastructureFailure) {
                Tracer.traceEntry(failure, entry);
            }
            throw failure;
        } finally {
            if (entry != null) {
                entry.exit(1, hotspot);
            }
        }
    }

    @Bean
    RestTemplateCustomizer dependencyProtection() {
        return template -> {
            if (!enabled) {
                return;
            }
            ClientHttpRequestInterceptor guard = (request, body, execution) -> {
                String path = request.getURI().getPath();
                if (!path.startsWith("/internal/payments/")) {
                    return execution.execute(request, body);
                }
                String dependency = path.matches("/internal/payments/orders/[^/]+/(close|funds|refund/[^/]+|settle/[^/]+)") ? "payment.peer" : "reserve.peer";
                return dependency(dependency, () -> {
                    try {
                        org.springframework.http.client.ClientHttpResponse response = execution.execute(request, body);
                        if (response.getRawStatusCode() >= 500) {
                            response.close();
                            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE");
                        }
                        return response;
                    } catch (java.io.IOException failure) {
                        throw new org.springframework.web.client.ResourceAccessException("Dependency transport failure", failure);
                    }
                });
            };
            template.getInterceptors().add(guard);
        };
    }

    private static FlowRule flow(String resource, double qps) {
        FlowRule rule = new FlowRule(resource);
        rule.setGrade(RuleConstant.FLOW_GRADE_QPS);
        rule.setCount(qps);
        return rule;
    }

    private static ParamFlowRule hot(String resource, double qps) {
        ParamFlowRule rule = new ParamFlowRule(resource);
        rule.setParamIdx(0);
        rule.setGrade(RuleConstant.FLOW_GRADE_QPS);
        rule.setCount(qps);
        rule.setDurationInSec(1);
        return rule;
    }
}
