"""Exercise the actual F14 TTL sequence against a simulated clock, including legitimate TTLs over 40s."""
import copy
import json
import tempfile
import unittest
from collections import Counter
from pathlib import Path
from unittest.mock import patch

from fault_cases import FaultCases, calendar_ttl_budget


class Clock:
    def __init__(self):
        self.now = 0.

    def monotonic(self):
        return self.now


class CacheFixture(FaultCases):
    def __init__(self, folder, clock, ttl):
        self.evidence, self.clock, self.expiry = folder, clock, ttl / 1000
        self.ttl = ttl
        self.booked = False
        self.polls = Counter()
        self.proofs = []
        self.stuck_peer = False
        self.stale_peer = False
        self.renew_generation = False
        self.body = {'roomTypeId': 102, 'checkInDate': '2027-01-25', 'checkOutDate': '2027-01-26'}

    def snapshot(self, service='hotel-service'):
        expired = self.booked and self.clock.now >= self.expiry
        fresh = expired and not (self.stuck_peer and service == 'hotel-peer')
        return {'roomTypeId': 102, 'asOf': 'new-source' if fresh else 'original-source',
                'stale': bool(fresh and self.stale_peer and service == 'hotel-peer'),
                'days': [{'date': self.body['checkInDate'], 'availableCount': 0 if fresh else 1}]}

    def calendar(self, body, service='hotel-service'):
        self.polls[service] += 1
        return self.snapshot(service)

    def calendar_cache(self, body):
        expired = self.booked and self.clock.now >= self.expiry
        return {'key': 'original-key' if not (self.booked and self.renew_generation) else 'another-generation',
                'epoch': 'epoch', 'generation': 'generation',
                'pttlMs': 60000 if expired else self.ttl - int(self.clock.now * 1000),
                'value': self.snapshot()}

    def key(self, suffix):
        return suffix

    def arm(self, *args, **kwargs):
        return 'missed-event'

    def hit(self, *args, **kwargs):
        pass

    def book(self, *args, **kwargs):
        self.booked = True
        return {'orderNo': 'committed-order'}

    def scalar(self, query):
        return '1'

    def require(self, condition, label, **proof):
        if not condition:
            raise AssertionError(label)
        self.proofs.append({'label': label, **proof})

    def save(self, name, value):
        (self.evidence / name).write_text(json.dumps(value), encoding='utf-8')

    def wait(self, function, label, timeout=60):
        end = self.clock.now + timeout
        while self.clock.now < end:
            value = function()
            if value:
                return value
            self.clock.now += .25
        raise AssertionError('Timed out: ' + label)


class CacheTimingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.clock = Clock()
        self.folder = Path(self.temp.name)

    def execute(self, fixture):
        with patch('fault_cases.time.monotonic', self.clock.monotonic):
            fixture.missed_cache_event(fixture.body)

    def test_legitimate_58_second_ttl_cannot_fail_at_40_seconds(self):
        fixture = CacheFixture(self.folder, self.clock, 58000)
        self.execute(fixture)
        self.assertEqual(self.clock.now, 58.)
        self.assertEqual(fixture.polls['hotel-service'], fixture.polls['hotel-peer'])
        self.assertGreater(fixture.polls['hotel-peer'], 160)
        pending = json.loads((self.folder / 'f14-cache-pending.json').read_text())
        self.assertEqual(pending['pttlMs'], 58000)
        self.assertEqual(pending['waitLimitSeconds'], 63)
        after = json.loads((self.folder / 'f14-cache-after.json').read_text())
        self.assertEqual(after['convergenceMs'], 58000)
        self.assertEqual(after['value']['days'][0]['availableCount'], 0)

    def test_maximum_real_ttl_has_a_finite_65_second_deadline(self):
        fixture = CacheFixture(self.folder, self.clock, 60000)
        self.execute(fixture)
        self.assertEqual(self.clock.now, 60.)
        self.assertEqual(calendar_ttl_budget(60000), 65)

    def test_one_instance_that_stays_old_is_not_accepted(self):
        fixture = CacheFixture(self.folder, self.clock, 1000)
        fixture.stuck_peer = True
        with self.assertRaisesRegex(AssertionError, 'Timed out'):
            self.execute(fixture)
        self.assertEqual(self.clock.now, 6.)
        self.assertFalse((self.folder / 'f14-cache-after.json').exists())

    def test_fallback_snapshot_does_not_count_as_fresh_recovery(self):
        fixture = CacheFixture(self.folder, self.clock, 1000)
        fixture.stale_peer = True
        with self.assertRaisesRegex(AssertionError, 'Timed out'):
            self.execute(fixture)

    def test_a_second_invalidation_cannot_masquerade_as_ttl_recovery(self):
        fixture = CacheFixture(self.folder, self.clock, 58000)
        fixture.renew_generation = True
        with self.assertRaisesRegex(AssertionError, 'generation'):
            self.execute(fixture)

    def test_missing_persistent_or_out_of_contract_cache_is_rejected(self):
        for ttl in (-2, -1, 0, 60001, None, '58000', True):
            with self.subTest(ttl=ttl), self.assertRaises(AssertionError):
                calendar_ttl_budget(ttl)

    def test_expired_redis_value_with_an_old_local_snapshot_is_not_accepted(self):
        fixture = CacheFixture(self.folder, self.clock, 1000)
        original = fixture.calendar_cache
        def expired_but_local(body):
            state = original(body)
            if fixture.booked:
                state['pttlMs'] = -2
            return state
        fixture.calendar_cache = expired_but_local
        with self.assertRaisesRegex(AssertionError, 'PTTL'):
            self.execute(fixture)

    def test_snapshot_change_without_a_new_source_timestamp_is_not_accepted(self):
        fixture = CacheFixture(self.folder, self.clock, 1000)
        original = fixture.snapshot
        def same_timestamp(service='hotel-service'):
            row = original(service)
            row['asOf'] = 'original-source'
            return row
        fixture.snapshot = same_timestamp
        with self.assertRaisesRegex(AssertionError, 'Timed out'):
            self.execute(fixture)

    def test_observation_reads_the_production_key_without_resetting_ttl(self):
        fixture = CacheFixture(self.folder, self.clock, 58000)
        cached = fixture.calendar_cache(fixture.body)
        cached['value'] = json.dumps(cached['value'])
        calls = []
        def redis(*arguments, **kwargs):
            calls.append((arguments, kwargs))
            return json.dumps(copy.deepcopy(cached))
        fixture.redis = redis
        state = FaultCases.calendar_cache(fixture, fixture.body)
        arguments, kwargs = calls[0]
        self.assertEqual(arguments[0], 'EVAL')
        self.assertEqual(arguments[2:], (0, 't102', '2027-01-25/2027-01-26/false'))
        self.assertEqual(kwargs, {'cache': True})
        self.assertNotRegex(arguments[1], r"redis\.call\('(SET|DEL|EXPIRE|PEXPIRE)")
        self.assertEqual(state['value']['asOf'], 'original-source')


if __name__ == '__main__':
    unittest.main()
