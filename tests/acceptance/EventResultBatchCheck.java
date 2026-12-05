package com.stayora.common.messaging;

import com.fasterxml.jackson.databind.*;
import com.stayora.common.traffic.TrafficControl;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.core.env.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.*;

/** Actual MySQL dialect and ownership checks. All three tables are connection-local temporary shadows. */
public class EventResultBatchCheck {
    public static void main(String[] arguments) throws Exception {
        ObjectMapper json=new ObjectMapper();JsonNode configuration=json.readTree(System.in);
        Map<String,Object> report=new LinkedHashMap<>();List<String> checks=new ArrayList<>();report.put("passed",false);report.put("checks",checks);
        Path output=Paths.get(configuration.path("report").asText());
        Connection connection=DriverManager.getConnection(configuration.path("url").asText(),"root",configuration.path("password").asText());
        SingleConnectionDataSource dataSource=new SingleConnectionDataSource(connection,true);
        SimpleMeterRegistry metrics=new SimpleMeterRegistry();HttpServer server=null;EventResultReconciler reconciler=null;
        try {
            CountingJdbc jdbc=new CountingJdbc(dataSource);
            for(String table:Arrays.asList("outbox_event","event_result_check","event_result_cursor")) {
                String ddl=jdbc.queryForMap("SHOW CREATE TABLE "+table).get("Create Table").toString();
                ddl=ddl.replaceFirst("CREATE TABLE","CREATE TEMPORARY TABLE")
                        .replaceAll("(?m)^\\s+CONSTRAINT[^\\n]*\\n","").replaceAll(",\\s*\\)",")");
                jdbc.execute(ddl);
            }
            jdbc.update("INSERT INTO event_result_cursor(id,until_ms,after_ms,after_id,complete) VALUES(1,0,0,'',1)");
            TransactionTemplate tx=new TransactionTemplate(new DataSourceTransactionManager(dataSource));
            Outbox outbox=new Outbox(jdbc,tx,json,true);List<Outbox.NewEvent> events=new ArrayList<>();
            for(int i=0;i<100;i++) {
                Map<String,Object> payload=new LinkedHashMap<>();payload.put("orderNo","temporary-batch-"+i);payload.put("userId",1);payload.put("orderVersion",2);
                events.add(new Outbox.NewEvent("ORDER_PAID","temporary-batch-"+i,payload,0));
            }
            List<String> ids=tx.execute(status->outbox.appendBatch(events));
            jdbc.update("UPDATE outbox_event SET status='SENT',next_retry_ms=0");jdbc.update("UPDATE event_result_check SET next_check_ms=0");
            jdbc.update("UPDATE event_result_check SET status='REVIEW_REQUIRED',reason='KEEP_REVIEW' WHERE event_id=?",ids.get(0));
            AtomicBoolean outage=new AtomicBoolean(),outsideTransaction=new AtomicBoolean(true);
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
            server.createContext("/internal/events/receipts",exchange->{
                try {
                    Map<String,String> replies=new LinkedHashMap<>();
                    for(JsonNode probe:json.readTree(exchange.getRequestBody())) {
                        String id=probe.path("event").path("eventId").asText();
                        replies.put(probe.path("consumer").asText()+"/"+id,id.equals(ids.get(0))?"RETRY":(id.equals(ids.get(1))?"MISSING":"VERIFIED"));
                    }
                    byte[] body=json.writeValueAsBytes(replies);exchange.getResponseHeaders().add("Content-Type","application/json");
                    exchange.sendResponseHeaders(outage.get()?503:200,body.length);exchange.getResponseBody().write(body);
                } finally {exchange.close();}
            });
            server.start();StandardEnvironment environment=new StandardEnvironment();
            environment.getPropertySources().addFirst(new MapPropertySource("test",Collections.<String,Object>singletonMap(
                    "STAYORA_EVENT_MARKETING_URL","http://127.0.0.1:"+server.getAddress().getPort())));
            RestTemplateBuilder builder=new RestTemplateBuilder().additionalInterceptors((request,body,execution)->{
                if(TransactionSynchronizationManager.isActualTransactionActive())outsideTransaction.set(false);
                return execution.execute(request,body);
            });
            reconciler=new EventResultReconciler(jdbc,tx,outbox,builder,metrics,environment,
                    new DefaultListableBeanFactory().getBeanProvider(TrafficControl.class),"12345678901234567890123456789012");
            jdbc.writes=0;Map<String,Integer> first=reconciler.run();report.put("first",first);report.put("firstLedgerWrites",jdbc.writes);
            require(first.get("checked")==100&&first.get("verified")==98&&first.get("replayed")==1,"actual MySQL processes one hundred mixed results",checks);
            require(jdbc.writes==2,"one hundred results use two ledger writes",checks);
            require("KEEP_REVIEW".equals(jdbc.queryForObject("SELECT reason FROM event_result_check WHERE event_id=?",String.class,ids.get(0))),"retry preserves existing review reason",checks);
            require("PENDING".equals(jdbc.queryForObject("SELECT status FROM outbox_event WHERE event_id=?",String.class,ids.get(1)))
                    &&jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event",Integer.class)==100,"missing result requeues the original event without a new identity",checks);
            outage.set(true);jdbc.update("UPDATE outbox_event SET status='SENT'");jdbc.update("UPDATE event_result_check SET next_check_ms=0");jdbc.writes=0;
            Map<String,Integer> second=reconciler.run();report.put("unavailablePeer",second);
            require(second.get("checked")==100&&second.get("verified")==0&&jdbc.queryForObject("SELECT COUNT(*) FROM event_result_check WHERE status='RETRY'",Integer.class)==99,
                    "unavailable peer leaves results retryable instead of verified",checks);
            require("KEEP_REVIEW".equals(jdbc.queryForObject("SELECT reason FROM event_result_check WHERE event_id=?",String.class,ids.get(0))),"peer outage cannot erase a known review",checks);
            require(outsideTransaction.get(),"remote probes execute outside database transactions",checks);
            report.put("passed",true);
        } finally {
            if(reconciler!=null)reconciler.close();if(server!=null)server.stop(0);metrics.close();dataSource.destroy();
            Files.createDirectories(output.getParent());Files.write(output,json.writerWithDefaultPrettyPrinter().writeValueAsBytes(report));
        }
        System.out.println("PASS actual MySQL event-result batching: "+checks.size()+" checks; connection-local temporary tables removed");
    }
    private static void require(boolean result,String name,List<String> checks){if(!result)throw new AssertionError(name);checks.add(name);}
    private static final class CountingJdbc extends JdbcTemplate {
        int writes;CountingJdbc(SingleConnectionDataSource source){super(source);}
        @Override public int update(String sql,Object... args){if(sql.startsWith("UPDATE event_result_check"))writes++;return super.update(sql,args);}
    }
}
