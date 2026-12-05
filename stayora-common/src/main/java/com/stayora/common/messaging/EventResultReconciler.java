package com.stayora.common.messaging;

import com.stayora.common.BatchDrain;
import com.stayora.common.payment.PaymentPeer;
import com.stayora.common.traffic.TrafficControl;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.*;
import javax.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;

public class EventResultReconciler {
    private static final Logger LOG=LoggerFactory.getLogger(EventResultReconciler.class);
    private static final String NOW="UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Outbox outbox;
    private final PaymentPeer peer;
    private final RestTemplate http;
    private final Environment environment;
    private final ObjectProvider<TrafficControl> traffic;
    private final BoundedWorker worker;

    public EventResultReconciler(JdbcTemplate jdbc,TransactionTemplate tx,Outbox outbox,RestTemplateBuilder builder,
            MeterRegistry metrics,Environment environment,ObjectProvider<TrafficControl> traffic,
            @Value("${STAYORA_PAYMENT_SECRET:}") String secret) {
        this.jdbc=jdbc;this.tx=tx;this.outbox=outbox;this.peer=new PaymentPeer(secret);this.environment=environment;this.traffic=traffic;
        this.http=builder.setConnectTimeout(java.time.Duration.ofMillis(600)).setReadTimeout(java.time.Duration.ofMillis(1500)).build();
        worker=new BoundedWorker("event-result-reconcile",metrics);
    }
    @Scheduled(initialDelay=15000,fixedDelayString="${STAYORA_EVENT_RECONCILE_MS:30000}")
    public void enqueue(){worker.submit(()->{try{run();}catch(RuntimeException failure){LOG.warn("Event result scan deferred",failure);}});}
    @PreDestroy public void close(){worker.close();}

    /** Backfill only the migration-time snapshot. New events register in their business transaction. */
    private void backfill() {
        tx.executeWithoutResult(status->{
            Map<String,Object> cursor=jdbc.queryForMap("SELECT * FROM event_result_cursor WHERE id=1 FOR UPDATE");
            if(((Number)cursor.get("complete")).intValue()!=0)return;
            List<Map<String,Object>> rows=jdbc.queryForList("SELECT event_id,event_type,created_ms,delay_level FROM outbox_event "
                    +"WHERE created_ms<=? AND (created_ms>? OR (created_ms=? AND event_id>?)) ORDER BY created_ms,event_id LIMIT 100",
                    cursor.get("until_ms"),cursor.get("after_ms"),cursor.get("after_ms"),cursor.get("after_id"));
            for(Map<String,Object> row:rows) outbox.registerResults(row.get("event_id").toString(),row.get("event_type").toString(),
                    ((Number)row.get("created_ms")).longValue(),((Number)row.get("delay_level")).intValue());
            if(rows.isEmpty()) jdbc.update("UPDATE event_result_cursor SET complete=1 WHERE id=1");
            else {Map<String,Object> last=rows.get(rows.size()-1);jdbc.update("UPDATE event_result_cursor SET after_ms=?,after_id=? WHERE id=1",last.get("created_ms"),last.get("event_id"));}
        });
    }
    public Map<String,Integer> run() {
        // Bounded backfill and bounded work have separate budgets, so historical records cannot starve new checks.
        long seedDeadline=System.nanoTime()+500000000L;
        for(int page=0;page<100&&System.nanoTime()<seedDeadline;page++) {
            if(jdbc.queryForObject("SELECT complete FROM event_result_cursor WHERE id=1",Integer.class)!=0)break;
            backfill();
        }
        long cutoff=jdbc.queryForObject("SELECT "+NOW,Long.class);
        String batch=UUID.randomUUID().toString();int[] counts={0,0,0};
        BatchDrain.run(5000,()->{
            List<Work> claimed=claim(cutoff,batch);
            Map<String,List<Work>> groups=new LinkedHashMap<>();for(Work row:claimed)groups.computeIfAbsent(row.service,k->new ArrayList<>()).add(row);
            return new ArrayList<>(groups.values());
        },group->{
          // Finish and persist an entire bounded peer batch, even if the time budget expires during its I/O.
          // Unvisited peer batches keep their short lease; one slow peer cannot discard healthy probe results.
          probe(group);
          int[] saved=persist(group,batch);
          for(int i=0;i<counts.length;i++)counts[i]+=saved[i];
        });
        Map<String,Integer> result=new LinkedHashMap<>();result.put("checked",counts[0]);result.put("verified",counts[1]);result.put("replayed",counts[2]);return result;
    }
    private List<Work> claim(long cutoff,String batch) {
        for(int collision=0;collision<3;collision++) {
            List<Work> rows=page(cutoff,false);
            if(rows.isEmpty())rows=page(cutoff,true);
            if(rows.isEmpty())return Collections.emptyList();
            String keys=keys(rows);List<Object> arguments=new ArrayList<>();
            arguments.add(batch);arguments.add(cutoff);addKeys(arguments,rows);
            int changed=jdbc.update("UPDATE event_result_check SET batch_id=?,attempts=attempts+1,next_check_ms="+NOW+"+30000 "
                    +"WHERE next_check_ms<=? AND (event_id,consumer_name) IN ("+keys+")",arguments.toArray());
            if(changed==0)continue;
            arguments.clear();arguments.add(batch);addKeys(arguments,rows);
            Set<String> owned=new HashSet<>(jdbc.query("SELECT event_id,consumer_name FROM event_result_check WHERE batch_id=? "
                    +"AND (event_id,consumer_name) IN ("+keys+")",(r,i)->r.getString("consumer_name")+"/"+r.getString("event_id"),arguments.toArray()));
            List<Work> claimed=new ArrayList<>();for(Work row:rows)if(owned.contains(row.group+"/"+row.event.eventId))claimed.add(row);
            if(!claimed.isEmpty())return claimed;
        }
        return Collections.emptyList();
    }
    private int[] persist(List<Work> rows,String batch) {
        // Only database work is transactional. A peer request never holds these locks or a connection.
        return tx.execute(status->{
            int verified=0,replayed=0;List<Object> arguments=new ArrayList<>();StringJoiner values=new StringJoiner(" UNION ALL ");
            for(Work row:rows) {
                String state=row.result==null?"RETRY":row.result;
                if("VERIFIED".equals(state))verified++;
                if("MISSING".equals(state)&&outbox.replayUnconfirmed(row.event.eventId))replayed++;
                values.add("SELECT CAST(? AS CHAR CHARACTER SET ascii) AS event_id,CAST(? AS CHAR CHARACTER SET ascii) AS consumer_name,"
                        +"CAST(? AS CHAR CHARACTER SET ascii) AS result_state,CAST(? AS CHAR CHARACTER SET ascii) AS result_reason,? AS retry_delay");
                Collections.addAll(arguments,row.event.eventId,row.group,state,reason(state),
                        ("VERIFIED".equals(state)||"NOT_REQUIRED".equals(state))?60000:30000);
            }
            arguments.add(batch);
            int changed=jdbc.update("UPDATE event_result_check c JOIN ("+values+") p ON p.event_id=c.event_id AND p.consumer_name=c.consumer_name "
                    +"SET c.reason=IF(p.result_state='RETRY' AND c.status='REVIEW_REQUIRED',c.reason,p.result_reason),"
                    +"c.status=IF(p.result_state='RETRY' AND c.status='REVIEW_REQUIRED',c.status,p.result_state),"
                    +"c.checked_ms="+NOW+",c.next_check_ms="+NOW+"+p.retry_delay WHERE c.batch_id=?",arguments.toArray());
            return new int[]{changed,changed==rows.size()?verified:0,replayed};
        });
    }
    private static String keys(List<Work> rows) {return String.join(",",Collections.nCopies(rows.size(),"(?,?)"));}
    private static void addKeys(List<Object> arguments,List<Work> rows) {for(Work row:rows){arguments.add(row.event.eventId);arguments.add(row.group);}}
    private static String reason(String state) {
        switch(state){case "VERIFIED":return "MATCHED";case "NOT_REQUIRED":return "CONSUMER_DISABLED";
            case "MISSING":return "BUSINESS_RESULT_MISSING";case "REVIEW_REQUIRED":return "INVALID_EVENT_PAYLOAD";default:return "PEER_UNAVAILABLE";}
    }
    private List<Work> page(long cutoff,boolean healthy) {
        return jdbc.query("SELECT c.event_id,c.consumer_name,c.target_service,e.* FROM event_result_check c "
                +"JOIN outbox_event e ON e.event_id=c.event_id WHERE c.next_check_ms<=? AND c.status "
                +(healthy?"IN":"NOT IN")+" ('VERIFIED','NOT_REQUIRED') "
                +"AND e.status='SENT' ORDER BY c.next_check_ms,c.event_id,c.consumer_name LIMIT 100",(r,i)->{
            EventEnvelope event=new EventEnvelope();event.eventId=r.getString("event_id");event.type=r.getString("event_type");
            event.aggregateId=r.getString("aggregate_id");event.payload=r.getString("payload");event.schemaVersion=r.getInt("schema_version");
            event.createdMs=r.getLong("created_ms");return new Work(r.getString("consumer_name"),r.getString("target_service"),event);
        },cutoff);
    }
    private void probe(List<Work> work) {
        String service=work.get(0).service;
        String address=environment.getProperty("STAYORA_EVENT_"+service.toUpperCase(Locale.ROOT)+"_URL",defaults(service));
        List<EventResults.Probe> probes=new ArrayList<>();for(Work row:work)probes.add(new EventResults.Probe(row.group,row.event));
        try {
            java.util.function.Supplier<Map> request=()->http.postForObject(address+"/internal/events/receipts",new HttpEntity<>(probes,peer.headers()),Map.class);
            TrafficControl guard=traffic.getIfAvailable();
            Map<?,?> response=guard==null?request.get():guard.dependency("marketing".equals(service)?"marketing.peer":("pay".equals(service)?"payment.peer":("hotel".equals(service)?"catalog.read":"reserve.peer")),request);
            if(response!=null)for(Work row:work) {Object value=response.get(row.group+"/"+row.event.eventId);if(Arrays.asList("VERIFIED","MISSING","NOT_REQUIRED","REVIEW_REQUIRED","RETRY").contains(value))row.result=value.toString();}
        } catch(RuntimeException unavailable) {LOG.warn("Event result peer unavailable service={}",service);}
    }
    private static String defaults(String service) {
        switch(service){case "hotel":return "http://hotel-service:18182";case "reserve":return "http://reserve-service:18183";
            case "pay":return "http://pay-service:18184";case "marketing":return "http://marketing-service:18185";default:throw new IllegalArgumentException("Unknown target");}
    }
    public List<Map<String,Object>> results(String aggregate) {
        return jdbc.queryForList("SELECT c.*,e.aggregate_id,e.event_type FROM event_result_check c JOIN outbox_event e ON e.event_id=c.event_id "
                +"WHERE e.aggregate_id=? ORDER BY e.created_ms DESC,c.consumer_name LIMIT 100",aggregate);
    }
    private static final class Work {
        final String group,service;final EventEnvelope event;String result;
        Work(String group,String service,EventEnvelope event){this.group=group;this.service=service;this.event=event;}
    }
}
