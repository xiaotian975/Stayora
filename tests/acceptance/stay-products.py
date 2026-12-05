"""Local demo acceptance for guest counts and shared hourly/nightly/package inventory.
Run from repository root after building, starting services and synchronizing catalog.
No credentials are printed or written to the report. All created orders are cancelled.
"""
import datetime as dt
import json
import time
import uuid
from pathlib import Path
from urllib.request import Request, urlopen
from urllib.error import HTTPError

root = Path(__file__).resolve().parents[2]
config = dict(line.split('=', 1) for line in (root / '.env').read_text(encoding='utf-8-sig').splitlines()
              if '=' in line and not line.lstrip().startswith('#'))
report = {'checks': [], 'orders': [], 'cleanup': []}
created = []
token = ''
operator = ''
def request(port, path, method='GET', body=None, auth=None, key=None):
    headers = {'Content-Type': 'application/json'}
    if auth: headers['Authorization'] = 'Bearer ' + auth
    if key: headers['Idempotency-Key'] = key
    req = Request(f'http://127.0.0.1:{port}{path}', headers=headers, method=method,
                  data=None if body is None else json.dumps(body).encode())
    try:
        with urlopen(req, timeout=15) as response:
            raw = response.read()
            return response.status, json.loads(raw) if raw else None
    except HTTPError as error:
        raw = error.read()
        return error.code, json.loads(raw) if raw else None

def check(name, condition):
    report['checks'].append({'name': name, 'passed': bool(condition)})
    if not condition: raise AssertionError(name)

def login(name):
    status, body = request(18081, '/auth/login', 'POST', {'username': name, 'password': config['STAYORA_DEMO_PASSWORD']})
    check('login ' + name, status == 200)
    return body['accessToken']

def quote(plan):
    return request(18082, '/room-types/202/quote', 'POST', plan)

def book(plan, expected=201, key=None):
    key = key or 'stay-products-' + uuid.uuid4().hex
    payload = dict(plan, hotelId=2, roomTypeId=202)
    status, result = request(18083, '/reservations', 'POST', payload, token, key)
    for _ in range(35):
        if result.get('status') != 'PROCESSING': break
        time.sleep(1)
        status, result = request(18083, '/reservation-requests/' + key, auth=token)
    if result.get('orderNo') and (result.get('amountMinor') is not None or result.get('status') == 'SUCCEEDED'):
        number = result['orderNo']
        if number not in created: created.append(number)
    check('reservation ' + plan['bookingType'] + ' expected ' + str(expected),
          status == expected or (expected == 201 and status == 200 and result.get('orderNo')))
    return result, key, payload

def cancel(number):
    status, result = request(18083, '/orders/' + number + '/cancel', 'POST', auth=token)
    check('cancel test order', status == 200 and result['status'] == 'CANCELLED')
    # Demo endpoint drains the same durable effects that the background worker retries.
    # Wait for both SQL and Redis/payment effects before reusing this single physical room.
    status, _ = request(18083, '/operator/orders/' + number + '/deliver-effects', 'POST', auth=operator)
    check('cancel effects delivered', status == 204)

try:
    token = login('demo-user-a')
    operator = login('demo-operator')
    date = dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).date() + dt.timedelta(days=10)
    nightly = dict(bookingType='OVERNIGHT', adults=2, children=1,
                   checkInDate=date.isoformat(), checkOutDate=(date + dt.timedelta(days=1)).isoformat())
    hourly = dict(bookingType='HOURLY', adults=2, children=1,
                  checkInDate=date.isoformat(), checkOutDate=date.isoformat(), startTime='15:00', hours=3)
    status, initial = quote(nightly)
    check('anonymous quote and guest capacity', status == 200 and initial['maxGuests'] == 4 and initial['availableCount'] == 1)
    status, _ = quote(dict(nightly, adults=4, children=1))
    check('over-capacity quote rejected', status == 409)
    invalid, _, _ = book(dict(nightly, adults=4, children=1), 409)
    check('over-capacity booking rejected', invalid.get('code') == 'GUEST_CAPACITY_EXCEEDED')
    status, _ = quote(dict(hourly, startTime='22:00', hours=3))
    check('hourly outside business hours rejected', status == 400)
    first, key, payload = book(hourly)
    number = first['orderNo']
    _, view = request(18083, '/orders/' + number, auth=token)
    check('hourly metadata persisted', view['bookingType'] == 'HOURLY' and view['adults'] == 2 and view['children'] == 1
          and '15:00' in view['startsAt'] and '18:00' in view['endsAt'])
    _, hour_quote = quote(hourly)
    check('hourly price from catalog', view['amountMinor'] == hour_quote['totalMinor'])
    replay, _, _ = book(hourly, 200, key)
    check('idempotent replay returns same order', replay['orderNo'] == number)
    status, different = request(18083, '/reservations', 'POST', dict(payload, adults=1), token, key)
    check('same key different guests rejected', status == 409 and different.get('code') == 'IDEMPOTENCY_KEY_REUSED')
    _, overlap = quote(nightly)
    check('hourly blocks overlapping overnight quote', overlap['availableCount'] == 0)
    blocked, _, _ = book(nightly, 409)
    check('hourly blocks overlapping overnight booking', blocked.get('code') == 'NO_AVAILABILITY')
    adjacent = dict(hourly, startTime='12:00')
    _, edge = quote(adjacent)
    check('adjacent interval remains bookable', edge['availableCount'] == 1)
    second, _, _ = book(adjacent)
    _, adjacent_view = request(18083, '/orders/' + second['orderNo'], auth=token)
    check('nonoverlapping hourly orders share physical room', adjacent_view['roomId'] == view['roomId'])
    cancel(second['orderNo']); cancel(number)
    _, restored = quote(nightly)
    check('hourly cancellation restores overnight inventory', restored['availableCount'] == initial['availableCount'])
    overnight, _, _ = book(nightly)
    _, nightview = request(18083, '/orders/' + overnight['orderNo'], auth=token)
    check('overnight guests and rate persisted', nightview['bookingType'] == 'OVERNIGHT' and nightview['amountMinor'] == initial['totalMinor'])
    cancel(overnight['orderNo'])
    package = dict(nightly, bookingType='PACKAGE', adults=2, children=2, checkOutDate=(date+dt.timedelta(days=2)).isoformat())
    _, package_quote = quote(package)
    bundle, _, _ = book(package)
    number = bundle['orderNo']
    _, bundleview = request(18083, '/orders/' + number, auth=token)
    check('package price and content persisted', bundleview['amountMinor'] == package_quote['totalMinor']
          and bool(bundleview['packageName']) and bool(bundleview['packageDescription']) and bundleview['children'] == 2)
    status, payment = request(18084, '/orders/' + number + '/payment', 'POST', auth=token)
    check('package payment snapshot', status == 200 and payment['amountMinor'] == bundleview['amountMinor'])
    status, _ = request(18084, '/operator/simulated-payments/' + number + '/charge', 'POST', auth=operator)
    check('demo payment captured', status == 200)
    for _ in range(20):
        _, paid = request(18083, '/orders/' + number, auth=token)
        if paid['status'] == 'PAID': break
        time.sleep(1)
    check('package order paid', paid['status'] == 'PAID')
    cancel(number)
    for _ in range(20):
        _, refund = request(18083, '/orders/' + number, auth=token)
        if refund['refundStatus'] == 'REFUNDED': break
        time.sleep(1)
    check('package demo refund completed', refund['refundStatus'] == 'REFUNDED')
    report['orders'] = created[:]
finally:
    for number in created:
        try:
            status, result = request(18083, '/orders/' + number + '/cancel', 'POST', auth=token)
            effects, _ = request(18083, '/operator/orders/' + number + '/deliver-effects', 'POST', auth=operator)
            report['cleanup'].append({'orderNo': number, 'status': result.get('status'),
                                      'ok': status == 200 and result.get('status') == 'CANCELLED' and effects == 204})
        except Exception:
            report['cleanup'].append({'orderNo': number, 'ok': False})
    report['passed'] = bool(report['checks']) and all(item['passed'] for item in report['checks']) and all(item['ok'] for item in report['cleanup'])
    report['checkedAt'] = dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).isoformat()
    output = root/'evidence'/'frontend-stay-products'/'result.json'
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({'checks': len(report['checks']), 'passed': report['passed'], 'ordersCancelled': len(report['cleanup']), 'report': str(output)}))
