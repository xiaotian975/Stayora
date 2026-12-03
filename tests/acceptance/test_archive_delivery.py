"""Reject corrupt acceptance evidence using a copy of the actual successful run."""
import json
import shutil
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from archive_delivery import INPUTS, digest, load, seal, validate


class ArchiveDeliveryTest(unittest.TestCase):
    def setUp(self):
        root = Path(__file__).resolve().parents[2]
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.evidence = Path(self.temp.name) / 'delivery-20261203-174337-071'
        self.evidence.mkdir()
        for name in INPUTS:
            shutil.copyfile(root / 'evidence/phase8' / self.evidence.name / name, self.evidence / name)

    def mutate(self, name, change):
        path = self.evidence / name
        value = load(path)
        change(value)
        path.write_text(json.dumps(value), encoding='utf-8')

    def test_original_passes_and_archive_has_only_allowlisted_bytes(self):
        original = {name: digest((self.evidence / name).read_bytes()) for name in INPUTS}
        (self.evidence / '.env').write_text('must-not-be-archived', encoding='utf-8')
        output = Path(self.temp.name) / 'sealed.zip'
        result = seal(self.evidence, output)
        self.assertTrue(result['rawMachineReportsVerified'])
        self.assertFalse(result['wholeProjectAccepted'])
        with ZipFile(output) as archive:
            self.assertEqual(set(archive.namelist()), {'evidence/' + name for name in INPUTS} | {'README.md', 'acceptance.json'})
            for name in INPUTS:
                self.assertEqual(digest(archive.read('evidence/' + name)), original[name])
        self.assertEqual(original, {name: digest((self.evidence / name).read_bytes()) for name in INPUTS})
        with self.assertRaises(FileExistsError):
            seal(self.evidence, output)

    def test_missing_runtime_order_is_rejected(self):
        self.mutate('postman-cancel-refund.json', lambda d: d['variables'].pop('orderNo'))
        with self.assertRaises(ValueError):
            validate(self.evidence)

    def test_invalid_fixture_is_rejected(self):
        self.mutate('postman-cancel-refund.json', lambda d: d.update(fixtureValid=False))
        with self.assertRaises(ValueError):
            validate(self.evidence)

    def test_failed_assertion_is_rejected(self):
        self.mutate('postman-cancel-refund.json', lambda d: d['executions'][0]['assertions'][0].update(passed=False))
        with self.assertRaises(ValueError):
            validate(self.evidence)

    def test_wrong_checkout_order_is_rejected(self):
        self.mutate('postman-checkout-settlement.json', lambda d: d['variables'].update(checkoutOrderNo='00000000-0000-4000-8000-000000000000'))
        with self.assertRaises(ValueError):
            validate(self.evidence)

    def test_snapshot_hash_is_verified(self):
        self.mutate('persistence-result.json', lambda d: d.update(beforeSha256='0' * 64))
        with self.assertRaises(ValueError):
            validate(self.evidence)

    def corrupt_rows(self, change):
        rows = [json.loads(line) for line in (self.evidence / 'persistence-before.jsonl').read_text(encoding='utf-8-sig').splitlines() if line.strip()]
        change(rows)
        data = ('\n'.join(json.dumps(row) for row in rows) + '\n').encode()
        for name in ('persistence-before.jsonl', 'persistence-after.jsonl'):
            (self.evidence / name).write_bytes(data)
        self.mutate('persistence-result.json', lambda d: d.update(beforeSha256=digest(data), afterSha256=digest(data), recordCount=len(rows)))

    def test_wrong_refund_amount_even_with_consistent_hashes_is_rejected(self):
        self.corrupt_rows(lambda rows: next(row for row in rows if row[0] == 'refund').__setitem__(3, 1))
        with self.assertRaises(ValueError):
            validate(self.evidence)

    def test_duplicate_refund_is_rejected(self):
        self.corrupt_rows(lambda rows: rows.append(next(row[:] for row in rows if row[0] == 'refund')))
        with self.assertRaises(ValueError):
            validate(self.evidence)

    def test_nonzero_invariant_is_rejected(self):
        path = self.evidence / 'invariants-after-restart.tsv'
        path.write_text(path.read_text(encoding='utf-8-sig').replace('\t0', '\t1', 1), encoding='utf-8')
        with self.assertRaises(ValueError):
            validate(self.evidence)

    def test_failed_cleanup_is_rejected(self):
        self.mutate('delivery-result.json', lambda d: d.update(cleanupExitCode=1))
        with self.assertRaises(ValueError):
            validate(self.evidence)


if __name__ == '__main__':
    unittest.main()
