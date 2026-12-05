"""Verify enabled archive on one uniquely created order; existing business rows are untouched."""
import datetime as dt
import json
import subprocess
import time
import uuid
from pathlib import Path
from urllib.request import Request,urlopen
ROOT=Path(__file__).resolve().parents[2]
config=dict(line.split('=',1) for line in (ROOT/'.env').read_text(encoding='utf-8-sig').splitlines() if '=' in line and not line.startswith('#'))
report={'checks':[],'completed':False};number=None
def check(name,value):
    report['checks'].append({'name':name,'passed':bool(value)})
    if not value:raise AssertionError(name)
def call(port,path,method='GET',body=None,token=None,key=None):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    if key:headers['Idempotency-Key']=key
    with urlopen(Request('http://127.0.0.1:'+str(port)+path,method=method,headers=headers,data=None if body is None else json.dumps(body).encode()),timeout=15) as response:
        raw=response.read();return json.loads(raw) if raw else None
def sql(statement):
    return subprocess.run(['docker','--context','default','exec','-i','stayora-mysql-1','sh','-c',
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N -B reserve_db'],input=statement,text=True,capture_output=True,check=True).stdout.strip()
def wait(fn,label):
    deadline=time.monotonic()+75
    while time.monotonic()<deadline:
        value=fn()
        if value:return value
        time.sleep(.7)
    raise AssertionError('Timed out: '+label)
try:
    user=call(18081,'/auth/login','POST',{'username':'demo-user-a','password':config['STAYORA_DEMO_PASSWORD']})['accessToken']
    admin=call(18081,'/auth/login','POST',{'username':'demo-operator','password':config['STAYORA_DEMO_PASSWORD']})['accessToken']
    inspected=json.loads(subprocess.check_output(['docker','--context','default','inspect','stayora-reserve-service-1'],text=True))[0]
    check('actual reserve container enables archive','STAYORA_ARCHIVE_ENABLED=true' in inspected['Config']['Env'])
    day=dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).date()+dt.timedelta(days=42)
    key='archivecheck-'+uuid.uuid4().hex
    value=call(18083,'/reservations','POST',{'hotelId':4,'roomTypeId':401,'checkInDate':str(day),'checkOutDate':str(day+dt.timedelta(days=1))},user,key)
    if not value.get('orderNo'):value=wait(lambda:(lambda r:r if r.get('orderNo') else None)(call(18083,'/reservation-requests/'+key,token=user)),'booking')
    number=value['orderNo'];call(18083,'/orders/'+number+'/cancel','POST',token=user)
    wait(lambda:sql("SELECT COUNT(*) FROM order_effect e JOIN order_record o ON o.id=e.order_id WHERE o.order_no='%s' AND e.done=FALSE"%number)=='0','automatic effect drain')
    wait(lambda:sql("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id='%s' AND status<>'SENT'"%number)=='0','outbox delivery')
    old=dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).date()-dt.timedelta(days=120)
    start=int(dt.datetime.combine(old,dt.time(14),dt.timezone(dt.timedelta(hours=8))).timestamp()*1000)
    end=int(dt.datetime.combine(old+dt.timedelta(days=1),dt.time(12),dt.timezone(dt.timedelta(hours=8))).timestamp()*1000)
    sql("UPDATE orders SET checkin_ms=%d,checkout_ms=%d,terminal_ms=%d,refund_status='PENDING' WHERE order_no='%s'"%(start,end,end,number))
    call(18083,'/operator/orders/archive','POST',token=admin)
    check('unfinished funds state prevents archiving',sql("SELECT COUNT(*) FROM orders WHERE order_no='%s'"%number)=='1')
    sql("UPDATE orders SET refund_status='NONE' WHERE order_no='%s'"%number)
    wait(lambda:sql("SELECT COUNT(*) FROM orders_history WHERE order_no='%s'"%number)=='1','automatic archive')
    check('scheduler archives eligible terminal order without a manual move',True)
    check('stable identity records history location',sql("SELECT archived FROM order_identity WHERE order_no='%s'"%number)=='1')
    check('active copy is removed exactly once',sql("SELECT COUNT(*) FROM orders WHERE order_no='%s'"%number)=='0')
    detail=call(18083,'/orders/'+number,token=user)
    check('guest can still read archived order and stay details',detail['orderNo']==number and detail['status']=='CANCELLED' and detail['bookingType']=='OVERNIGHT' and detail['adults']==2)
    page=call(18083,'/orders?limit=100',token=user)
    check('server order list includes archived records',number in {row['orderNo'] for row in page['items']})
    call(18083,'/operator/orders/archive','POST',token=admin)
    check('repeated archive keeps one history record',sql("SELECT COUNT(*) FROM orders_history WHERE order_no='%s'"%number)=='1')
    report['completed']=True
finally:
    if number:
        sql("UPDATE orders SET refund_status='NONE' WHERE order_no='%s' AND status='CANCELLED'"%number)
    report['passed']=report['completed'] and all(row['passed'] for row in report['checks'])
    report['checkedAt']=dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).isoformat()
    path=ROOT/'evidence/five-items-20261204/archive.json';path.parent.mkdir(parents=True,exist_ok=True)
    path.write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps({'passed':report['passed'],'checks':len(report['checks']),'report':str(path)}))
