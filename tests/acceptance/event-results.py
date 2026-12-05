"""Real automatic recovery checks, restricted to this run's new order and coupon grant."""
import datetime as dt
import json
import subprocess
import time
import uuid
from pathlib import Path
from urllib.request import Request,urlopen
from urllib.error import HTTPError

ROOT=Path(__file__).resolve().parents[2]
config=dict(line.split('=',1) for line in (ROOT/'.env').read_text(encoding='utf-8-sig').splitlines() if '=' in line and not line.startswith('#'))
ports={'user':18081,'hotel':18082,'reserve':18083,'pay':18084,'marketing':18085}
report={'checks':[],'completed':False};order=None;user=None;operator=None
prefix='resultcheck-'+uuid.uuid4().hex
def check(label,value,**detail):
    report['checks'].append({'name':label,'passed':bool(value),**detail})
    if not value:raise AssertionError(label)
def call(service,path,method='GET',body=None,token=None,key=None):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    if key:headers['Idempotency-Key']=key
    try:
        with urlopen(Request('http://127.0.0.1:'+str(ports[service])+path,method=method,headers=headers,
                data=None if body is None else json.dumps(body).encode()),timeout=15) as response:
            raw=response.read();return response.status,json.loads(raw) if raw else None
    except HTTPError as error:
        raw=error.read();return error.code,json.loads(raw) if raw else None
def ok(*args,**kw):
    status,value=call(*args,**kw)
    if status>=400:raise AssertionError('API returned '+str(status)+': '+str(value))
    return value
def sql(text):
    result=subprocess.run(['docker','--context','default','exec','-i','stayora-mysql-1','sh','-c',
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N -B reserve_db'],input=text,text=True,capture_output=True,check=True)
    return result.stdout.strip()
def wait(fn,label,seconds=95):
    start=time.monotonic()
    while time.monotonic()-start<seconds:
        value=fn()
        if value:return value
        time.sleep(.7)
    raise AssertionError('Timed out: '+label)
def due(db,aggregate):
    sql("UPDATE %s.event_result_check c JOIN %s.outbox_event e ON e.event_id=c.event_id SET c.next_check_ms=0 WHERE e.aggregate_id='%s' AND e.event_type<>'ORDER_CLOSE_DUE'; "
        "UPDATE %s.outbox_event SET next_retry_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000-31000 WHERE aggregate_id='%s' AND status='SENT' AND event_type<>'ORDER_CLOSE_DUE';"%(db,db,aggregate,db,aggregate))
def verified(db,aggregate,group):
    return sql("SELECT COUNT(*) FROM %s.event_result_check c JOIN %s.outbox_event e ON e.event_id=c.event_id WHERE e.aggregate_id='%s' AND c.consumer_name='%s' AND c.status='VERIFIED'"%(db,db,aggregate,group))!='0'
try:
    user=ok('user','/auth/login','POST',{'username':'demo-user-a','password':config['STAYORA_DEMO_PASSWORD']})['accessToken']
    operator=ok('user','/auth/login','POST',{'username':'demo-operator','password':config['STAYORA_DEMO_PASSWORD']})['accessToken']
    date=dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).date()+dt.timedelta(days=40)
    body={'hotelId':4,'roomTypeId':401,'checkInDate':str(date),'checkOutDate':str(date+dt.timedelta(days=1))}
    value=ok('reserve','/reservations','POST',body,user,prefix)
    if not value.get('orderNo'):value=wait(lambda:(lambda r:r if r.get('orderNo') else None)(ok('reserve','/reservation-requests/'+prefix,token=user)),'reservation')
    order=value['orderNo']
    ok('pay','/orders/'+order+'/payment','POST',token=user)
    ok('pay','/operator/simulated-payments/'+order+'/charge','POST',token=operator)
    wait(lambda:ok('reserve','/orders/'+order,token=user)['status']=='PAID','payment')
    wait(lambda:call('marketing','/orders/'+order+'/draw',token=user)[0]==200,'marketing projection')
    event=sql("SELECT event_id FROM reserve_db.outbox_event WHERE aggregate_id='%s' AND event_type='ORDER_PAID'"%order)
    check('producer atomically registers the marketing result contract',sql("SELECT COUNT(*) FROM reserve_db.event_result_check WHERE event_id='%s' AND consumer_name='stayora-marketing-draw-orders'"%event)=='1')
    check('receipt endpoint rejects public-port access',call('marketing','/internal/events/receipts','POST',[],operator)[0]==404)
    check('normal user cannot trigger reconciliation',call('reserve','/operator/events/reconcile','POST',token=user)[0]==403)
    receipt=sql("SELECT claim_token FROM marketing_db.event_consumption WHERE consumer_name='stayora-marketing-draw-orders' AND event_id='%s'"%event)
    sql("DELETE FROM marketing_db.draw_order WHERE order_no='%s'"%order)
    due('reserve_db',order)
    start=time.monotonic()
    wait(lambda:sql("SELECT COUNT(*) FROM marketing_db.draw_order WHERE order_no='%s' AND status='PAID'"%order)=='1','automatic missing marketing projection repair')
    check('automatic scan repairs a missing projection even with an existing inbox',True,recoveryMs=int((time.monotonic()-start)*1000))
    check('repair preserves original event ID and inbox token',sql("SELECT claim_token FROM marketing_db.event_consumption WHERE consumer_name='stayora-marketing-draw-orders' AND event_id='%s'"%event)==receipt)
    wait(lambda:verified('reserve_db',order,'stayora-marketing-draw-orders'),'marketing result verification')
    check('projection repair has one durable row',sql("SELECT COUNT(*) FROM marketing_db.draw_order WHERE order_no='%s'"%order)=='1')
    template=ok('marketing','/operator/coupons/templates','POST',{'discountMinor':500,'validityHours':24},operator)
    ok('marketing','/operator/coupons/grants/'+prefix,'PUT',{'templateId':template['id'],'userId':1},operator)
    grant=wait(lambda:(lambda r:r if r.get('issued') else None)(ok('marketing','/operator/coupons/grants/'+prefix,token=operator)),'coupon grant')
    code=grant['coupon']['couponCode']
    source=sql("SELECT event_id FROM marketing_db.outbox_event WHERE aggregate_id='%s' AND event_type='COUPON_GRANT_REQUESTED'"%prefix)
    sql("DELETE FROM reserve_db.user_coupon WHERE grant_no='%s'"%prefix)
    due('marketing_db',prefix);start=time.monotonic()
    wait(lambda:sql("SELECT COUNT(*) FROM reserve_db.user_coupon WHERE grant_no='%s' AND coupon_code='%s'"%(prefix,code))=='1','automatic missing coupon repair')
    check('automatic scan restores missing coupon with the same code and grant',True,recoveryMs=int((time.monotonic()-start)*1000))
    check('coupon recovery reuses original request event',sql("SELECT COUNT(*) FROM marketing_db.outbox_event WHERE event_id='%s' AND event_type='COUPON_GRANT_REQUESTED'"%source)=='1')
    wait(lambda:sql("SELECT COUNT(*) FROM reserve_db.outbox_event e LEFT JOIN marketing_db.event_consumption c ON c.event_id=e.event_id AND c.consumer_name='stayora-marketing-coupon-receipt' WHERE e.aggregate_id='%s' AND e.event_type='COUPON_ISSUED' AND (e.status<>'SENT' OR c.event_id IS NULL)"%prefix)=='0','all existing issuance acknowledgements drain')
    wait(lambda:verified('reserve_db',prefix,'stayora-marketing-coupon-receipt'),'initial issuance result verified')
    sql("UPDATE marketing_db.coupon_grant SET issued=FALSE WHERE grant_no='%s'"%prefix)
    due('reserve_db',prefix);start=time.monotonic()
    wait(lambda:ok('marketing','/operator/coupons/grants/'+prefix,token=operator)['issued'],'automatic missing coupon receipt repair')
    check('automatic scan repairs a missing issuance acknowledgement',True,recoveryMs=int((time.monotonic()-start)*1000))
    wait(lambda:verified('reserve_db',prefix,'stayora-marketing-coupon-receipt'),'issuance result verification')
    for _ in range(2):
        due('reserve_db',prefix);due('marketing_db',prefix)
        ok('reserve','/operator/events/reconcile','POST',token=operator)
        ok('marketing','/operator/events/reconcile','POST',token=operator)
    check('repeated reconciliation never issues a second coupon',sql("SELECT COUNT(*) FROM reserve_db.user_coupon WHERE grant_no='%s'"%prefix)=='1')
    check('operator can trace consumer and result by aggregate',len(ok('reserve','/operator/events/results/'+prefix,token=operator))>0)
    report['completed']=True
finally:
    if order and user:
        try:report['orderCancelled']=ok('reserve','/orders/'+order+'/cancel','POST',token=user)['status']=='CANCELLED'
        except Exception:report['orderCancelled']=False
    report['passed']=report['completed'] and all(r['passed'] for r in report['checks']) and report.get('orderCancelled',True)
    report['checkedAt']=dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).isoformat()
    path=ROOT/'evidence/five-items-20261204/event-results.json';path.parent.mkdir(parents=True,exist_ok=True)
    path.write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps({'passed':report['passed'],'checks':len(report['checks']),'report':str(path)}))
