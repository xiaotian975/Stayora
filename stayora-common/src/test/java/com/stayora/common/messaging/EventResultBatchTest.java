package com.stayora.common.messaging;

import com.fasterxml.jackson.databind.*;
import com.stayora.common.traffic.TrafficControl;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.core.env.*;
import org.springframework.jdbc.core.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import static org.junit.Assert.*;

public class EventResultBatchTest {
    @Test public void hundredHealthyResultsUseTwoWritesAndOneShortPersistenceTransaction() throws Exception { verify(200,"VERIFIED",100); }
    @Test public void peerFailureKeepsAHundredResultsRetryableWithoutPerRowCommits() throws Exception { verify(503,"RETRY",0); }

    private void verify(int responseStatus,String expected,int verified) throws Exception {
        ObjectMapper json=new ObjectMapper();Transactions transactions=new Transactions();
        Database database=new Database(transactions);AtomicInteger requests=new AtomicInteger();
        SimpleMeterRegistry metrics=new SimpleMeterRegistry();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
        server.createContext("/internal/events/receipts",exchange->{
            try {
                JsonNode probes=json.readTree(exchange.getRequestBody());assertEquals(100,probes.size());
                Map<String,String> results=new LinkedHashMap<>();
                for(JsonNode probe:probes)results.put(probe.path("consumer").asText()+"/"+probe.path("event").path("eventId").asText(),"VERIFIED");
                byte[] body=json.writeValueAsBytes(results);exchange.getResponseHeaders().add("Content-Type","application/json");
                exchange.sendResponseHeaders(responseStatus,body.length);exchange.getResponseBody().write(body);
            } finally {exchange.close();}
        });
        server.start();EventResultReconciler reconciler=null;
        try {
            StandardEnvironment environment=new StandardEnvironment();
            environment.getPropertySources().addFirst(new MapPropertySource("test",Collections.<String,Object>singletonMap(
                    "STAYORA_EVENT_MARKETING_URL","http://127.0.0.1:"+server.getAddress().getPort())));
            RestTemplateBuilder builder=new RestTemplateBuilder().additionalInterceptors((request,body,execution)->{
                assertFalse("Peer I/O must be outside the database transaction",transactions.active.get());
                requests.incrementAndGet();return execution.execute(request,body);
            });
            TransactionTemplate tx=new TransactionTemplate(transactions);
            reconciler=new EventResultReconciler(database,tx,new Outbox(database,tx,json,true),builder,metrics,environment,
                    new DefaultListableBeanFactory().getBeanProvider(TrafficControl.class),"12345678901234567890123456789012");
            Map<String,Integer> result=reconciler.run();
            assertEquals(Integer.valueOf(100),result.get("checked"));assertEquals(Integer.valueOf(verified),result.get("verified"));
            assertEquals(1,requests.get());assertEquals(2,database.writes);assertEquals(1,transactions.commits);
            assertEquals(501,database.persisted.length);
            for(int i=0;i<100;i++)assertEquals(expected,database.persisted[i*5+2]);
        } finally {if(reconciler!=null)reconciler.close();server.stop(0);metrics.close();}
    }
    private static final class Transactions implements PlatformTransactionManager {
        final ThreadLocal<Boolean> active=ThreadLocal.withInitial(()->false);int commits;
        public TransactionStatus getTransaction(TransactionDefinition definition){active.set(true);return new SimpleTransactionStatus();}
        public void commit(TransactionStatus status){commits++;active.set(false);}
        public void rollback(TransactionStatus status){active.set(false);}
    }
    private static final class Database extends JdbcTemplate {
        final Transactions transactions;boolean leased;int writes;Object[] persisted;
        Database(Transactions transactions){this.transactions=transactions;}
        @Override public <T>T queryForObject(String sql,Class<T> type){return type.cast(type==Integer.class?Integer.valueOf(1):(Object)Long.valueOf(1000));}
        @Override public int update(String sql,Object... args) {
            writes++;
            if(sql.startsWith("UPDATE event_result_check SET batch_id=")){assertFalse(transactions.active.get());leased=true;return 100;}
            if(sql.startsWith("UPDATE event_result_check c JOIN")){assertTrue(transactions.active.get());persisted=args;return 100;}
            throw new AssertionError(sql);
        }
        @Override public <T>List<T> query(String sql,RowMapper<T> mapper,Object... args) {
            if(sql.startsWith("SELECT c.event_id")&&leased)return Collections.emptyList();
            List<T> rows=new ArrayList<>();
            for(int i=0;i<100;i++) {
                final String id=UUID.nameUUIDFromBytes(("result-"+i).getBytes(StandardCharsets.UTF_8)).toString();
                ResultSet row=(ResultSet)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{ResultSet.class},(proxy,method,arguments)->{
                    if(method.getName().equals("getLong"))return 1L;
                    if(method.getName().equals("getInt"))return 1;
                    if(method.getName().equals("getString"))switch(arguments[0].toString()) {
                        case "event_id":case "aggregate_id":return id;
                        case "consumer_name":return "stayora-marketing-draw-orders";
                        case "target_service":return "marketing";
                        case "event_type":return "ORDER_PAID";
                        case "payload":return "{}";
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
                try{rows.add(mapper.mapRow(row,i));}catch(java.sql.SQLException error){throw new IllegalStateException(error);}
            }
            return rows;
        }
    }
}
