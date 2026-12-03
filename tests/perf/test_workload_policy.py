"""Acceptance-policy regression tests using complete synthetic JTLs, never business services."""
import contextlib
import csv
import datetime
import hashlib
import importlib.util
import io
import json
import tempfile
import unittest
from collections import Counter
from pathlib import Path
from types import SimpleNamespace

import workload


class PerformancePolicyTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="stayora-perf-policy-")
        self.root = Path(self.temporary.name)

    def tearDown(self):
        self.temporary.cleanup()

    def report(self, elapsed=1500, profile="acceptance", qps=150, code="201", smoke=False, scenario="P01", arrival_qps=None):
        path = self.root / "load.jtl"
        with path.open("w", newline="", encoding="utf-8") as handle:
            writer = csv.DictWriter(handle, fieldnames=["timeStamp", "elapsed", "label", "responseCode", "success"])
            writer.writeheader()
            for i in range(qps * 180):
                writer.writerow(dict(timeStamp=1000000 + int(i * 1000 // (arrival_qps or qps)), elapsed=elapsed,
                                     label="Stayora measurement", responseCode=code, success="true"))
        args = SimpleNamespace(jtl=str(path), output=str(self.root / "summary.json"), label="Stayora measurement",
                               seconds=180, total=qps * 180, qps=qps, scenario=scenario, smoke=smoke, profile=profile)
        with contextlib.redirect_stdout(io.StringIO()):
            workload.report(args)
        return json.loads(Path(args.output).read_text(encoding="utf-8"))

    def test_inclusive_1500ms_boundary_and_full_27000_requests(self):
        result = self.report()
        self.assertTrue(result["passed"])
        self.assertTrue(result["formal_acceptance_eligible"])
        self.assertEqual(result["criteria_version"], "phase8-v3-p01-150qps-1500ms")
        self.assertEqual(result["total_requests"], 27000)
        self.assertEqual(result["actual_arrival_qps"], 150)
        self.assertEqual(result["latency_comparison"], "<=")

    def test_1501ms_fails(self):
        result = self.report(elapsed=1501)
        self.assertFalse(result["passed"])
        self.assertFalse(result["checks"]["successful_p99_at_most_1500ms"])

    def test_202_cannot_pass_even_when_fast(self):
        result = self.report(elapsed=20, code="202")
        self.assertFalse(result["passed"])
        self.assertFalse(result["functional_passed"])

    def test_low_arrival_rate_and_late_workload_still_fail(self):
        result = self.report(elapsed=50, arrival_qps=120)
        self.assertTrue(result["functional_passed"])
        self.assertTrue(result["checks"]["successful_p99_at_most_1500ms"])
        self.assertFalse(result["checks"]["arrival_rate"])
        self.assertFalse(result["checks"]["finished_on_schedule"])
        self.assertFalse(result["passed"])

    def test_exact_one_percent_arrival_boundary(self):
        result = self.report(elapsed=50, arrival_qps=148.5)
        self.assertTrue(result["checks"]["arrival_rate"])
        self.assertFalse(self.report(elapsed=50, arrival_qps=148.49)["checks"]["arrival_rate"])

    def test_200qps_cannot_be_reported_as_new_acceptance(self):
        with self.assertRaisesRegex(ValueError, "requires 150 QPS"):
            self.report(qps=200)

    def test_successful_stress_is_never_formal_acceptance(self):
        result = self.report(elapsed=10, qps=200, profile="stress")
        self.assertTrue(result["functional_passed"])
        self.assertTrue(result["performance_checks_passed"])
        self.assertFalse(result["passed"])
        self.assertFalse(result["formal_acceptance_eligible"])
        self.assertEqual(result["acceptance"], "stress_observation")

    def test_slow_stress_preserves_reference_failure_and_successful_workload(self):
        result = self.report(elapsed=2001, qps=200, profile="stress")
        self.assertTrue(result["functional_passed"])
        self.assertFalse(result["performance_checks_passed"])
        self.assertFalse(result["passed"])

    def test_diagnostic_still_functional_only_and_ineligible(self):
        result = self.report(elapsed=3000, qps=200, profile="diagnostic", smoke=True)
        self.assertTrue(result["passed"])
        self.assertFalse(result["formal_acceptance_eligible"])
        self.assertEqual(result["acceptance"], "diagnostic_observation")

    def test_p03_policy_unchanged(self):
        result = self.report(elapsed=4000, qps=500, code="200", scenario="P03")
        self.assertTrue(result["passed"])
        self.assertIsNone(result["latency_limit_ms"])
        self.assertEqual(result["criteria_version"], "phase8-v2-p03-steady-dates")

    def test_legacy_boundary_is_still_strict_200ms(self):
        self.assertTrue(self.report(elapsed=199, qps=200, profile="legacy")["passed"])
        result = self.report(elapsed=200, qps=200, profile="legacy")
        self.assertFalse(result["passed"])
        self.assertFalse(result["checks"]["successful_p99_below_200ms"])

    def test_tail_profile_respects_inclusive_new_limit(self):
        spec = importlib.util.spec_from_file_location("tail_profile", Path(__file__).with_name("tail-profile.py"))
        tail = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(tail)
        for elapsed, violations in ((1500, 0), (1501, 27000)):
            result = self.report(elapsed=elapsed)
            (self.root / "measurement-summary.json").write_text(json.dumps(result), encoding="utf-8")
            report = tail.describe(self.root)
            self.assertEqual(report["latency_limit_ms"], 1500)
            self.assertEqual(report["measurement_latency_violations"], violations)

    def test_selected_36000_workload_keys_and_capacity(self):
        tokens = self.root / "tokens.json"
        tokens.write_text(json.dumps(["offline-fixture-token"] * 120), encoding="utf-8")
        args = SimpleNamespace(tokens=str(tokens), date="2026-12-02", seed=42, scenario="P01",
                               run="policy-fixture", limit=36000, output=str(self.root / "requests.csv"))
        workload.workload(args)
        with Path(args.output).open(encoding="utf-8", newline="") as handle:
            rows = list(csv.reader(handle))
        self.assertEqual(len(rows), 36000)
        self.assertEqual(len({r[4] for r in rows}), 36000)
        occupied = Counter((r[0], r[1], r[2]) for r in rows)
        self.assertLessEqual(max(occupied.values()), 8)
        self.assertEqual(len({r[1] for r in rows}), 120)
        self.assertTrue(all((datetime.date.fromisoformat(r[3]) - datetime.date.fromisoformat(r[2])).days == 1 for r in rows))
        before = hashlib.sha256(Path(args.output).read_bytes()).digest()
        workload.workload(args)
        self.assertEqual(hashlib.sha256(Path(args.output).read_bytes()).digest(), before)


if __name__ == "__main__":
    unittest.main()
