"""Missing timing scenarios, executed against real isolated services by fault_suite.py."""
import base64
import concurrent.futures
import copy
import hashlib
import hmac
import http.client
import json
import time
import urllib.parse
import uuid

BOOK = 'com.stayora.reserve.booking.'
OUTBOX = 'com.stayora.common.messaging.Outbox.'
ROCKET = 'com.stayora.common.messaging.RocketEvents.'
HOTEL = 'com.stayora.hotel.HotelCache.'
PAY = 'com.stayora.pay.'
NOW = 'CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)'
HOTEL_L2_MAX_MS = 60000
HOTEL_REFRESH_GRACE_MS = 5000


def calendar_ttl_budget(pttl_ms):
    if type(pttl_ms) is not int or not 0 < pttl_ms <= HOTEL_L2_MAX_MS:
        raise AssertionError('Expected a live hotel L2 value with PTTL in (0, 60000] ms; got %r' % pttl_ms)
    return (pttl_ms + HOTEL_REFRESH_GRACE_MS) / 1000


def exhausted_sendbacks(state, rule, event_id, group):
    """An application-side retry counter alone is not evidence of a broker exhaustion request."""
    return [event for event in state['events'] if event.get('rule') == rule
            and event.get('action') == 'EXHAUST_REQUEST'
            and event.get('point') == 'org.apache.rocketmq.client.impl.MQClientAPIImpl.consumerSendMessageBack@enter'
            and event.get('eventId') == event_id and event.get('consumerGroup') == group
            and event.get('originalMaxReconsumeTimes') == 5 and event.get('requestedMaxReconsumeTimes') == 0]


class FaultCases:
    def lost(self, future):
        try:
            future.result(timeout=25)
        except TimeoutError:
            if not future.done():
                raise AssertionError('The client invocation is still pending; response loss was not proved')
            return True
        except (OSError, http.client.HTTPException):
            return True
        return False

    def lookup(self, key):
        return self.call('reserve-service', '/reservation-requests/' + key)

    def assert_no_order(self, key):
        self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.order_record o JOIN reserve_db.booking_request b "
                                 "ON b.id=o.booking_request_id WHERE b.request_id='%s'" % key) == '0',
                     'failed or killed placement left no order')

    def f01(self):
        coupon = self.coupon()
        self.sql("UPDATE reserve_db.user_coupon SET user_id=2 WHERE coupon_code='%s'" % coupon)
        body, key = self.new_input(coupon), self.key('rollback')
        self.book(key, body, expect=409)
        token = self.token_for(key)
        self.assert_no_order(key)
        self.require(self.no_hold(body, token), 'known rollback releases the exact Redis token')
        self.require(self.scalar("SELECT status FROM reserve_db.user_coupon WHERE coupon_code='%s'" % coupon) == 'AVAILABLE',
                     'rolled-back placement leaves the coupon unlocked')
        body, key = self.new_input(coupon), self.key('release-unavailable')
        gate = self.arm('reserve-service', BOOK + 'BookingHold.execute@exit', match={'0': 'hold', '2.requestId': key})
        request = self.workers.submit(self.book, key, body, expect=(202, 409, 503))
        self.hit('reserve-service', gate)
        token = self.token_for(key)
        self.docker('stop', '--timeout', '2', 'redis-state', timeout=15)
        self.release('reserve-service', gate)
        request.result(timeout=25)
        self.assert_no_order(key)
        self.require(self.scalar("SELECT release_pending FROM reserve_db.booking_request WHERE request_id='%s'" % key) == '1',
                     'unavailable compensation persists its pending-release marker')
        self.docker('start', 'redis-state')
        self.wait(lambda: self.scalar("SELECT release_pending FROM reserve_db.booking_request WHERE request_id='%s'" % key) == '0',
                  'automatic failed-attempt cleanup', timeout=90)
        self.require(self.no_hold(body, token), 'automatic recovery releases the original token after Redis returns')
        neighbour_body = {k: v for k, v in body.items() if k != 'couponCode'}
        neighbour_key = self.key('rebook')
        neighbour = self.book(neighbour_key, neighbour_body)
        self.require(neighbour['roomId'] == 1021, 'recovered original room and interval remain bookable')
        neighbour_token = self.token_for(neighbour_key)
        before = self.hold_observation(neighbour_body, neighbour_token)
        self.save('f01-adjacent-before.json', before)
        self.require(all(piece['ownedMembers'] for piece in before['slices']),
                     'successful adjacent order has its exact token in both day slices', orderNo=neighbour['orderNo'])
        body, key = self.new_input(), self.key('precommit-kill')
        gate = self.arm('reserve-service', BOOK + 'BookingHold.execute@exit', match={'0': 'hold', '2.requestId': key})
        request = self.workers.submit(self.book, key, body)
        self.hit('reserve-service', gate)
        token = self.token_for(key)
        self.docker('kill', '-s', 'KILL', 'reserve-service', timeout=20)
        self.require(self.lost(request), 'precommit process death interrupts the actual client request')
        self.assert_no_order(key)
        self.docker('start', 'reserve-service')
        self.ready('reserve-service')
        self.wait(lambda: self.scalar("SELECT status FROM reserve_db.booking_request WHERE request_id='%s'" % key) == 'ABORTED',
                  'precommit request abort')
        self.wait(lambda: self.no_hold(body, token), 'precommit orphan release')
        released = self.hold_observation(body, token)
        self.save('f01-crashed-token-after.json', released)
        self.require(released['released'], 'crashed attempt token is absent from every day slice', attemptToken=token)
        after = self.hold_observation(neighbour_body, neighbour_token)
        self.save('f01-adjacent-after.json', after)
        original_members = {piece['key']: piece['ownedMembers'] for piece in before['slices']}
        surviving_members = {piece['key']: piece['ownedMembers'] for piece in after['slices']}
        self.require(original_members == surviving_members
                     and self.scalar("SELECT COUNT(*) FROM reserve_db.room_occupancy r JOIN reserve_db.order_record o "
                                     "ON o.id=r.order_id WHERE o.order_no='%s' AND r.active=TRUE AND r.attempt_token='%s'"
                                     % (neighbour['orderNo'], neighbour_token)) == '1',
                     'crash cleanup preserves the adjacent successful order and its exact Redis members')
        self.require(self.book(self.key('same-room'), body)['roomId'] == 1021,
                     'precommit crash cleans both day slices and permits the same room and interval')

    def f02(self):
        body, key = self.new_input(), self.key('commit-response-lost')
        before = self.wire()
        self.wire('drop-write')
        request = self.workers.submit(self.book, key, body, 'fault-peer')
        self.require(self.lost(request), 'client receives no response after the upstream commit')
        after = self.wire()
        self.save('f02-wire-before.json', before)
        self.save('f02-wire-after.json', after)
        self.require(after['routes'].get('POST /reservations', 0) - before['routes'].get('POST /reservations', 0) == 1
                     and after['droppedAfterUpstream'].get('POST /reservations 201', 0)
                     - before['droppedAfterUpstream'].get('POST /reservations 201', 0) == 1,
                     'proxy confirms exactly one upstream booking committed')
        self.wire('pass')
        found = self.lookup(key)
        replay = self.book(key, body, expect=200)
        self.require(found['status'] == 'SUCCEEDED' and found['orderNo'] == replay['orderNo'],
                     'lookup and same-key retry resolve the committed original order', orderNo=replay['orderNo'])
        self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.room_occupancy r JOIN reserve_db.order_record o "
                                 "ON o.id=r.order_id WHERE o.order_no='%s'" % replay['orderNo']) == '1',
                     'lost response creates exactly one occupancy')

    def f03(self):
        body, key = self.new_input(), self.key('lua-response-lost')
        gate = self.arm('reserve-service', BOOK + 'BookingHold.execute@exit', 'THROW',
                        {'0': 'hold', '2.requestId': key}, exception='redis')
        self.book(key, body, expect=(202, 503))
        self.hit('reserve-service', gate)
        token = self.token_for(key)
        written = self.hold_observation(body, token)
        self.save('f03-lua-write.json', written)
        self.require(all(piece['ownedMembers'] for piece in written['slices']),
                     'Lua wrote its original token into every day slice before the result was lost')
        self.assert_no_order(key)
        self.wait(lambda: self.lookup(key)['status'] == 'ABORTED', 'uncertain attempt recovery')
        self.wait(lambda: self.no_hold(body, token), 'uncertain token cleanup')
        self.require(self.book(self.key('retry'), body)['roomId'] == 1021,
                     'uncertain Lua result recovers without a leaked hold or false sold-out')

    def f04(self):
        coupon = self.coupon()
        body = self.new_input(coupon)
        order = self.book(self.key('missing-delay'), body)
        number = order['orderNo']
        self.sql("UPDATE reserve_db.orders SET expires_ms=%s-1,close_check_after_ms=0 WHERE order_no='%s'" % (NOW, number))
        started = time.monotonic()
        self.wait(lambda: self.order(number)['status'] == 'CLOSED_TIMEOUT', 'automatic scan without delay consumer', timeout=90)
        self.wait(lambda: self.scalar("SELECT COUNT(*) FROM reserve_db.order_effect e JOIN reserve_db.order_record o "
                                      "ON o.id=e.order_id WHERE o.order_no='%s' AND e.done=FALSE" % number) == '0', 'automatic room/payment cleanup', timeout=90)
        self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.event_consumption WHERE consumer_name='stayora-reserve-close' "
                                 "AND aggregate_id='%s'" % number) == '0', 'missing-delay fixture has no delayed-consumer receipt')
        version = self.scalar("SELECT order_version FROM reserve_db.order_record WHERE order_no='%s'" % number)
        self.require(self.scalar("SELECT status FROM reserve_db.user_coupon WHERE coupon_code='%s'" % coupon) == 'AVAILABLE',
                     'same scanned order releases its coupon', recoveryMs=int((time.monotonic() - started) * 1000))
        self.maintenance()
        self.require(self.scalar("SELECT order_version FROM reserve_db.order_record WHERE order_no='%s'" % number) == version,
                     'repeated scan does not close the order twice')
        replay = self.book(self.key('same-coupon-room'), body)
        self.require(replay['roomId'] == order['roomId'], 'same coupon and physical room can be booked after scan cleanup')

    def payment_event(self, number):
        return self.scalar("SELECT event_id FROM pay_db.outbox_event WHERE aggregate_id='%s' AND event_type='PAYMENT_CAPTURED'" % number)

    def charge(self, number, deliver=True):
        return self.call('pay-service', '/operator/simulated-payments/' + number + '/charge?deliver=' + str(deliver).lower(),
                         'POST', operator=True)

    def boot_rule(self, service, **rule):
        (self.evidence / ('boot-' + service + '.rules')).write_text(urllib.parse.urlencode(rule) + '\n', encoding='utf-8')

    def f05(self):
        order = self.book(self.key('sender-ack'), self.new_input())
        number = order['orderNo']
        self.call('pay-service', '/orders/' + number + '/payment', 'POST')
        gate = self.arm('pay-service', OUTBOX + 'claimAfterAcknowledging@enter', match={'0.event.aggregateId': number})
        charge = self.charge(number)
        self.hit('pay-service', gate)
        event = self.payment_event(number)
        self.require(self.scalar("SELECT status FROM pay_db.outbox_event WHERE event_id='%s'" % event) == 'SENDING',
                     'broker-confirmed publication is interrupted before SENT', eventId=event)
        self.docker('kill', '-s', 'KILL', 'pay-service', timeout=20)
        self.docker('start', 'pay-service')
        self.ready('pay-service')
        self.wait(lambda: self.scalar("SELECT status FROM pay_db.outbox_event WHERE event_id='%s'" % event) == 'SENT',
                  'expired lease publication recovery', timeout=90)
        self.require(int(self.scalar("SELECT attempt_count FROM pay_db.outbox_event WHERE event_id='%s'" % event)) >= 2,
                     'same event is actually republished after sender death')
        self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.order_capture_receipt WHERE trade_no='%s'" % charge['tradeNo']) == '1',
                     'republished capture has one business receipt')
        order = self.book(self.key('consumer-commit'), self.new_input())
        number = order['orderNo']
        self.call('pay-service', '/orders/' + number + '/payment', 'POST')
        gate = self.arm('reserve-service', ROCKET + 'consumeMessages@exit',
                        match={'0.tags': 'PAYMENT_CAPTURED', '2.group': 'stayora-reserve-capture'})
        charge = self.charge(number)
        self.hit('reserve-service', gate)
        event = self.payment_event(number)
        self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.event_consumption WHERE event_id='%s' "
                                 "AND consumer_name='stayora-reserve-capture'" % event) == '1',
                     'consumer inbox committed before listener returns its ACK', eventId=event)
        self.docker('kill', '-s', 'KILL', 'reserve-service', timeout=20)
        observe = self.key('redelivery')
        self.boot_rule('reserve-service', id=observe, point=OUTBOX + 'consumeBatch@enter', action='OBSERVE', limit=10,
                       **{'m.0.eventId': event, 'm.1.group': 'stayora-reserve-capture'})
        self.docker('start', 'reserve-service')
        self.ready('reserve-service')
        self.hit('reserve-service', observe, timeout=90)
        self.require(self.order(number)['status'] == 'PAID'
                     and self.scalar("SELECT COUNT(*) FROM reserve_db.order_capture_receipt WHERE trade_no='%s'" % charge['tradeNo']) == '1',
                     'post-commit pre-ACK process death redelivers without duplicate business effect')
        (self.evidence / 'boot-reserve-service.rules').write_text('', encoding='utf-8')

    def callback(self, notice):
        text = '\n'.join(str(notice[k]) for k in ('orderNo', 'tradeNo', 'amountMinor', 'currency', 'capturedMs', 'outcome'))
        signature = base64.urlsafe_b64encode(hmac.new(self.env['STAYORA_PROVIDER_SECRET'].encode(), text.encode(), hashlib.sha256).digest()).decode().rstrip('=')
        self.call('pay-service', '/provider/callback', 'POST', notice, token=False,
                  headers={'X-Provider-Signature': signature}, expect=204)

    def f06(self):
        order = self.book(self.key('failure-first'), self.new_input())
        number = order['orderNo']
        self.call('pay-service', '/orders/' + number + '/payment', 'POST')
        capture = self.charge(number, deliver=False)
        failed = dict(capture, outcome='FAILED')
        self.callback(failed)
        self.require(self.order(number)['status'] == 'PENDING_PAYMENT', 'legitimate signed FAILED arrives before CAPTURED')
        self.callback(capture)
        self.wait(lambda: self.order(number)['status'] == 'PAID', 'success after failure')
        self.callback(failed)
        self.require(self.order(number)['status'] == 'PAID', 'later failure cannot downgrade confirmed success')
        order = self.book(self.key('missing-callback'), self.new_input())
        self.call('pay-service', '/orders/' + order['orderNo'] + '/payment', 'POST')
        self.charge(order['orderNo'], deliver=False)
        started = time.monotonic()
        self.wait(lambda: self.order(order['orderNo'])['status'] == 'PAID', 'automatic funds reconciliation', timeout=90)
        self.require(True, 'actual charge with no callback is recovered automatically', recoveryMs=int((time.monotonic() - started) * 1000))
        self.docker('stop', '--timeout', '3', 'task-service', timeout=20)
        try:
            order = self.book(self.key('expired-capture'), self.new_input())
            number = order['orderNo']
            self.call('pay-service', '/orders/' + number + '/payment', 'POST')
            capture = self.charge(number, deliver=False)
            self.sql("UPDATE reserve_db.orders SET expires_ms=%s-1 WHERE order_no='%s'" % (NOW, number))
            self.call('reserve-service', '/operator/orders/' + number + '/close-expired', 'POST', operator=True)
            self.callback(capture)
            self.wait(lambda: self.scalar("SELECT COUNT(*) FROM reserve_db.order_capture_receipt WHERE trade_no='%s'" % capture['tradeNo']) == '1',
                      'late capture receipt')
            self.effects(number)
            self.require(self.order(number)['status'] == 'CLOSED_TIMEOUT'
                         and self.scalar("SELECT COUNT(*) FROM pay_db.payment_refund WHERE trade_no='%s'" % capture['tradeNo']) == '1',
                         'capture after expiry remains terminal and is refunded once')
        finally:
            self.docker('start', 'task-service')

    def checkout_fixture(self, number):
        self.sql("UPDATE reserve_db.orders SET checkin_ms=%s-86401000,checkout_ms=%s-1000 WHERE order_no='%s'" % (NOW, NOW, number))
        self.call('reserve-service', '/operator/orders/' + number + '/checkout', 'POST', operator=True)

    def f07(self):
        self.docker('stop', '--timeout', '3', 'task-service', timeout=20)
        try:
            order, capture = self.paid()
            number, trade = order['orderNo'], capture['tradeNo']
            self.cancel(number)
            self.wire('drop-refund')
            self.effects(number, expect=503)
            refund = self.scalar("SELECT refund_no FROM pay_db.payment_refund WHERE trade_no='%s'" % trade)
            self.require(bool(refund) and self.order(number)['refundStatus'] == 'PENDING',
                         'provider refund committed while the caller lost its response', refundNo=refund)
            self.save('f07-refund-wire.json', self.wire())
            self.wire('pass')
            self.effects(number, expect=204)
            self.effects(number, expect=204)
            self.require(self.order(number)['refundStatus'] == 'REFUNDED'
                         and self.scalar("SELECT refund_no FROM pay_db.payment_refund WHERE trade_no='%s'" % trade) == refund
                         and self.scalar("SELECT COUNT(*) FROM pay_db.payment_refund WHERE trade_no='%s'" % trade) == '1',
                         'refund retry resolves the stable original refund number exactly once')
            order, capture = self.paid()
            number = order['orderNo']
            self.checkout_fixture(number)
            self.wire('drop-settle')
            self.effects(number, expect=503)
            settlement = self.scalar("SELECT settlement_no FROM pay_db.payment_settlement WHERE order_no='%s'" % number)
            self.require(bool(settlement) and self.order(number)['settlementStatus'] == 'PENDING',
                         'settlement committed while its response was lost', settlementNo=settlement)
            self.wire('pass')
            self.effects(number, expect=204)
            self.effects(number, expect=204)
            self.require(self.order(number)['settlementStatus'] == 'SETTLED'
                         and self.scalar("SELECT settlement_no FROM pay_db.payment_settlement WHERE order_no='%s'" % number) == settlement,
                         'settlement retry resolves the stable original number')
        finally:
            self.wire('pass')
            self.docker('start', 'task-service')

    def f08(self):
        order, capture = self.paid()
        number = order['orderNo']
        self.wait(lambda: self.scalar("SELECT COUNT(*) FROM marketing_db.draw_order WHERE order_no='%s' AND status='PAID'" % number) == '1',
                  'marketing paid projection')
        self.docker('stop', '--timeout', '3', 'pay-service', 'marketing-service', timeout=25)
        local_body = self.new_input()
        local_order = self.book(self.key('downstream-offline'), local_body)
        self.require(local_order['status'] == 'PENDING_PAYMENT', 'booking commits locally while payment and marketing are both stopped')
        self.require(self.scalar("SELECT COUNT(*) FROM pay_db.payment_order WHERE order_no='%s'" % local_order['orderNo']) == '0',
                     'booking performs no hidden payment-order write')
        payment_unavailable = False
        try:
            self.call('pay-service', '/orders/' + local_order['orderNo'] + '/payment', 'POST', expect=(502, 503))
            payment_unavailable = True
        except (OSError, http.client.HTTPException):
            payment_unavailable = True
        self.require(payment_unavailable, 'stopped payment entry fails explicitly without accepting a new payment')
        started = time.monotonic()
        unavailable = False
        try:
            self.call('marketing-service', '/orders/' + number + '/draw', 'POST', expect=(502, 503))
            unavailable = True
        except (OSError, http.client.HTTPException):
            unavailable = True
        self.require(unavailable and time.monotonic() - started < 15,
                     'marketing outage fails the draw request within the client deadline', responseKind='transport unavailable or 502/503')
        self.require(self.scalar("SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no='%s'" % number) == '0',
                     'unavailable draw creates no hidden result or stock debit')
        self.docker('start', 'pay-service', 'marketing-service')
        self.ready('pay-service')
        self.ready('marketing-service')
        self.call('pay-service', '/orders/' + local_order['orderNo'] + '/payment', 'POST')
        self.call('marketing-service', '/orders/' + number + '/draw', 'POST', expect=(200, 202))
        self.wait(lambda: self.scalar("SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no='%s' AND result<>'PROCESSING'" % number) == '1',
                  'draw recovery')
        self.require(self.scalar("SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no='%s'" % number) == '1',
                     'retry after marketing recovery resolves one queryable draw')

    def calendar(self, body, service='hotel-service'):
        return self.call(service, '/room-types/%s/calendar?%s' % (body['roomTypeId'], urllib.parse.urlencode(
            {'startDate': body['checkInDate'], 'endDate': body['checkOutDate']})))

    def available(self, body, service='hotel-service'):
        return self.calendar(body, service)['days'][0]['availableCount']

    def calendar_cache(self, body):
        # Observe the current generation and its value atomically, without modifying a key or TTL.
        script = """local p = 'stayora:hotel:'
local epoch = redis.call('GET', p .. 'epoch')
local generation = redis.call('GET', p .. 'generation:' .. ARGV[1])
if not epoch or not generation then return redis.error_reply('Cache generation missing') end
local key = p .. 'value:' .. ARGV[1] .. ':' .. ARGV[2] .. ':' .. epoch .. ':' .. generation
return cjson.encode({key=key, epoch=epoch, generation=generation,
    pttlMs=redis.call('PTTL', key), value=redis.call('GET', key) or false})"""
        identity = body['checkInDate'] + '/' + body['checkOutDate'] + '/false'
        state = json.loads(self.redis('EVAL', script, 0, 't%s' % body['roomTypeId'], identity, cache=True))
        if isinstance(state.get('value'), str):
            state['value'] = json.loads(state['value'])
        return state

    def missed_cache_event(self, body):
        services = ('hotel-service', 'hotel-peer')
        before = {service: self.calendar(body, service) for service in services}
        original = before['hotel-service'].get('asOf')
        self.require(bool(original) and all(row['days'][0]['availableCount'] == 1 and row.get('stale') is False
                                           and row.get('asOf') == original for row in before.values()),
                     'both cache levels contain the pre-change value', snapshots=before)
        cached = self.calendar_cache(body)
        calendar_ttl_budget(cached['pttlMs'])
        self.require(cached['value'] == before['hotel-service'], 'Redis contains the exact primed snapshot and a bounded positive TTL', cache=cached)
        self.save('f14-cache-before.json', cached)
        missing = self.arm('hotel-service', HOTEL + 'invalidate@enter', 'SKIP', {'1': 'contains:t102'})
        order = self.book(self.key('entire-event-missed'), body)
        self.hit('hotel-service', missing)
        unchanged = {service: self.calendar(body, service) for service in services}
        self.require(all(row == before[service] for service, row in unchanged.items()),
                     'missing full invalidation leaves both cache levels temporarily old', snapshots=unchanged)
        self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.room_occupancy r JOIN reserve_db.order_record o "
                                 "ON o.id=r.order_id WHERE o.order_no='%s' AND r.active=TRUE" % order['orderNo']) == '1',
                     'the booked order has its committed authoritative occupancy', orderNo=order['orderNo'])
        started = time.monotonic()
        pending = self.calendar_cache(body)
        budget = calendar_ttl_budget(pending['pttlMs'])
        self.require(pending['key'] == cached['key'] and pending['value'] == cached['value'],
                     'lost event has not changed the Redis generation or cached value', cache=pending, waitLimitSeconds=budget)
        self.save('f14-cache-pending.json', dict(pending, waitLimitSeconds=budget))
        deadline = started + budget

        def refreshed():
            # Read both instances on every poll; a stale first instance must not suppress observation of its peer.
            snapshots = {service: self.calendar(body, service) for service in services}
            with (self.evidence / 'f14-cache-polls.jsonl').open('a', encoding='utf-8') as output:
                output.write(json.dumps({'elapsedMs': int((time.monotonic() - started) * 1000), 'snapshots': snapshots}) + '\n')
            return snapshots if all(row['days'][0]['availableCount'] == 0 and row.get('stale') is False
                                    and row.get('asOf') and row['asOf'] != original for row in snapshots.values()) else None

        snapshots = self.wait(refreshed, 'full-event loss converges through observed L2 TTL and bounded refresh',
                              timeout=max(.001, deadline - time.monotonic()))
        elapsed = int((time.monotonic() - started) * 1000)
        self.require(time.monotonic() <= deadline, 'both instances refresh within the observed TTL deadline',
                     convergenceMs=elapsed, remainingL2TtlMs=pending['pttlMs'], refreshGraceMs=HOTEL_REFRESH_GRACE_MS)
        after = self.calendar_cache(body)
        calendar_ttl_budget(after['pttlMs'])
        self.require(after['key'] == cached['key'] and after['value']['days'][0]['availableCount'] == 0
                     and after['value'].get('asOf') != original and after['value'].get('stale') is False
                     and all(row.get('asOf') == after['value'].get('asOf') for row in snapshots.values()),
                     'TTL recovery replaces the original Redis value without an invalidation or manual cache reset', cache=after)
        self.save('f14-cache-after.json', dict(after, convergenceMs=elapsed))

    def f09(self):
        body = self.new_input()
        self.require(self.available(body) == self.available(body, 'hotel-peer') == 1,
                     'both hotel instances prime the same free-room snapshot')
        rule = self.arm('hotel-peer', HOTEL + 'invalidateLocal@enter', 'SKIP', {'0': 't102'})
        order = self.book(self.key('miss-broadcast'), body)
        self.hit('hotel-peer', rule)
        self.require(self.available(body, 'hotel-peer') == 1, 'one peer misses exactly one L1 invalidation broadcast')
        started = time.monotonic()
        self.wait(lambda: self.available(body) == self.available(body, 'hotel-peer') == 0, 'L1 TTL convergence', timeout=12)
        self.require(True, 'both instances converge after the missed broadcast', convergenceMs=int((time.monotonic() - started) * 1000),
                     orderNo=order['orderNo'])

    def f10(self):
        self.docker('stop', '--timeout', '3', 'task-service', timeout=20)
        try:
            order, capture = self.paid()
            number, trade = order['orderNo'], capture['tradeNo']
            # Explicit destructive fixture, confined to this new acceptance project. Preserve the evidence first.
            self.save('f10-original-charge.json', capture)
            self.sql("DELETE FROM pay_db.payment_capture WHERE order_no='%s'; DELETE FROM pay_db.provider_charge WHERE order_no='%s'; "
                     "DELETE FROM pay_db.payment_order WHERE order_no='%s'" % (number, number, number))
            self.checkout_fixture(number)
            self.effects(number, expect=503)
            self.maintenance()
            self.require(self.scalar("SELECT COUNT(*) FROM pay_db.payment_settlement WHERE order_no='%s'" % number) == '0',
                         'missing payment-side records cannot produce an actual settlement')
            pending = self.scalar("SELECT COUNT(*) FROM reserve_db.order_effect e JOIN reserve_db.order_record o ON o.id=e.order_id "
                                  "WHERE o.order_no='%s' AND e.effect_type='SETTLE' AND e.done=FALSE AND e.last_error IS NOT NULL" % number)
            self.require(self.order(number)['settlementStatus'] == 'PENDING' and pending == '1',
                         'missing funds records retain a queryable pending settlement and failure marker', tradeNo=trade)
        finally:
            self.docker('start', 'task-service')

    def f11(self):
        self.docker('stop', '--timeout', '3', 'task-service', timeout=20)
        try:
            for timing in ('enter', 'exit'):
                number = self.book(self.key('create-' + timing), self.new_input())['orderNo']
                rule = self.arm('pay-service', PAY + 'PaymentStore.create@' + timing, match={'0.orderNo': number})
                creating = self.workers.submit(self.call, 'pay-service', '/orders/' + number + '/payment', 'POST',
                                               expect=(200, 409))
                self.hit('pay-service', rule)
                self.sql("UPDATE reserve_db.orders SET expires_ms=%s-1 WHERE order_no='%s'" % (NOW, number))
                self.call('reserve-service', '/operator/orders/' + number + '/close-expired', 'POST', operator=True)
                delivery = self.workers.submit(self.effects, number, expect=(204, 503))
                if timing == 'enter':
                    self.wait(lambda: self.scalar("SELECT COUNT(*) FROM pay_db.payment_order WHERE order_no='%s' AND status='CLOSED'" % number) == '1',
                              'closed marker before payment insertion')
                self.release('pay-service', rule)
                creating.result(timeout=20)
                delivery.result(timeout=20)
                self.effects(number, expect=204)
                self.require(self.scalar("SELECT status FROM pay_db.payment_order WHERE order_no='%s'" % number) == 'CLOSED'
                             and self.order(number)['status'] == 'CLOSED_TIMEOUT',
                             'read-snapshot/create/close interleaving stays terminal: ' + timing)
                self.require(self.scalar("SELECT COUNT(*) FROM pay_db.provider_charge WHERE order_no='%s'" % number) == '0',
                             'closed payment creation cannot introduce a charge: ' + timing)
        finally:
            self.docker('start', 'task-service')

    def f12(self):
        body, key = self.new_input(), self.key('inflight-drain')
        placement = self.arm('reserve-service', BOOK + 'BookingPlacement.place@exit', match={'0.requestId': key})
        creating = self.workers.submit(self.book, key, body)
        self.hit('reserve-service', placement)
        rebuilding = self.arm('reserve-peer', BOOK + 'RoomRebuild.restore@enter', match={'2': 'false'})
        rebuild = self.workers.submit(self.call, 'reserve-peer', '/operator/rooms/rebuild', 'POST', operator=True)
        self.wait(lambda: int(self.scalar("SELECT COUNT(*) FROM performance_schema.data_lock_waits w "
                  "JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID "
                  "WHERE l.OBJECT_SCHEMA='reserve_db' AND l.OBJECT_NAME='room_maintenance'")) > 0,
                  'rebuild waits for an actual in-flight room writer', timeout=10)
        self.require(not creating.done() and not rebuild.done(), 'rebuild is waiting on the placement transaction before draining')
        self.release('reserve-service', placement)
        order = creating.result(timeout=20)
        self.hit('reserve-peer', rebuilding)
        self.require(self.scalar("SELECT state FROM reserve_db.room_maintenance WHERE id=1") == 'REBUILDING',
                     'rebuild begins only after the prior writer commits')
        for service in ('reserve-service', 'reserve-peer'):
            self.book(self.key('fenced'), self.new_input(), service, expect=503)
        self.release('reserve-peer', rebuilding)
        result = rebuild.result(timeout=45)
        namespace = self.scalar('SELECT active_namespace FROM reserve_db.room_maintenance WHERE id=1')
        self.require(result['batchId'] == namespace and self.order(order['orderNo'])['status'] == 'PENDING_PAYMENT',
                     'completed namespace includes the drained committed order')
        self.require(self.available(body) == self.available(body, 'hotel-peer') == 0,
                     'two reserve instances expose the same occupancy after switch')

    def f13(self):
        import re
        self.docker('stop', '--timeout', '3', 'task-service', timeout=20)
        try:
            number = self.book(self.key('dead-letter'), self.new_input())['orderNo']
            self.call('pay-service', '/orders/' + number + '/payment', 'POST')
            exhausted = self.arm('reserve-service', ROCKET + 'consume@enter', 'EXHAUST',
                                  {'0.tags': 'PAYMENT_CAPTURED', '1.group': 'stayora-reserve-capture'}, limit=100)
            failed = self.arm('reserve-service', OUTBOX + 'consumeBatch@enter', 'THROW',
                              {'0.aggregateId': number, '1.group': 'stayora-reserve-capture'}, limit=100)
            capture = self.charge(number)
            self.hit('reserve-service', failed)
            self.hit('reserve-service', exhausted)
            event = self.payment_event(number)
            self.wait(lambda: self.scalar("SELECT status FROM pay_db.outbox_event WHERE event_id='%s'" % event) == 'SENT',
                      'broker delivery confirmed')
            failures = self.wait(lambda: self.call('reserve-service', '/operator/events/failures/' + number, operator=True),
                                 'persistent consumer failure alert')
            self.require(any(row['event_id'] == event and row['consumer_name'] == 'stayora-reserve-capture' for row in failures),
                         'failure alert identifies the exact event and consumer group', alerts=failures)
            self.require(self.order(number)['status'] == 'PENDING_PAYMENT', 'SENT does not imply the failed consumer applied its business effect')
            requests = self.wait(lambda: exhausted_sendbacks(self.control('reserve-service'), exhausted, event,
                                                           'stayora-reserve-capture'), 'native broker exhaustion request', timeout=20)
            self.save('f13-native-sendback.json', requests)
            self.require(True, 'selected original event requests exhaustion in the actual native send-back call', requests=requests)
            def query():
                result = self.docker('exec', '-T', 'rocketmq-broker', 'sh', 'mqadmin', 'queryMsgByKey',
                                     '-n', 'rocketmq-namesrv:9876', '-t', '%DLQ%stayora-reserve-capture', '-k', event,
                                     timeout=20, check=False)
                text = result.stdout.decode('utf-8', errors='replace')
                return text if result.returncode == 0 and re.search(r'\b[0-9A-Fa-f]{32,48}\b', text) else None
            proof = self.wait(query,
                              'original event reaches the actual broker DLQ', timeout=45)
            (self.evidence / 'f13-dlq-query.log').write_text(proof, encoding='utf-8')
            self.require(True, 'broker DLQ query by original event ID returns its message', eventId=event,
                         fixture='acceptance agent marks only the selected message and requests maxReconsumeTimes=0 in its native send-back; Broker stores the actual DLQ message')
            self.control('reserve-service', 'clear')
            self.call('pay-service', '/operator/events/' + event + '/replay', 'POST', operator=True, expect=204)
            self.wait(lambda: self.order(number)['status'] == 'PAID', 'original event replay')
            self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.order_capture_receipt WHERE trade_no='%s'" % capture['tradeNo']) == '1'
                         and not self.call('reserve-service', '/operator/events/failures/' + number, operator=True),
                         'original-ID replay repairs the missing effect once and clears its failure alert')
        finally:
            self.control('reserve-service', 'clear')
            self.docker('start', 'task-service')

    def f14(self):
        body = self.new_input()
        loader = self.arm('hotel-service', HOTEL + 'load@exit')
        reading = self.workers.submit(self.calendar, body)
        self.hit('hotel-service', loader)
        order = self.book(self.key('loader-race'), body)
        self.wait(lambda: self.scalar("SELECT COUNT(*) FROM hotel_db.event_consumption WHERE aggregate_id='%s' "
                                      "AND consumer_name='stayora-hotel-calendar'" % order['orderNo']) != '0', 'calendar invalidation consumed')
        self.release('hotel-service', loader)
        response = reading.result(timeout=20)
        self.require(response['days'][0]['availableCount'] == 0,
                     'delayed old source loader cannot return or refill old availability')
        self.missed_cache_event(self.new_input())

    def reconfigure(self, service, **environment):
        config = json.loads(self.compose_file.read_text(encoding='utf-8'))
        config['services'][service]['environment'].update(environment)
        self.compose_file.write_text(json.dumps(config, indent=2), encoding='utf-8')
        self.docker('up', '-d', '--no-build', '--no-deps', '--force-recreate', service, timeout=180)
        self.ready(service)

    def f17(self):
        body=self.new_input(room_type=101)
        key=self.key('first-candidate-conflict')
        barrier=self.arm('reserve-service',BOOK+'BookingHold.execute@exit',match={'0':'hold','2.requestId':key})
        booking=self.workers.submit(self.book,key,body)
        self.hit('reserve-service',barrier)
        first_token=self.token_for(key)
        observation=self.hold_observation(body,first_token)
        self.require(observation['marker']=='HELD' and all(piece['ownedMembers'] for piece in observation['slices']),
                     'first physical candidate has a real Lua hold before the database conflict',attemptToken=first_token)
        blocker='f17-'+uuid.uuid4().hex
        try:
            self.sql("START TRANSACTION; SELECT room_id FROM reserve_db.room_guard WHERE room_id=1011 FOR UPDATE; "
                     "INSERT INTO reserve_db.room_occupancy(room_id,start_ms,end_ms,active,seed_key) "
                     "SELECT 1011,start_ms,end_ms,TRUE,'%s' FROM reserve_db.booking_request WHERE request_id='%s'; COMMIT;"%(blocker,key))
            self.release('reserve-service',barrier)
            order=booking.result(timeout=25)
            self.require(order['roomId']==1012,'database conflict on first held room falls through to the second physical room',orderNo=order['orderNo'])
            self.require(self.token_for(key)!=first_token and self.no_hold(body,first_token),
                         'failed first candidate releases its exact token before keeping the second booking')
            self.require(self.scalar("SELECT COUNT(*) FROM reserve_db.order_record WHERE order_no='%s'"%order['orderNo'])=='1',
                         'candidate retry creates one order and no duplicate successful request')
        finally:
            self.control('reserve-service','clear')
            self.sql("DELETE FROM reserve_db.room_occupancy WHERE seed_key='%s' AND order_id IS NULL"%blocker)

    def f15(self):
        self.require(int(self.scalar("SELECT COUNT(*) FROM reserve_db.room_occupancy WHERE active=TRUE AND order_id IS NOT NULL")) > 1,
                     'rebuild has multiple real committed occupancies to replay')
        previous = self.scalar('SELECT active_namespace FROM reserve_db.room_maintenance WHERE id=1')
        barrier = self.arm('reserve-service', BOOK + 'RoomRebuild.check@exit', match={'2': 'false'})
        rebuilding = self.workers.submit(self.call, 'reserve-service', '/operator/rooms/rebuild', 'POST', operator=True)
        self.hit('reserve-service', barrier)
        failed_batch = self.scalar('SELECT rebuild_batch FROM reserve_db.room_maintenance WHERE id=1')
        self.require(bool(self.redis('KEYS', 'booking:' + failed_batch + ':*')), 'interrupted rebuild already wrote a partial new Redis namespace')
        self.docker('kill', '-s', 'KILL', 'reserve-service', timeout=20)
        self.require(self.lost(rebuilding), 'actual process death interrupts the partial rebuild')
        self.docker('start', 'reserve-service')
        self.ready('reserve-service')
        self.reconfigure('reserve-peer', STAYORA_MQ_ENABLED='false')
        self.require(self.scalar('SELECT active_namespace FROM reserve_db.room_maintenance WHERE id=1') == previous
                     and self.scalar('SELECT state FROM reserve_db.room_maintenance WHERE id=1') == 'REBUILDING',
                     'partial failed namespace never switches after either instance restarts')
        for service in ('reserve-service', 'reserve-peer'):
            self.book(self.key('restart-fenced'), self.new_input(), service, expect=503)
        complete = self.call('reserve-peer', '/operator/rooms/rebuild', 'POST', operator=True)
        self.require(complete['batchId'] != failed_batch
                     and self.scalar('SELECT active_namespace FROM reserve_db.room_maintenance WHERE id=1') == complete['batchId'],
                     'only a complete new replay switches the namespace')
        self.require(self.book(self.key('after-repair'), self.new_input())['roomId'] == 1021,
                     'new writes resume after the partner completes recovery')

    def f16(self):
        barrier = self.arm('reserve-service', OUTBOX + 'claimAfterAcknowledging@enter',
                           match={'0.event.type': 'ORDER_CREATED'})
        order = self.book(self.key('lease-owner'), self.new_input())
        number = order['orderNo']
        self.hit('reserve-service', barrier)
        event = self.scalar("SELECT event_id FROM reserve_db.outbox_event WHERE aggregate_id='%s' AND event_type='ORDER_CREATED'" % number)
        original = self.scalar("SELECT lease_token FROM reserve_db.outbox_event WHERE event_id='%s'" % event)
        self.require(bool(original), 'first real sender owns an unexpired durable lease', eventId=event)
        self.reconfigure('reserve-peer', STAYORA_MQ_ENABLED='true')
        self.wait(lambda: self.scalar("SELECT status FROM reserve_db.outbox_event WHERE event_id='%s'" % event) == 'SENT',
                  'second sender waits for actual lease expiration and takes over', timeout=55)
        attempts = self.scalar("SELECT attempt_count FROM reserve_db.outbox_event WHERE event_id='%s'" % event)
        observe = self.arm('reserve-service', 'org.springframework.jdbc.core.JdbcTemplate.update@exit', 'OBSERVE',
                           {'0': "contains:UPDATE outbox_event SET status='SENT'"}, limit=10)
        self.release('reserve-service', barrier)
        state = self.hit('reserve-service', observe)
        self.require(any(e.get('updatedRows') == 0 for e in state['events'] if e['rule'] == observe),
                     'late old sender update actually affects zero database rows')
        self.require(int(attempts) >= 2
                     and self.scalar("SELECT status FROM reserve_db.outbox_event WHERE event_id='%s'" % event) == 'SENT',
                     'old lease cannot overwrite the new sender SENT state')
        self.wait(lambda: self.scalar("SELECT COUNT(*) FROM marketing_db.event_consumption WHERE event_id='%s' "
                                      "AND consumer_name='stayora-marketing-draw-orders'" % event) == '1', 'one inbox receipt after takeover')
        self.require(True, 'takeover and late old sender retain one business consumption')
        self.reconfigure('reserve-peer', STAYORA_MQ_ENABLED='false')

    def f18(self):
        body, key = self.new_input(), self.key('postcommit-kill')
        gate = self.arm('reserve-service', BOOK + 'BookingService.placeWithDeadlockRetry@exit', match={'0.requestId': key})
        request = self.workers.submit(self.book, key, body)
        self.hit('reserve-service', gate)
        row = self.scalar("SELECT CONCAT(status,':',order_no,':',attempt_token) FROM reserve_db.booking_request WHERE request_id='%s'" % key)
        status, number, token = row.split(':')
        self.require(status == 'SUCCEEDED', 'placement transaction has committed before the process is killed', orderNo=number, attemptToken=token)
        self.docker('kill', '-s', 'KILL', 'reserve-service', timeout=20)
        self.require(self.lost(request), 'postcommit process death loses the actual booking response')
        self.wait(lambda: self.scalar("SELECT (%s>attempt_deadline_ms) FROM reserve_db.booking_request WHERE request_id='%s'" % (NOW, key)) == '1',
                  'real short attempt deadline elapses')
        attempt, slices = self.hold_keys(body, token)
        self.redis('DEL', *slices)
        self.docker('start', 'reserve-service')
        self.ready('reserve-service')
        self.sql("UPDATE reserve_db.room_occupancy r JOIN reserve_db.order_record o ON o.id=r.order_id "
                 "SET r.reconcile_after_ms=0 WHERE o.order_no='%s'" % number)
        self.wait(lambda: all(piece['ownedMembers'] for piece in self.hold_observation(body, token)['slices']),
                  'automatic scan restores successful active token after short deadline', timeout=90)
        self.require(self.lookup(key)['orderNo'] == number
                     and self.scalar("SELECT attempt_token FROM reserve_db.booking_request WHERE request_id='%s'" % key) == token,
                     'successful original order and token survive and are repaired, rather than aborted')
        self.require(self.results['F01']['status'] == 'passed', 'precommit crash control group was independently tested by F01')

    def archive_candidate(self):
        number = self.book(self.key('archive-late'), self.new_input())['orderNo']
        self.call('pay-service', '/orders/' + number + '/payment', 'POST')
        capture = self.charge(number, deliver=False)
        self.cancel(number)
        self.effects(number, expect=204)
        self.wait(lambda: self.scalar("SELECT COUNT(*) FROM reserve_db.outbox_event WHERE aggregate_id='%s' AND status<>'SENT'" % number) == '0',
                  'archive candidate publication drained')
        self.sql("UPDATE reserve_db.orders SET terminal_ms=%s-7948800000,checkout_ms=%s-7948800000," 
                 "checkin_ms=%s-8035200000 WHERE order_no='%s'" % (NOW, NOW, NOW, number))
        return number, capture, self.scalar("SELECT id FROM reserve_db.order_identity WHERE order_no='%s'" % number)

    def f19(self):
        self.docker('stop', '--timeout', '3', 'task-service', timeout=20)
        self.reconfigure('reserve-service', STAYORA_ARCHIVE_ENABLED='true')
        try:
            for first in ('archive', 'capture'):
                number, capture, order_id = self.archive_candidate()
                if first == 'archive':
                    hold = self.arm('reserve-service', BOOK + 'OrderLocation.lockId@exit', match={'0': order_id})
                    blocked = self.arm('reserve-service', BOOK + 'OrderLocation.lockNumber@enter', 'OBSERVE', {'0': number})
                    archive = self.workers.submit(self.call, 'reserve-service', '/operator/orders/archive', 'POST', operator=True)
                    self.hit('reserve-service', hold)
                    self.callback(capture)
                    self.hit('reserve-service', blocked)
                    self.release('reserve-service', hold)
                    archive.result(timeout=30)
                else:
                    hold = self.arm('reserve-service', BOOK + 'OrderLocation.lockNumber@exit', match={'0': number})
                    blocked = self.arm('reserve-service', BOOK + 'OrderLocation.lockId@enter', 'OBSERVE', {'0': order_id})
                    self.callback(capture)
                    self.hit('reserve-service', hold)
                    archive = self.workers.submit(self.call, 'reserve-service', '/operator/orders/archive', 'POST', operator=True)
                    self.hit('reserve-service', blocked)
                    self.release('reserve-service', hold)
                    archive.result(timeout=30)
                self.wait(lambda: self.scalar("SELECT COUNT(*) FROM reserve_db.order_capture_receipt WHERE trade_no='%s'" % capture['tradeNo']) == '1',
                          'late capture reaches its terminal order')
                self.effects(number, expect=204)
                self.callback(capture)
                self.effects(number, expect=204)
                self.wait(lambda: self.scalar("SELECT COUNT(*) FROM reserve_db.outbox_event WHERE aggregate_id='%s' AND status<>'SENT'" % number) == '0',
                          'refund events drained')
                self.call('reserve-service', '/operator/orders/archive', 'POST', operator=True)
                self.require(self.scalar("SELECT archived FROM reserve_db.order_identity WHERE order_no='%s'" % number) == '1'
                             and self.order(number)['status'] == 'CANCELLED'
                             and self.order(number)['refundStatus'] == 'REFUNDED',
                             'concurrent archive/capture retains historical terminal identity: ' + first, orderNo=number)
                self.require(self.scalar("SELECT COUNT(*) FROM pay_db.payment_refund WHERE trade_no='%s'" % capture['tradeNo']) == '1',
                             'repeated late capture refunds exactly once: ' + first)
        finally:
            self.docker('start', 'task-service')
