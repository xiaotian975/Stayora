"""F13 must prove the outgoing native request for the exact original message, beyond a local counter."""
import copy
import unittest

from fault_cases import exhausted_sendbacks


class ExhaustionEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.event = {'rule': 'F13-11', 'action': 'EXHAUST_REQUEST',
                      'point': 'org.apache.rocketmq.client.impl.MQClientAPIImpl.consumerSendMessageBack@enter',
                      'eventId': 'original-event', 'consumerGroup': 'stayora-reserve-capture',
                      'originalMaxReconsumeTimes': 5, 'requestedMaxReconsumeTimes': 0}

    def proof(self, events):
        return exhausted_sendbacks({'events': events}, 'F13-11', 'original-event', 'stayora-reserve-capture')

    def test_native_original_event_request_is_preserved_as_evidence(self):
        self.assertEqual(self.proof([self.event]), [self.event])

    def test_local_counter_hit_does_not_prove_a_broker_request(self):
        self.assertEqual(self.proof([{'rule': 'F13-11', 'action': 'EXHAUST', 'hit': 1}]), [])

    def test_another_event_group_or_rule_is_rejected(self):
        for key in ('eventId', 'consumerGroup', 'rule'):
            event = copy.deepcopy(self.event)
            event[key] = 'different'
            with self.subTest(key=key):
                self.assertEqual(self.proof([event]), [])

    def test_normal_or_unproved_native_arguments_are_rejected(self):
        for key, value in (('requestedMaxReconsumeTimes', 5), ('originalMaxReconsumeTimes', 0),
                           ('action', 'EXHAUST'), ('point', 'com.stayora.common.messaging.RocketEvents.consume@enter')):
            event = copy.deepcopy(self.event)
            event[key] = value
            with self.subTest(key=key):
                self.assertEqual(self.proof([event]), [])


if __name__ == '__main__':
    unittest.main()
