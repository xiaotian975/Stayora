package com.stayora.common.messaging;

import com.stayora.common.payment.PaymentPeer;
import com.stayora.common.traffic.TrafficControl;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.*;
import javax.servlet.http.HttpServletRequest;
import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="STAYORA_MQ_ENABLED",havingValue="true")
@Import(EventReceiptConfiguration.Receipts.class)
public class EventReceiptConfiguration {
    @Bean EventResultReconciler eventResultReconciler(JdbcTemplate jdbc,TransactionTemplate tx,Outbox outbox,RestTemplateBuilder builder,
            MeterRegistry metrics,Environment environment,ObjectProvider<TrafficControl> traffic,
            @Value("${STAYORA_PAYMENT_SECRET:}") String secret) {
        return new EventResultReconciler(jdbc,tx,outbox,builder,metrics,environment,traffic,secret);
    }
    @Bean WebServerFactoryCustomizer<TomcatServletWebServerFactory> eventReceiptConnector(Environment environment) {
        return factory->{String app=environment.getProperty("spring.application.name","");
            if(!app.equals("hotel-service")&&!app.equals("marketing-service"))return;
            Connector connector=new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
            connector.setPort(port(environment));factory.addAdditionalTomcatConnectors(connector);
        };
    }
    private static int port(Environment env) {
        switch(env.getProperty("spring.application.name","")) {
            case "reserve-service":return env.getProperty("STAYORA_CATALOG_PORT",Integer.class,18183);
            case "pay-service":return env.getProperty("STAYORA_PAY_INTERNAL_PORT",Integer.class,18184);
            case "hotel-service":return env.getProperty("STAYORA_EVENT_INTERNAL_PORT",Integer.class,18182);
            case "marketing-service":return env.getProperty("STAYORA_EVENT_INTERNAL_PORT",Integer.class,18185);
            default:return -1;
        }
    }
    @RestController
    static class Receipts {
        private final JdbcTemplate jdbc;private final ObjectProvider<EventHandler> handlers;private final PaymentPeer peer;private final Environment env;
        Receipts(JdbcTemplate jdbc,ObjectProvider<EventHandler> handlers,Environment env,@Value("${STAYORA_PAYMENT_SECRET:}") String secret) {
            this.jdbc=jdbc;this.handlers=handlers;this.env=env;this.peer=new PaymentPeer(secret);
        }
        @PostMapping("/internal/events/receipts")
        public Map<String,String> receipts(@RequestBody List<EventResults.Probe> probes,HttpServletRequest request) {
            peer.require(request.getHeader(com.stayora.common.payment.PaymentContract.SERVICE_HEADER),request.getLocalPort(),port(env));
            if(probes==null||probes.isEmpty()||probes.size()>100)throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            Map<String,EventHandler> consumers=new HashMap<>();handlers.orderedStream().forEach(handler->consumers.put(handler.group(),handler));
            Map<String,String> result=new LinkedHashMap<>();
            for(EventResults.Probe probe:probes) {
                if(probe==null||probe.consumer==null||!probe.consumer.matches("[A-Za-z0-9_-]{1,64}")||probe.event==null
                        ||probe.event.eventId==null||!probe.event.eventId.matches("[0-9a-f-]{36}")||probe.event.type==null||probe.event.payload==null)
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                EventHandler handler=consumers.get(probe.consumer);
                String state=Arrays.asList("stayora-hotel-search","stayora-reserve-close").contains(probe.consumer)?"NOT_REQUIRED":"RETRY";
                if(handler!=null) {
                    if(!Arrays.asList(handler.tags().split(" \\|\\| ")).contains(probe.event.type))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                    boolean receipt=jdbc.queryForObject("SELECT COUNT(*) FROM event_consumption WHERE consumer_name=? AND event_id=?",Long.class,probe.consumer,probe.event.eventId)>0;
                    try { state=receipt&&handler.hasBusinessResult(probe.event)?"VERIFIED":"MISSING"; }
                    catch(IllegalArgumentException invalid) { state="REVIEW_REQUIRED"; }
                }
                result.put(probe.consumer+"/"+probe.event.eventId,state);
            }
            return result;
        }
    }
}
