"""Exercise rejection gates on original historical evidence; never runs Docker."""
import copy
import json
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path

from archive_delivery import INVARIANTS, load, read
from fault_cases import FaultCases
from finalize_acceptance import ROOT, business_resume_changes, verify_business, verify_faults, verify_p01, verify_p03, verify_p04, verify_resume_business, verify_recovery


class AcceptanceGateTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.folder = Path(self.temp.name)
        self.p03 = ROOT / 'evidence/phase8/perf-P03-20261118-210412-282'

    def write(self, name, value):
        path = self.folder / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(value), encoding='utf-8')

    def p03_fixture(self, mutate=None):
        rows = [json.loads(line) for line in read(self.p03 / 'results.jsonl').splitlines() if line.strip()]
        if mutate:
            mutate(rows)
        (self.folder / 'results.jsonl').write_text('\n'.join(json.dumps(r) for r in rows), encoding='utf-8')
        for row in rows:
            name = '%s-%s/cache.json' % (row['cache'], row['round'])
            if (self.p03 / name).exists():
                self.write(name, load(self.p03 / name))
        return rows

    def test_historical_steady_p03_remains_accepted_with_warmup_reported_separately(self):
        self.p03_fixture()
        result = verify_p03(self.folder)
        self.assertTrue(result['passed'])
        self.assertEqual(sum(r['warmupTechnicalErrors'] for r in result['rounds']), 56)

    def test_missing_p03_round_is_not_accepted(self):
        self.p03_fixture(lambda rows: rows.pop())
        with self.assertRaises(ValueError):
            verify_p03(self.folder)

    def test_duplicate_p03_round_is_not_accepted(self):
        self.p03_fixture(lambda rows: rows.__setitem__(0, copy.deepcopy(rows[1])))
        with self.assertRaises(ValueError):
            verify_p03(self.folder)

    def test_smoke_is_not_formal_acceptance(self):
        self.p03_fixture(lambda rows: rows[0].update(smoke=True))
        with self.assertRaises(ValueError):
            verify_p03(self.folder)

    def test_wrong_qps_is_rejected_even_if_passed_flag_true(self):
        self.p03_fixture(lambda rows: rows[0]['measurement'].update(actual_arrival_qps=494.9))
        with self.assertRaises(ValueError):
            verify_p03(self.folder)

    def test_technical_errors_are_rejected_even_if_passed_flag_true(self):
        self.p03_fixture(lambda rows: rows[0]['measurement'].update(total_technical_errors=1))
        with self.assertRaises(ValueError):
            verify_p03(self.folder)

    def test_insufficient_cache_hits_are_rejected(self):
        self.p03_fixture()
        self.write('on-2/cache.json', {'hitRatio': .899})
        with self.assertRaises(ValueError):
            verify_p03(self.folder)

    def test_original_business_evidence_has_required_p02_and_f17_labels(self):
        result = verify_business(ROOT / 'evidence/phase8/20261202-220232-661')
        self.assertTrue(result['p02'] and result['f17'])
        self.assertIn('picks another room',result['f17Evidence']['label'])
        self.assertIn('phase3',result['f17Evidence']['path'])

    def p01_fixture(self,mutate=None):
        source=ROOT/'evidence/phase8/perf-P01-20261203-121255-722'
        rows=[json.loads(line) for line in read(source/'results.jsonl').splitlines() if line.strip()]
        if mutate:mutate(rows)
        self.write('acceptance-summary.json',load(source/'acceptance-summary.json'))
        (self.folder/'results.jsonl').write_text('\n'.join(json.dumps(r) for r in rows),encoding='utf-8')
    def test_p01_needs_all_formal_rounds(self):
        self.p01_fixture();self.assertTrue(verify_p01(self.folder)['passed'])
        self.p01_fixture(lambda rows:rows.pop())
        with self.assertRaises(ValueError):verify_p01(self.folder)
    def test_p01_rejects_diagnostic_and_lowered_latency_criteria(self):
        for mutate in (lambda rows:rows[0].update(smoke=True),lambda rows:rows[0]['measurement'].update(p99=1501)):
            self.p01_fixture(mutate)
            with self.assertRaises(ValueError):verify_p01(self.folder)

    def test_missing_business_stage_is_rejected(self):
        row = {'stage': 'Phase3', 'passed': 93, 'evidence': str(ROOT / 'evidence/phase3/20261202-220233-251')}
        (self.folder / 'functional-results.jsonl').write_text(json.dumps(row), encoding='utf-8')
        with self.assertRaises(ValueError):
            verify_business(self.folder)

    def test_original_p04_count_matches_its_raw_log(self):
        self.assertEqual(verify_p04(ROOT / 'evidence/phase8/p04-20261118-224207-883')['checks'], 74)

    def fault_fixture(self):
        self.write('summary.json', {'passed': True, 'cleanupExitCode': 0})
        rows = {f'F{i:02}': {'status': 'passed', 'checks': [{'label': 'fixture'}]} for i in range(1, 20)}
        self.write('fault-results.json', rows)
        (self.folder / 'invariants.tsv').write_text('\n'.join(name + '\t0' for name in sorted(INVARIANTS)), encoding='utf-8')
        return rows

    def test_pending_timing_never_becomes_a_pass(self):
        rows = self.fault_fixture()
        rows['F13']['status'] = 'not_run'
        self.write('fault-results.json', rows)
        with self.assertRaises(ValueError):
            verify_faults(self.folder)

    def test_passed_flag_without_any_assertion_is_rejected(self):
        rows = self.fault_fixture()
        rows['F18']['checks'] = []
        self.write('fault-results.json', rows)
        with self.assertRaises(ValueError):
            verify_faults(self.folder)

    def test_failed_cleanup_prevents_acceptance(self):
        self.fault_fixture()
        self.write('summary.json', {'passed': True, 'cleanupExitCode': 1})
        with self.assertRaises(ValueError):
            verify_faults(self.folder)

    def test_nonzero_final_invariant_prevents_acceptance(self):
        self.fault_fixture()
        path = self.folder / 'invariants.tsv'
        path.write_text(path.read_text().replace('\t0', '\t1', 1), encoding='utf-8')
        with self.assertRaises(ValueError):
            verify_faults(self.folder)

    def test_every_missing_timing_entry_has_an_executable_case(self):
        self.assertEqual({f'f{i:02}' for i in range(1, 20)},
                         {name for name in vars(FaultCases) if len(name) == 3 and name.startswith('f') and name[1:].isdigit()})

    def test_acceptance_harness_only_change_can_reuse_business(self):
        before = {'files': [{'path': 'tests/acceptance/fault_suite.py', 'sha256': 'old'}]}
        after = {'files': [{'path': 'tests/acceptance/fault_suite.py', 'sha256': 'fixed'}]}
        self.assertEqual(business_resume_changes(before, after), ['tests/acceptance/fault_suite.py'])

    def test_application_source_change_cannot_reuse_business(self):
        name = 'reserve-service/src/main/java/com/stayora/reserve/booking/BookingService.java'
        with self.assertRaises(ValueError):
            business_resume_changes({'files': [{'path': name, 'sha256': 'old'}]}, {'files': [{'path': name, 'sha256': 'new'}]})

    def test_external_fault_agent_change_can_reuse_unmodified_business(self):
        for name in ('tests/faults/FaultAgent.java', 'tests/faults/agent-fixture/FaultAgentCheck.java',
                     'tests/faults/agent-fixture/org/apache/rocketmq/client/impl/MQClientAPIImpl.java'):
            with self.subTest(name=name):
                self.assertEqual(business_resume_changes({'files': [{'path': name, 'sha256': 'old'}]},
                                                        {'files': [{'path': name, 'sha256': 'new'}]}), [name])

    def test_other_fault_assets_cannot_bypass_business_source_guard(self):
        for name in ('tests/faults/FaultPeer.java', 'tests/faults/agent-fixture-untrusted.java'):
            with self.subTest(name=name), self.assertRaises(ValueError):
                business_resume_changes({'files': [{'path': name, 'sha256': 'old'}]},
                                        {'files': [{'path': name, 'sha256': 'new'}]})

    def test_business_test_change_cannot_reuse_business(self):
        name = 'scripts/check-phase2-booking.ps1'
        with self.assertRaises(ValueError):
            business_resume_changes({'files': [{'path': name, 'sha256': 'old'}]}, {'files': [{'path': name, 'sha256': 'new'}]})

    def test_actual_passed_business_can_be_linked_after_harness_fix(self):
        folder = ROOT / 'evidence/phase8/closeout-20261203-200141-332'
        source = load(folder / 'source-identity.json')
        compiled = load(folder / 'business-P02-application-artifacts.json')
        result = verify_resume_business(folder, source, compiled)
        self.assertEqual([result['suites'][name]['passed'] for name in ('Phase3', 'Phase7')], [93, 178])

    def test_changed_application_content_is_rejected_on_resume(self):
        folder = ROOT / 'evidence/phase8/closeout-20261203-200141-332'
        source = load(folder / 'source-identity.json')
        compiled = load(folder / 'business-P02-application-artifacts.json')
        compiled['artifacts'][0]['content_sha256'] = 'changed'
        with self.assertRaises(ValueError):
            verify_resume_business(folder, source, compiled)

    def test_zip_timestamp_only_hash_change_does_not_invalidate_business(self):
        folder = ROOT / 'evidence/phase8/closeout-20261203-200141-332'
        source = load(folder / 'source-identity.json')
        compiled = load(folder / 'business-P02-application-artifacts.json')
        for artifact in compiled['artifacts']:
            artifact['sha256'] = 'different-zip-timestamp'
        self.assertTrue(verify_resume_business(folder, source, compiled)['passed'])

    def recovery_fixture(self):
        folder=self.folder/'evidence/phase8/faults-recovery-20261204-000000-000'
        folder.mkdir(parents=True)
        artifact={'verified':True,'artifacts':[{'service':'reserve-service','sha256':'jar','content_sha256':'app','common_content_sha256':'common'}]}
        source={'files':[]}
        rows={name:{'status':'passed','checks':[{'label':'real queue proof'}]} for name in ('REQUESTS','ROOMS','CLOSE','CHANNEL','FUNDS','RESULTS','EFFECTS','ARCHIVE','MARKETING')}
        for name,value in {'summary.json':{'passed':True,'cleanupExitCode':0},'recovery-results.json':rows,
                           'application-artifacts.json':artifact,'source-identity.json':source,'deployed-jar-sha256.json':{'reserve-service':'jar'}}.items():
            (folder/name).write_text(json.dumps(value),encoding='utf-8')
        return folder,artifact,source

    def test_recovery_requires_every_queue_and_matching_actual_jars(self):
        folder,artifact,source=self.recovery_fixture()
        with patch('finalize_acceptance.ROOT',self.folder):
            self.assertTrue(verify_recovery(folder,artifact,source)['passed'])
            (folder/'deployed-jar-sha256.json').write_text(json.dumps({'reserve-service':'different'}))
            with self.assertRaises(ValueError):verify_recovery(folder,artifact,source)

    def test_recovery_cannot_inherit_a_different_application_or_missing_queue(self):
        folder,artifact,source=self.recovery_fixture()
        with patch('finalize_acceptance.ROOT',self.folder):
            changed=copy.deepcopy(artifact);changed['artifacts'][0]['content_sha256']='new-business'
            with self.assertRaises(ValueError):verify_recovery(folder,changed,source)
            rows=load(folder/'recovery-results.json');rows['FUNDS']['status']='not_run'
            (folder/'recovery-results.json').write_text(json.dumps(rows))
            with self.assertRaises(ValueError):verify_recovery(folder,artifact,source)


if __name__ == '__main__':
    unittest.main()
