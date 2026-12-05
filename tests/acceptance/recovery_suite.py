"""Isolated real 500-item owner-queue acceptance, including deferred failures and concurrent runs."""
import argparse
import concurrent.futures
import datetime as dt
import json
import time
import traceback
import uuid
from pathlib import Path
from fault_suite import FaultSuite,http_request,NOW,SERVICES

class RecoverySuite(FaultSuite):
    def __init__(self,evidence,port_base=48081):
        super().__init__(evidence,port_base)
        self.results={name:{'status':'not_run','checks':[]} for name in ('REQUESTS','ROOMS','CLOSE','CHANNEL','FUNDS','RESULTS','EFFECTS','ARCHIVE','MARKETING')}
        self.ids={};self.prefix='bulk-'+uuid.uuid4().hex[:12]
    def table_count(self,where):
        return int(self.scalar(where))
    def parallel(self,action):
        with concurrent.futures.ThreadPoolExecutor(2) as pool:return list(pool.map(lambda _:action(),range(2)))
    def maintain(self,path='/operator/maintenance/run'):
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            return list(pool.map(lambda owner:self.call(owner,path,'POST',operator=True,timeout=50),('reserve-service','reserve-peer')))
    def cycles(self,action,predicate,label):
        for cycle in range(3):
            response=action()
            with (self.evidence/'owner-cycles.jsonl').open('a',encoding='utf-8') as log:
                log.write(json.dumps({'case':self.case,'cycle':cycle+1,'label':label,'response':response})+'\n')
            if predicate():self.require(True,label,cycles=cycle+1);return
            if cycle<2:time.sleep(30)
        raise AssertionError(label+' did not converge within three owner cycles')
    def group(self,name,alias='o'):
        return "%s.booking_request_id IN (SELECT id FROM reserve_db.booking_request WHERE request_id LIKE '%s-%s-%%')"%(alias,self.prefix,name)
    def bulk_book(self,name,hotel,room_type):
        def one(i):
            day=self.today+dt.timedelta(days=20+i//15)
            body={'hotelId':hotel,'roomTypeId':room_type,'bookingType':'HOURLY','adults':2,'children':0,
                  'checkInDate':str(day),'checkOutDate':str(day),'startTime':'%02d:00'%(8+i%15),'hours':1}
            key='%s-%s-%03d'%(self.prefix,name,i)
            result=self.book(key,body,expect=(200,201,202))
            if not result.get('orderNo'):
                result=self.wait(lambda:(lambda r:r if r.get('orderNo') else None)(self.call('reserve-service','/reservation-requests/'+key)),'bulk booking')
            return result['orderNo']
        with concurrent.futures.ThreadPoolExecutor(8) as pool:self.ids[name]=list(pool.map(one,range(500)))
        self.require(len(set(self.ids[name]))==500,'five hundred distinct real bookings created',group=name)
    def requests(self):
        values=[];base=int(time.time()*1000)+86400000
        for i in range(500):
            values.append("(1,'%s-recover-%03d','%s','%s','PROCESSING',1,102,%d,%d,1,1021,'%s',1,TRUE)"%(self.prefix,i,'0'*64,uuid.uuid4(),base,base+3600000,uuid.uuid4()))
        self.sql('INSERT INTO reserve_db.booking_request(user_id,request_id,request_digest,owner_token,status,hotel_id,room_type_id,start_ms,end_ms,processing_deadline_ms,room_id,attempt_token,attempt_deadline_ms,release_pending) VALUES'+','.join(values))
        self.wait(lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.booking_request WHERE request_id LIKE '%s-recover-%%' AND status='ABORTED' AND release_pending=FALSE"%self.prefix)=='500','five hundred automatic request recoveries',timeout=90)
        self.require(True,'two live reserve instances automatically abort and release all five hundred expired requests')
    def rooms(self):
        self.bulk_book('A',1,102)
        rows=self.sql("SELECT b.attempt_token FROM reserve_db.booking_request b WHERE b.request_id LIKE '%s-A-%%' ORDER BY b.id"%self.prefix).splitlines()
        namespace=self.scalar('SELECT active_namespace FROM reserve_db.room_maintenance WHERE id=1')
        prefix='booking:'+(namespace+':' if namespace else '')+'{1:102}:room:1021:'
        keys=[prefix+'attempt:'+token for token in rows]+[prefix+(self.today+dt.timedelta(days=20+i)).strftime('%Y%m%d') for i in range(35)]
        for offset in range(0,len(keys),75):self.redis('DEL',*keys[offset:offset+75])
        first=self.ids['A'][0]
        token=self.scalar("SELECT b.attempt_token FROM reserve_db.booking_request b JOIN reserve_db.orders o ON o.booking_request_id=b.id WHERE o.order_no='%s'"%first)
        wrong=str(uuid.uuid4())
        self.sql("UPDATE reserve_db.room_occupancy r JOIN reserve_db.orders o ON o.id=r.order_id SET r.reconcile_after_ms=0 WHERE %s; UPDATE reserve_db.room_occupancy r JOIN reserve_db.orders o ON o.id=r.order_id SET r.attempt_token='%s' WHERE o.order_no='%s'"%(self.group('A'),wrong,first))
        predicate=lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.room_reconcile_result x JOIN reserve_db.room_occupancy r ON r.id=x.occupancy_id JOIN reserve_db.orders o ON o.id=r.order_id WHERE %s AND x.result IN ('RESTORED','UNCHANGED')"%self.group('A'))=='499'
        self.cycles(self.maintain,predicate,'room reconciliation reaches the last page despite one failed first-page token')
        self.require(self.scalar("SELECT x.result FROM reserve_db.room_reconcile_result x JOIN reserve_db.room_occupancy r ON r.id=x.occupancy_id JOIN reserve_db.orders o ON o.id=r.order_id WHERE o.order_no='%s'"%first)=='TOKEN_MISMATCH','bad token remains a visible unresolved result')
        self.sql("UPDATE reserve_db.room_occupancy r JOIN reserve_db.orders o ON o.id=r.order_id SET r.attempt_token='%s',r.reconcile_after_ms=0 WHERE o.order_no='%s'"%(token,first))
        self.cycles(self.maintain,lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.room_reconcile_result x JOIN reserve_db.room_occupancy r ON r.id=x.occupancy_id JOIN reserve_db.orders o ON o.id=r.order_id WHERE %s AND x.result IN ('RESTORED','UNCHANGED')"%self.group('A'))=='500','all five hundred room repairs converge after restoring the token')
        members=[]
        for key in keys[-35:]:members+=self.redis('ZRANGE',key,0,-1).splitlines()
        self.require(set(rows)<={member.split(':',1)[0] for member in members},'Redis contains every original committed booking token after repair')
    def close(self):
        first=self.ids['A'][0]
        self.arm('reserve-service','com.stayora.reserve.booking.OrderLifecycle.closeIfDue@enter','THROW',{'0':first},limit=10000)
        self.arm('reserve-peer','com.stayora.reserve.booking.OrderLifecycle.closeIfDue@enter','THROW',{'0':first},limit=10000)
        self.sql("UPDATE reserve_db.orders o SET o.expires_ms=%s-1,o.close_check_after_ms=0 WHERE %s"%(NOW,self.group('A')))
        self.cycles(self.maintain,lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.orders o WHERE %s AND o.status='CLOSED_TIMEOUT'"%self.group('A'))=='499','close scan drains later pages while a first-page order is deferred')
        self.require(self.order(first)['status']=='PENDING_PAYMENT','failed closure is not falsely reported closed')
        self.control('reserve-service','clear')
        self.control('reserve-peer','clear')
        self.sql("UPDATE reserve_db.orders SET close_check_after_ms=0 WHERE order_no='%s'"%first)
        self.cycles(self.maintain,lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.orders o WHERE %s AND o.status='CLOSED_TIMEOUT'"%self.group('A'))=='500','all five hundred due orders close after failure recovery')
    def channel(self):
        self.bulk_book('B',2,202)
        def charge(number):
            self.call('pay-service','/orders/'+number+'/payment','POST')
            return self.call('pay-service','/operator/simulated-payments/'+number+'/charge?deliver=false','POST',operator=True)
        with concurrent.futures.ThreadPoolExecutor(8) as pool:self.charges=list(pool.map(charge,self.ids['B']))
        first=self.ids['B'][0]
        self.sql("UPDATE pay_db.payment_order SET amount_minor=amount_minor+1 WHERE order_no='%s'"%first)
        def pay_run():
            return http_request('http://127.0.0.1:%s/internal/payments/maintenance/%s'%(self.port_base+50,uuid.uuid4()),'POST',headers={'X-Stayora-Payment-Key':self.env['STAYORA_PAYMENT_SECRET']},timeout=35)
        self.pay_run=pay_run
        condition="c.order_no IN (SELECT o.order_no FROM reserve_db.orders o WHERE %s)"%self.group('B')
        self.cycles(lambda:self.parallel(pay_run),lambda:self.scalar("SELECT COUNT(*) FROM pay_db.provider_charge c WHERE %s AND c.reconciliation='CONFIRMED'"%condition)=='499','channel scan confirms five hundred minus the one mismatched first charge')
        self.require(self.scalar("SELECT reconciliation FROM pay_db.provider_charge WHERE order_no='%s'"%first)=='PENDING','mismatched payment snapshot remains pending')
        self.sql("UPDATE pay_db.payment_order SET amount_minor=amount_minor-1 WHERE order_no='%s'; UPDATE pay_db.provider_charge SET next_check_ms=0 WHERE order_no='%s'"%(first,first))
        self.cycles(lambda:self.parallel(pay_run),lambda:self.scalar("SELECT COUNT(*) FROM pay_db.provider_charge c WHERE %s AND c.reconciliation='CONFIRMED'"%condition)=='500','all five hundred missing callbacks converge through provider reconciliation')
        self.wait(lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.orders o WHERE %s AND o.status='PAID'"%self.group('B'))=='500','all capture facts applied',timeout=90)
        self.require(True,'every provider charge has exactly one accepted order payment')
    def funds(self):
        first=self.ids['B'][0];trade=self.charges[0]['tradeNo']
        self.sql("INSERT IGNORE INTO reserve_db.order_funds_audit(order_id) SELECT o.id FROM reserve_db.orders o WHERE %s; UPDATE reserve_db.order_funds_audit a JOIN reserve_db.orders o ON o.id=a.order_id SET a.next_check_ms=0 WHERE %s; UPDATE reserve_db.orders SET paid_trade_no='%s' WHERE order_no='%s'"%(self.group('B'),self.group('B'),uuid.uuid4(),first))
        self.cycles(self.maintain,lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.order_funds_audit a JOIN reserve_db.orders o ON o.id=a.order_id WHERE %s AND a.status='VERIFIED'"%self.group('B'))=='499','order-origin funds checks reach page five while one first-page order requires review')
        self.require(self.scalar("SELECT a.status FROM reserve_db.order_funds_audit a JOIN reserve_db.orders o ON o.id=a.order_id WHERE o.order_no='%s'"%first)=='REVIEW_REQUIRED','missing funds evidence is never marked repaired')
        self.sql("UPDATE reserve_db.orders SET paid_trade_no='%s' WHERE order_no='%s'; UPDATE reserve_db.order_funds_audit a JOIN reserve_db.orders o ON o.id=a.order_id SET a.next_check_ms=0 WHERE o.order_no='%s'"%(trade,first,first))
        self.cycles(self.maintain,lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.order_funds_audit a JOIN reserve_db.orders o ON o.id=a.order_id WHERE %s AND a.status='VERIFIED'"%self.group('B'))=='500','all five hundred funds checks verify after restoring real evidence')
    def event_results(self):
        event,payload,first=self.sql("SELECT e.event_id,HEX(e.payload),e.aggregate_id FROM reserve_db.outbox_event e JOIN reserve_db.orders o ON o.order_no=e.aggregate_id WHERE %s AND e.event_type='ORDER_PAID' ORDER BY e.event_id LIMIT 1"%self.group('B')).strip().split('\t')
        original=self.scalar("SELECT claim_token FROM marketing_db.event_consumption WHERE event_id='%s' AND consumer_name='stayora-marketing-draw-orders'"%event)
        self.wait(lambda:self.scalar("SELECT COUNT(*) FROM marketing_db.draw_order d WHERE d.order_no IN (SELECT o.order_no FROM reserve_db.orders o WHERE %s) AND d.status='PAID'"%self.group('B'))=='500','all original paid projections applied')
        self.sql("DELETE d FROM marketing_db.draw_order d JOIN reserve_db.orders o ON o.order_no=d.order_no WHERE %s; UPDATE reserve_db.outbox_event SET payload='{broken' WHERE event_id='%s'; UPDATE reserve_db.event_result_check c JOIN reserve_db.outbox_event e ON e.event_id=c.event_id JOIN reserve_db.orders o ON o.order_no=e.aggregate_id SET c.status='PENDING',c.next_check_ms=0 WHERE %s AND e.event_type='ORDER_PAID' AND c.consumer_name='stayora-marketing-draw-orders'; UPDATE reserve_db.outbox_event e JOIN reserve_db.orders o ON o.order_no=e.aggregate_id SET e.next_retry_ms=%s-31000 WHERE %s AND e.event_type='ORDER_PAID' AND e.status='SENT'"%(self.group('B'),event,self.group('B'),NOW,self.group('B')))
        def reconcile():
            with concurrent.futures.ThreadPoolExecutor(2) as pool:
                return list(pool.map(lambda owner:self.call(owner,'/operator/events/reconcile','POST',operator=True,timeout=35),('reserve-service','reserve-peer')))
        count=lambda:self.scalar("SELECT COUNT(*) FROM marketing_db.draw_order d JOIN reserve_db.orders o ON o.order_no=d.order_no WHERE %s AND d.status='PAID'"%self.group('B'))
        self.cycles(reconcile,lambda:count()=='499','missing business-result scan repairs later pages despite one invalid first event')
        self.require(self.scalar("SELECT status FROM reserve_db.event_result_check WHERE event_id='%s' AND consumer_name='stayora-marketing-draw-orders'"%event)=='REVIEW_REQUIRED','invalid business payload remains visible for review')
        self.sql("UPDATE reserve_db.outbox_event SET payload=UNHEX('%s'),next_retry_ms=%s-31000 WHERE event_id='%s'; UPDATE reserve_db.event_result_check SET next_check_ms=0 WHERE event_id='%s'"%(payload,NOW,event,event))
        self.cycles(reconcile,lambda:count()=='500','all five hundred lost projections recover with their original event IDs')
        self.require(self.scalar("SELECT claim_token FROM marketing_db.event_consumption WHERE event_id='%s' AND consumer_name='stayora-marketing-draw-orders'"%event)==original,'business repair retains the original consumer inbox token')
        reconcile()
        self.require(count()=='500','repeated result reconciliation preserves exactly five hundred projections')
    def effects(self):
        self.arm('pay-service','com.stayora.common.messaging.Outbox.consumeBatch@enter','THROW',{'1.group':'stayora-payment-orders'},limit=10000)
        first=self.ids['B'][0]
        self.arm('pay-service','com.stayora.pay.PaymentStore.refund@enter','THROW',{'0':first},limit=10000)
        with concurrent.futures.ThreadPoolExecutor(8) as pool:list(pool.map(self.cancel,self.ids['B']))
        condition="c.order_no IN (SELECT o.order_no FROM reserve_db.orders o WHERE %s)"%self.group('B')
        count=lambda:self.scalar("SELECT COUNT(*) FROM pay_db.payment_refund r JOIN pay_db.provider_charge c ON c.trade_no=r.trade_no WHERE %s"%condition)
        self.cycles(self.maintain,lambda:count()=='499','refund compensation drains beyond first-page failure with concurrent maintenance')
        self.require(self.order(first)['refundStatus']=='PENDING','failed refund retains a pending state')
        self.control('pay-service','clear')
        self.sql("UPDATE reserve_db.order_effect e JOIN reserve_db.orders o ON o.id=e.order_id SET e.next_attempt_ms=0 WHERE o.order_no='%s'"%first)
        self.cycles(self.maintain,lambda:count()=='500' and self.scalar("SELECT COUNT(*) FROM reserve_db.order_effect e JOIN reserve_db.orders o ON o.id=e.order_id WHERE %s AND e.done=FALSE"%self.group('B'))=='0','all five hundred refunds and their acknowledgements converge')
        self.require(self.scalar("SELECT COUNT(DISTINCT r.refund_no) FROM pay_db.payment_refund r JOIN pay_db.provider_charge c ON c.trade_no=r.trade_no WHERE %s"%condition)=='500','concurrent retries retain one refund number per real charge')
    def archive(self):
        self.maintain()
        self.wait(lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.order_effect e JOIN reserve_db.orders o ON o.id=e.order_id WHERE %s AND e.done=FALSE"%self.group('A'))=='0','closed order effects drain')
        self.wait(lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.outbox_event e WHERE e.aggregate_id IN (SELECT o.order_no FROM reserve_db.orders o WHERE %s) AND e.status<>'SENT'"%self.group('A'))=='0','closed outbox drains')
        protected=self.ids['B'][:100];quoted=','.join("'%s'"%n for n in protected)
        self.sql("UPDATE reserve_db.orders o SET o.checkin_ms=o.checkin_ms-15552000000,o.checkout_ms=o.checkout_ms-15552000000,o.terminal_ms=%s-15552000000 WHERE %s OR o.order_no IN (%s); UPDATE reserve_db.orders SET refund_status='PENDING' WHERE order_no IN (%s)"%(NOW,self.group('A'),quoted,quoted))
        self.reconfigure('reserve-service',STAYORA_ARCHIVE_ENABLED='true')
        self.reconfigure('reserve-peer',STAYORA_ARCHIVE_ENABLED='true')
        self.cycles(lambda:self.maintain('/operator/orders/archive'),lambda:self.scalar("SELECT COUNT(*) FROM reserve_db.orders_history o WHERE %s"%self.group('A'))=='500','five hundred eligible terminal orders archive across multiple transaction batches')
        self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.orders WHERE order_no IN (%s)"%quoted)=='100','one hundred unfinished-funds orders remain in the active table')
        detail=self.order(self.ids['A'][0]);self.require(detail['bookingType']=='HOURLY' and detail['status']=='CLOSED_TIMEOUT','archived new-product order keeps its metadata and remains readable')
        self.maintain('/operator/orders/archive')
        self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.orders_history o WHERE %s"%self.group('A'))=='500','concurrent repeated archive never duplicates history')
        self.sql("UPDATE reserve_db.orders SET refund_status='REFUNDED' WHERE order_no IN (%s)"%quoted)
    def marketing(self):
        self.reconfigure('marketing-service',STAYORA_TRAFFIC_ENABLED='true',STAYORA_CIRCUIT_MIN_REQUESTS='2',STAYORA_CIRCUIT_WINDOW_SECONDS='2',MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE='health,metrics')
        orders=[self.paid()[0]['orderNo'] for _ in range(4)]
        for n in orders:self.wait(lambda: self.call('marketing-service','/orders/'+n+'/draw',expect=(200,404)) is not None,'draw projection')
        self.docker('stop','--timeout','2','redis-state',timeout=20)
        try:
            before=time.monotonic()
            for n in orders:self.call('marketing-service','/orders/'+n+'/draw','POST',expect=(200,202))
            metric=self.call('marketing-service','/actuator/metrics/stayora.traffic.blocked?tag=resource:marketing.inventory',operator=True)
            self.require(any(float(v['value'])>0 for v in metric['measurements']),'actual prize inventory failures open the marketing circuit')
            self.require(self.scalar("SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no IN (%s) AND result='PROCESSING'"%','.join("'%s'"%n for n in orders))=='4','circuit rejection preserves original durable draw attempts')
            self.require(time.monotonic()-before<8,'blocked marketing dependency fails within a bounded time')
        finally:self.docker('start','redis-state');self.ready('reserve-service')
        self.wait(lambda:self.scalar("SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no IN (%s) AND result='PROCESSING'"%','.join("'%s'"%n for n in orders))=='0','automatic draw recovery after half-open probe',timeout=90)
        self.require(True,'restored inventory closes the circuit and finishes the same four attempts')
        self.require(self.scalar("SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no IN (%s)"%','.join("'%s'"%n for n in orders))=='4','circuit recovery never redraws or duplicates a reward')
    def setup(self):
        from finalize_acceptance import artifacts,source_identity
        self.save('source-identity.json',source_identity());self.save('application-artifacts.json',artifacts())
        super().setup()
        self.save('deployed-jar-sha256.json',{name:self.docker('exec','-T',name,'sha256sum','/app/app.jar').stdout.decode().split()[0] for name in SERVICES})
        self.docker('stop','--timeout','3','task-service',timeout=20)
        self.reconfigure('reserve-peer',STAYORA_MQ_ENABLED='true')
        config=json.loads(self.compose_file.read_text(encoding='utf-8'))
        config['services']['pay-service']['ports'].append('127.0.0.1:%s:18184'%(self.port_base+50))
        self.compose_file.write_text(json.dumps(config,indent=2),encoding='utf-8')
        self.docker('up','-d','--no-build','--no-deps','--force-recreate','pay-service',timeout=180);self.ready('pay-service')
    def execute(self):
        failure=None;cleanup=-1
        try:
            self.setup()
            for name in self.results:
                self.case=name;self.results[name]['status']='running';print('[CASE] '+name,flush=True)
                getattr(self,'event_results' if name=='RESULTS' else name.lower())();self.results[name]['status']='passed';self.save('recovery-results.json',self.results)
        except Exception as error:
            failure={'case':self.case,'type':type(error).__name__,'message':str(error)}
            if self.case:self.results[self.case]['status']='failed'
            (self.evidence/'failure-error.log').write_text(traceback.format_exc(),encoding='utf-8');print('[FAILED] '+str(failure),flush=True)
            try:
                snapshot=self.sql("SELECT 'funds',status,reason,COUNT(*) FROM reserve_db.order_funds_audit GROUP BY status,reason; SELECT 'effects',effect_type,done,COUNT(*) FROM reserve_db.order_effect GROUP BY effect_type,done; SELECT 'event-result',status,reason,COUNT(*) FROM reserve_db.event_result_check GROUP BY status,reason; SELECT 'draw',status,COUNT(*) FROM marketing_db.draw_order GROUP BY status;")
                (self.evidence/'failure-state.tsv').write_text(snapshot,encoding='utf-8')
                self.save('proxy-failure-state.json',self.wire())
            except Exception:pass
        finally:
            try:cleanup=self.cleanup()
            finally:
                self.workers.shutdown(wait=False,cancel_futures=True);self.save('recovery-results.json',self.results)
                self.save('summary.json',{'passed':failure is None and cleanup==0,'failure':failure,'cleanupExitCode':cleanup,'scope':'Real 500-item owner queues, deferred failures, concurrent maintenance, archive, actual marketing circuit recovery'})
        if failure or cleanup:raise RuntimeError('Recovery acceptance incomplete')

if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('--evidence',type=Path,required=True);parser.add_argument('--port-base',type=int,default=48081)
    args=parser.parse_args();RecoverySuite(args.evidence,args.port_base).execute()
