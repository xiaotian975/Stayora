"""Local demo acceptance; only uniquely named, self-created fixtures are mutated."""
import datetime as dt
import json
import subprocess
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.request import Request, urlopen
from urllib.error import HTTPError

ROOT=Path(__file__).resolve().parents[2]
CONFIG=dict(line.split('=',1) for line in (ROOT/'.env').read_text(encoding='utf-8-sig').splitlines() if '=' in line and not line.startswith('#'))
report={'checks':[],'cleanup':[],'completed':False}; created=[]; synthetic=None; syntheticNoTrade=None; user=''; operator=''; prefix='wscheck-'+uuid.uuid4().hex

def check(label,value):
    report['checks'].append({'name':label,'passed':bool(value)})
    if not value: raise AssertionError(label)

def call(path,method='GET',body=None,token=None,key=None):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    if key:headers['Idempotency-Key']=key
    time.sleep(.06)
    try:
        with urlopen(Request('http://127.0.0.1:5173'+path,headers=headers,method=method,data=None if body is None else json.dumps(body).encode()),timeout=35) as response:
            raw=response.read();return response.status,json.loads(raw) if raw else None
    except HTTPError as error:
        raw=error.read();return error.code,json.loads(raw) if raw else None

def ok(path,method='GET',body=None,token=None,key=None):
    status,result=call(path,method,body,token,key)
    if status>=400:raise AssertionError(f'{method} {path} returned {status}: {result}')
    return result

def sql(statement):
    command=['docker','--context','default','exec','-i','stayora-mysql-1','sh','-c','MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N -B --default-character-set=utf8mb4 reserve_db']
    result=subprocess.run(command,input=statement,text=True,capture_output=True,check=True)
    return result.stdout.strip()

def wait(fn,label,seconds=30):
    deadline=time.monotonic()+seconds
    while time.monotonic()<deadline:
        value=fn()
        if value:return value
        time.sleep(.7)
    raise AssertionError('Timed out: '+label)

def book(day):
    date=(dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).date()+dt.timedelta(days=day))
    body={'hotelId':4,'roomTypeId':401,'checkInDate':str(date),'checkOutDate':str(date+dt.timedelta(days=1))}
    result=ok('/reservations','POST',body,user,prefix+'-'+str(day))
    if result.get('status')=='PROCESSING':
        result=wait(lambda: resolved(prefix+'-'+str(day)),'booking')
    number=result['orderNo'];created.append(number);return number,body

def resolved(key):
    result=ok('/reservation-requests/'+key,token=user)
    return result if result.get('orderNo') else None

try:
    user=ok('/auth/login','POST',{'username':'demo-user-a','password':CONFIG['STAYORA_DEMO_PASSWORD']})['accessToken']
    operator=ok('/auth/login','POST',{'username':'demo-operator','password':CONFIG['STAYORA_DEMO_PASSWORD']})['accessToken']
    other=ok('/auth/login','POST',{'username':'demo-user-b','password':CONFIG['STAYORA_DEMO_PASSWORD']})['accessToken']
    hotels=ok('/hotels/search?lat=26.0745&lon=119.2965&radiusKm=20&q=West&tag=lake')
    check('ES nearby name and tag filters through frontend proxy',len(hotels)==1 and hotels[0]['id']==2)
    no,body=book(20)
    date=body['checkInDate'];end=str(dt.date.fromisoformat(date)+dt.timedelta(days=14))
    calendar=ok(f'/room-types/401/calendar?startDate={date}&endDate={end}')
    check('daily calendar returns fourteen prices and stock counts',len(calendar['days'])==14 and all('priceMinor' in day for day in calendar['days']))
    plan={key:value for key,value in body.items() if key in ('checkInDate','checkOutDate')}
    first=ok('/room-types/401/quote','POST',plan)
    second=ok('/room-types/401/quote','POST',plan)
    check('quote returns a time-stamped cache-compatible snapshot',bool(first.get('asOf')) and second.get('asOf')==first.get('asOf') and second.get('stale') is False)
    for offset in (21,22):book(offset)
    page=ok('/orders?limit=2',token=user)
    next_page=ok('/orders?limit=2&beforeId='+str(page['nextCursor']),token=user)
    check('server order pagination has stable nonoverlapping pages',page['hasMore'] and not ({row['orderNo'] for row in page['items']} & {row['orderNo'] for row in next_page['items']}))
    check('server orders include bookings without localStorage',all(number in {row['orderNo'] for row in page['items']+next_page['items']} for number in created))
    foreign=ok('/orders?limit=100',token=other)
    check('order list isolates owners',not ({row['orderNo'] for row in foreign['items']} & set(created)))
    check('ordinary user cannot enter funds operations',call('/api/operator/reserve/funds/audits',token=user)[0]==403)
    check('operator catalog proxy reads hotels',len(ok('/api/operator/hotel/hotels',token=operator))==5)
    types=ok('/api/operator/hotel/hotels/4/room-types',token=operator)
    rooms=ok('/api/operator/hotel/hotels/4/rooms',token=operator)
    check('operator catalog includes prices and physical rooms',bool(rooms) and all('maxGuests' in item for item in types))
    template=ok('/api/operator/marketing/coupons/templates','POST',{'discountMinor':500,'validityHours':24},operator)
    grant=prefix
    ok('/api/operator/marketing/coupons/grants/'+grant,'PUT',{'templateId':template['id'],'userId':1},operator)
    issued=wait(lambda: (lambda value:value if value.get('issued') else None)(ok('/api/operator/marketing/coupons/grants/'+grant,token=operator)),'automatic coupon delivery')
    coupon_code=issued['coupon']['couponCode']
    coupons=ok('/coupons?limit=100',token=user)
    check('coupon automatically delivered and visible in user list',coupon_code in {row['couponCode'] for row in coupons['items']})
    check('coupon list isolates owners',coupon_code not in {row['couponCode'] for row in ok('/coupons?limit=100',token=other)['items']})
    payment=ok('/api/operator/pay/orders/'+no+'/payment','POST',token=operator)
    check('operator can create demo payment intent',payment['orderNo']==no)
    ok('/api/operator/pay/simulated-payments/'+no+'/charge','POST',token=operator)
    paid=wait(lambda: (lambda value:value if value['status']=='PAID' else None)(ok('/orders/'+no,token=user)),'payment event')
    def eligible():
        status,result=call('/orders/'+no+'/draw',token=user)
        return result if status==200 and result['result']=='ELIGIBLE' else None
    wait(eligible,'draw qualification')
    result=ok('/orders/'+no+'/draw','POST',token=user)
    check('draw proxy routes to marketing and returns one result',result['result'] in ('PROCESSING','NOT_WON','PENDING_REWARD'))
    again=ok('/orders/'+no+'/draw','POST',token=user)
    check('draw retry returns same persisted result',result['result']==again['result'])
    ok('/api/operator/reserve/maintenance/run','POST',token=operator)
    audits=ok('/api/operator/reserve/funds/audits?limit=100',token=operator)
    check('paid order proactively checked against provider evidence',any(row['order_no']==no and row['status']=='VERIFIED' for row in audits))
    # Fault fixture only touches this script's new unpaid order, never existing payment records.
    synthetic=created[1]
    trade=str(uuid.uuid4())
    sql("UPDATE reserve_db.orders SET status='PAID',payment_status='CAPTURED',paid_trade_no='%s' WHERE order_no='%s';"%(trade,synthetic))
    ok('/api/operator/reserve/maintenance/run','POST',token=operator)
    audits=ok('/api/operator/reserve/funds/audits?limit=100',token=operator)
    check('missing-channel paid order detected before checkout',any(row['order_no']==synthetic and row['status']=='REVIEW_REQUIRED' for row in audits))
    status,rejected=call('/api/operator/reserve/orders/'+synthetic+'/checkout','POST',token=operator)
    check('funds review blocks checkout settlement',status==409)
    check('anomaly remains one durable row',sql("SELECT COUNT(*) FROM reserve_db.order_funds_audit a JOIN reserve_db.orders o ON o.id=a.order_id WHERE o.order_no='%s'"%synthetic)=='1')
    syntheticNoTrade=created[2]
    sql("UPDATE reserve_db.orders SET status='PAID',payment_status='CAPTURED',paid_trade_no=NULL WHERE order_no='%s';"%syntheticNoTrade)
    ok('/api/operator/reserve/maintenance/run','POST',token=operator)
    audits=ok('/api/operator/reserve/funds/audits?limit=100',token=operator)
    check('paid order with no trade identifier is a review anomaly rather than endless transport retry',any(row['order_no']==syntheticNoTrade and row['status']=='REVIEW_REQUIRED' and row['reason']=='MISSING_CAPTURE_TRADE' for row in audits))
    check('missing trade identifier also blocks checkout',call('/api/operator/reserve/orders/'+syntheticNoTrade+'/checkout','POST',token=operator)[0]==409)
    values=','.join("('%s-%03d',1,1,1,'AVAILABLE')"%(prefix,i) for i in range(500))
    sql('INSERT INTO reserve_db.user_coupon(coupon_code,user_id,discount_minor,expires_ms,status) VALUES '+values+';')
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _:ok('/api/operator/reserve/maintenance/run','POST',token=operator),range(2)))
    count=sql("SELECT COUNT(*) FROM reserve_db.user_coupon WHERE coupon_code LIKE '%s-%%' AND status='EXPIRED'"%prefix)
    check('two concurrent maintenance runs drain five hundred coupon fixtures',count=='500')
    events=ok('/api/operator/reserve/events/aggregate/'+no,token=operator)
    check('operator event history is accessible',len(events)>0)
    failures=ok('/api/operator/reserve/events/failures/'+no,token=operator)
    check('operator consumer failure query is accessible',isinstance(failures,list))
    tasks=wait(lambda:ok('/api/operator/task/maintenance/runs?limit=10',token=operator),'scheduler records')
    check('automatic maintenance produces queryable run records',any(row['state']=='SUCCESS' for row in tasks))
    ok('/orders/'+no+'/cancel','POST',token=user)
    refunded=wait(lambda:(lambda value:value if value['refundStatus']=='REFUNDED' else None)(ok('/orders/'+no,token=user)),'automatic refund',90)
    check('cancel refund finishes automatically',refunded['status']=='CANCELLED')
    report['completed']=True
finally:
    try:
        for fixture in (synthetic,syntheticNoTrade):
            if fixture:
                sql("UPDATE reserve_db.orders SET status='PENDING_PAYMENT',payment_status='UNPAID',paid_trade_no=NULL WHERE order_no='%s'; DELETE a FROM reserve_db.order_funds_audit a JOIN reserve_db.orders o ON o.id=a.order_id WHERE o.order_no='%s';"%(fixture,fixture))
        sql("DELETE FROM reserve_db.user_coupon WHERE coupon_code LIKE '%s-%%';"%prefix)
    except Exception:
        report['cleanup'].append({'fixtureCleanupFailed':True,'cancelled':False})
    for no in created:
        try:
            status,result=call('/orders/'+no+'/cancel','POST',token=user)
            report['cleanup'].append({'orderNo':no,'cancelled':status==200 and result['status']=='CANCELLED'})
        except Exception:report['cleanup'].append({'orderNo':no,'cancelled':False})
    report['passed']=report['completed'] and all(item['passed'] for item in report['checks']) and all(item['cancelled'] for item in report['cleanup'])
    report['checkedAt']=dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).isoformat()
    path=ROOT/'evidence/workspace-completion/result.json';path.parent.mkdir(parents=True,exist_ok=True);path.write_text(json.dumps(report,indent=2,ensure_ascii=False),encoding='utf-8')
    print(json.dumps({'checks':len(report['checks']),'passed':report['passed'],'ordersCancelled':len(report['cleanup']),'report':str(path)}))
