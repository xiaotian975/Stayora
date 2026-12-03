"""MySQL CLI scalar framing, including the exact blank namespace from the failed run."""
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from fault_suite import FaultSuite


class FaultSqlTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.suite = FaultSuite(Path(self.temp.name) / 'faults-20261203-203726-500')
        self.addCleanup(lambda: self.suite.workers.shutdown(wait=False, cancel_futures=True))

    def scalar(self, output):
        with patch.object(self.suite, 'docker', return_value=subprocess.CompletedProcess([], 0, output)):
            return self.suite.scalar('SELECT fixture')

    def test_original_blank_namespace_row_is_preserved(self):
        source = Path(__file__).resolve().parents[2] / 'evidence/phase8/faults-20261203-203726-500/docker-010.log'
        original = source.read_bytes()
        self.assertIn(original, (b'\n', b'\r\n'))
        self.assertEqual(self.scalar(original), '')

    def test_empty_namespace_generates_the_initial_redis_prefix(self):
        body = {'roomTypeId': 102, 'checkInDate': '2026-12-23'}
        token = '7310ffb6-04aa-4b32-b4b7-01b710d99973'
        with patch.object(self.suite, 'docker', return_value=subprocess.CompletedProcess([], 0, b'\n')):
            marker, slices = self.suite.hold_keys(body, token)
        self.assertEqual(marker, 'booking:{1:102}:room:1021:attempt:' + token)
        self.assertEqual(slices, ['booking:{1:102}:room:1021:20261223', 'booking:{1:102}:room:1021:20261224'])

    def test_rebuilt_namespace_is_preserved_in_keys(self):
        batch = '42029135-0c24-4879-843f-aaef5732ba95'
        with patch.object(self.suite, 'docker', return_value=subprocess.CompletedProcess([], 0, (batch + '\n').encode())):
            marker, slices = self.suite.hold_keys({'roomTypeId': 102, 'checkInDate': '2026-12-23'}, 'fixture-token')
        self.assertTrue(marker.startswith('booking:' + batch + ':{1:102}:'))

    def test_zero_is_not_an_empty_result(self):
        self.assertEqual(self.scalar(b'0\n'), '0')

    def test_sql_null_remains_distinct_from_empty_string(self):
        self.assertEqual(self.scalar(b'NULL\n'), 'NULL')

    def test_spaces_inside_a_cell_are_preserved(self):
        self.assertEqual(self.scalar(b'  value  \n'), '  value  ')

    def test_utf8_bom_and_windows_newline_are_supported(self):
        self.assertEqual(self.scalar(b'\xef\xbb\xbfvalue\r\n'), 'value')

    def test_no_row_is_rejected_instead_of_becoming_an_empty_namespace(self):
        with self.assertRaisesRegex(ValueError, '0 row'):
            self.scalar(b'')

    def test_multiple_rows_are_rejected_instead_of_taking_the_last(self):
        with self.assertRaisesRegex(ValueError, '2 row'):
            self.scalar(b'first\nsecond\n')

    def test_multiple_columns_are_rejected(self):
        with self.assertRaises(ValueError):
            self.scalar(b'first\tsecond\n')

    def test_missing_namespace_row_cannot_pass_a_no_hold_assertion(self):
        with patch.object(self.suite, 'docker', return_value=subprocess.CompletedProcess([], 0, b'')):
            with self.assertRaises(ValueError):
                self.suite.no_hold({'roomTypeId': 102, 'checkInDate': '2026-12-23'}, 'fixture-token')

    def test_missing_or_null_attempt_token_is_rejected(self):
        for output in (b'\n', b'NULL\n', b'not-a-token\n'):
            with self.subTest(output=output):
                with patch.object(self.suite, 'docker', return_value=subprocess.CompletedProcess([], 0, output)):
                    with self.assertRaises(ValueError):
                        self.suite.token_for('fixture')


if __name__ == '__main__':
    unittest.main()
