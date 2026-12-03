"""Precise token ownership in a date ZSet shared by adjacent reservations."""
import copy
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from fault_suite import FaultSuite


class FaultHoldTest(unittest.TestCase):
    TARGET = '86b81693-25c5-4897-9c4c-517f1d0f08e7'
    NEIGHBOUR = '764f6a4a-e3fa-40b2-b38b-4950ebd43b04'
    BODY = {'roomTypeId': 102, 'checkInDate': '2026-12-25'}
    FIRST = 'booking:{1:102}:room:1021:20261225'
    SECOND = 'booking:{1:102}:room:1021:20261226'

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.suite = FaultSuite(Path(self.temp.name) / 'faults-20261203-204848-192')
        self.addCleanup(lambda: self.suite.workers.shutdown(wait=False, cancel_futures=True))

    def observe(self, members=None, marker=''):
        members = members or {}
        commands = []

        def redis(*args, **kwargs):
            commands.append(args)
            if args[0] == 'GET':
                return marker
            if args[0] == 'ZRANGEBYSCORE':
                return '\n'.join(members.get(args[1], []))
            raise AssertionError('Observation must not mutate Redis')

        with patch.object(self.suite, 'sql', return_value='\n'):
            with patch.object(self.suite, 'redis', side_effect=redis):
                result = self.suite.hold_observation(self.BODY, self.TARGET)
        return result, commands

    def test_original_other_token_is_not_an_orphan_of_the_killed_request(self):
        root = Path(__file__).resolve().parents[2] / 'evidence/phase8/faults-20261203-204848-192'
        target = (root / 'docker-026.log').read_text().strip()
        neighbour = (root / 'docker-033.log').read_text().strip()
        self.assertEqual(target, self.TARGET)
        self.assertEqual(neighbour.split(':')[0], self.NEIGHBOUR)
        result, calls = self.observe({self.FIRST: [neighbour]})
        self.assertTrue(result['released'])
        self.assertEqual([c[1] for c in calls if c[0] == 'ZRANGEBYSCORE'], [self.FIRST, self.SECOND])

    def test_target_remaining_in_first_slice_is_rejected(self):
        result, _ = self.observe({self.FIRST: [self.TARGET + ':1798214400000']})
        self.assertFalse(result['released'])

    def test_target_remaining_only_in_second_slice_is_rejected(self):
        result, _ = self.observe({self.FIRST: [self.NEIGHBOUR + ':1798171200000'],
                                  self.SECOND: [self.TARGET + ':1798257600000']})
        self.assertFalse(result['released'])
        self.assertEqual(result['slices'][1]['ownedMembers'], [self.TARGET + ':1798257600000'])

    def test_both_slices_are_read_even_when_the_first_contains_target(self):
        _, calls = self.observe({self.FIRST: [self.TARGET + ':1798214400000']})
        self.assertEqual(sum(c[0] == 'ZRANGEBYSCORE' for c in calls), 2)

    def test_target_at_any_other_end_time_still_counts_as_residual_ownership(self):
        result, _ = self.observe({self.SECOND: [self.TARGET + ':1']})
        self.assertFalse(result['released'])

    def test_marker_held_without_slices_is_still_not_released(self):
        result, _ = self.observe(marker='HELD')
        self.assertFalse(result['released'])

    def test_released_marker_with_no_owned_members_passes(self):
        result, _ = self.observe(marker='RELEASED')
        self.assertTrue(result['released'])

    def test_expired_marker_with_no_owned_members_passes(self):
        result, _ = self.observe()
        self.assertTrue(result['released'])

    def test_adjacent_members_are_observed_without_deleting_or_altering_them(self):
        members = {self.FIRST: [self.NEIGHBOUR + ':1798171200000'],
                   self.SECOND: ['86b81693-25c5-4897-9c4c-517f1d0f08e8:1798344000000']}
        before = copy.deepcopy(members)
        result, calls = self.observe(members)
        self.assertTrue(result['released'])
        self.assertEqual(members, before)
        self.assertTrue(all(c[0] in ('GET', 'ZRANGEBYSCORE') for c in calls))
        self.assertEqual(result['slices'][0]['members'], before[self.FIRST])

    def test_malformed_member_is_not_silently_ignored(self):
        with self.assertRaises(ValueError):
            self.observe({self.FIRST: ['bad-member']})

    def test_malformed_owner_is_not_silently_ignored(self):
        with self.assertRaises(ValueError):
            self.observe({self.FIRST: ['bad-owner:1798171200000']})

    def test_invalid_metadata_marker_is_rejected(self):
        with self.assertRaises(ValueError):
            self.observe(marker='unexpected')

    def test_saved_observation_records_both_slices_and_ownership(self):
        self.observe({self.FIRST: [self.NEIGHBOUR + ':1798171200000'],
                      self.SECOND: [self.TARGET + ':1798257600000']})
        row = json.loads((self.suite.evidence / 'redis-hold-checks.jsonl').read_text())
        self.assertEqual(row['token'], self.TARGET)
        self.assertEqual(len(row['slices']), 2)
        self.assertFalse(row['released'])
        self.assertEqual(row['slices'][0]['ownedMembers'], [])
        self.assertEqual(row['slices'][1]['ownedMembers'], [self.TARGET + ':1798257600000'])


if __name__ == '__main__':
    unittest.main()
