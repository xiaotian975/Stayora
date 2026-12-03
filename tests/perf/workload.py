"""Deterministic perf fixture and JTL analysis; standard library only."""
import argparse
import csv
import datetime as dt
import json
import math
import random
from pathlib import Path


def seed(destination):
    statements = ["START TRANSACTION;"]
    # Run only in the fresh, isolated Compose project created by the runner.
    statements += ["UPDATE hotel_db.hotel SET enabled=FALSE;",
                   "UPDATE hotel_db.room_type SET enabled=FALSE;",
                   "UPDATE hotel_db.room SET enabled=FALSE;"]
    for h in range(1001, 1031):
        statements.append(f"INSERT INTO hotel_db.hotel(id,name,latitude,longitude,tags) VALUES({h},'Perf {h}',26.08,119.30,'perf');")
        for kind in range(1, 5):
            t = h * 10 + kind
            statements.append(f"INSERT INTO hotel_db.room_type(id,hotel_id,name,price_minor) VALUES({t},{h},'Type {kind}',39900);")
            for r in range(1, 11):
                statements.append(f"INSERT INTO hotel_db.room(id,hotel_id,room_type_id,room_number) VALUES({t*100+r},{h},{t},'{kind}-{r}');")
    for u in range(120):
        statements.append(f"INSERT INTO user_db.app_user(id,username,password_hash,role) SELECT {1001+u},'perf-{u}',password_hash,'USER' FROM user_db.app_user WHERE id=1;")
    statements += ["COMMIT;"]
    Path(destination).write_text("\n".join(statements), encoding="utf-8")


def workload(args):
    tokens = json.loads(Path(args.tokens).read_text(encoding="utf-8-sig"))
    if len(tokens) != 120 or any(not t for t in tokens):
        raise ValueError("Exactly 120 logged-in user tokens are required")
    today = dt.date.fromisoformat(args.date)
    types = [(h, h * 10 + k) for h in range(1001, 1031) for k in range(1, 5)]
    rng = random.Random(args.seed)
    rows = []
    if args.scenario == "P01":
        slots = [(h, t, day) for h, t in types for day in range(1, 51) for _ in range(8)]
        rng.shuffle(slots)
        for i, (h, t, day) in enumerate(slots):
            rows.append([h, t, (today + dt.timedelta(days=day)).isoformat(),
                         (today + dt.timedelta(days=day+1)).isoformat(), f"perf-{args.run}-{i}", tokens[i % 120]])
    else:
        # Exactly 90% / 10% in every block of ten, deterministic across cache modes.
        for block in range(12000):
            selected = [rng.choice(types[:12]) for _ in range(9)] + [rng.choice(types[12:])]
            rng.shuffle(selected)
            for h, t in selected:
                i = len(rows)
                rows.append([h, t, (today+dt.timedelta(days=1)).isoformat(),
                             (today+dt.timedelta(days=15)).isoformat(), f"read-{i}", tokens[i % 120]])
    if args.limit:
        rows = rows[:args.limit]
    with Path(args.output).open("w", newline="", encoding="utf-8") as handle:
        csv.writer(handle).writerows(rows)


def percentile(values, q):
    return sorted(values)[max(0, math.ceil(len(values)*q)-1)] if values else None


def report_policy(args):
    profile = getattr(args, "profile", "acceptance")
    if args.scenario == "P03":
        if profile not in ("acceptance", "legacy"):
            raise ValueError("Stress/diagnostic profiles are P01-only")
        return profile, "phase8-v2-p03-steady-dates", None
    if profile == "legacy":
        return profile, "phase8-v2-p03-steady-dates", 200
    expected_qps = 200 if profile in ("stress", "diagnostic") else (5 if args.smoke else 150)
    if args.qps != expected_qps:
        raise ValueError("P01 %s requires %d QPS; use the explicit stress or legacy profile for 200 QPS" % (profile, expected_qps))
    if profile == "stress" and args.smoke:
        raise ValueError("Stress and smoke cannot be combined")
    if profile == "diagnostic" and not args.smoke:
        raise ValueError("Diagnostic reports require functional-only smoke evaluation")
    suffix = "smoke" if args.smoke and profile == "acceptance" else profile
    version = ("phase8-v3-p01-150qps-1500ms" if suffix == "acceptance"
               else "phase8-v3-p01-%s" % suffix)
    return profile, version, 1500


def report(args):
    profile, criteria_version, latency_limit = report_policy(args)
    with Path(args.jtl).open(encoding="utf-8-sig", newline="") as handle:
        raw_rows = list(csv.DictReader(handle))
    rows = []
    invalid_rows = 0
    for row in raw_rows:
        try:
            if (int(row["timeStamp"]) < 0 or int(row["elapsed"]) < 0 or not row.get("responseCode")
                    or str(row.get("success")).lower() not in ("true", "false") or None in row):
                raise ValueError("Incomplete result row")
        except (ValueError, TypeError, KeyError):
            invalid_rows += 1
            continue
        rows.append(row)
    if getattr(args, "label", None):
        rows = [row for row in rows if row.get("label") == args.label]
    if not rows:
        raise ValueError("Empty JTL")
    start = min(int(r["timeStamp"]) for r in rows)
    # Phase labels select samples from the same continuously running JMeter JVM.
    warmup = 0
    duration = args.seconds
    begin, end = start + warmup*1000, start + (warmup+duration)*1000
    measured = [r for r in rows if begin <= int(r["timeStamp"]) < end]
    expected_code = "201" if args.scenario == "P01" else "200"
    good = [r for r in measured if r["success"].lower() == "true" and r["responseCode"] == expected_code]
    rejected = [r for r in measured if r["responseCode"] in ("409", "429")]
    errors = [r for r in measured if r["responseCode"] not in ("409", "429")
              and not (r["success"].lower() == "true" and r["responseCode"] == expected_code)]
    elapsed = [int(r["elapsed"]) for r in good]
    total_good = sum(r["success"].lower() == "true" and r["responseCode"] == expected_code for r in rows)
    total_rejected = sum(r["responseCode"] in ("409", "429") for r in rows)
    completion_count = sum(begin <= int(r["timeStamp"])+int(r["elapsed"]) < end for r in rows)
    qps = len(measured)/duration
    total_expected = args.total
    checks = {
        "valid_result_rows": invalid_rows == 0,
        "complete_workload": len(rows) == total_expected and invalid_rows == 0,
        "arrival_rate": (abs(len(measured) - args.qps * duration) <= args.qps * duration * .01
                         if args.scenario == "P01" and profile != "legacy" else abs(qps / args.qps - 1) <= .01),
        "all_sampled_requests_successful": len(good) == len(measured) and bool(measured),
        "all_requests_successful": all(r["success"].lower() == "true" and r["responseCode"] == expected_code for r in rows),
        "finished_on_schedule": max(int(r["timeStamp"]) for r in rows) < end + 1000,
    }
    if args.scenario == "P01":
        if profile == "legacy":
            checks["successful_p99_below_200ms"] = bool(elapsed) and percentile(elapsed, .99) < 200
        else:
            checks["successful_p99_at_most_1500ms"] = bool(elapsed) and percentile(elapsed, .99) <= latency_limit
    functional_passed = checks["complete_workload"] and checks["all_requests_successful"]
    performance_passed = all(checks.values())
    result = dict(scenario=args.scenario, smoke=args.smoke,
                  acceptance=("stress_observation" if profile == "stress" else
                              "diagnostic_observation" if profile == "diagnostic" else
                              "smoke_functional" if args.smoke else "formal_performance"),
                  functional_passed=functional_passed, performance_checks_passed=performance_passed,
                  target_qps=args.qps,
                  actual_arrival_qps=qps, completion_qps=completion_count/duration,
                  total_requests=len(rows), invalid_result_rows=invalid_rows,
                  total_successful_requests=total_good, total_business_rejections=total_rejected,
                  total_technical_errors=len(rows)-total_good-total_rejected,
                  sampled_requests=len(measured), success=len(good),
                  business_rejections=len(rejected), technical_errors=len(errors),
                  p50=percentile(elapsed,.5), p95=percentile(elapsed,.95), p99=percentile(elapsed,.99),
                  checks=checks, passed=(False if profile == "stress" else
                                         functional_passed if args.smoke else performance_passed))
    if profile != "legacy":
        result.update(criteria_version=criteria_version, test_profile=profile,
                      formal_acceptance_eligible=not args.smoke and profile == "acceptance",
                      latency_limit_ms=latency_limit,
                      latency_comparison="<=" if latency_limit is not None else None)
    Path(args.output).write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(json.dumps(result))
    # Persist measurements even on failure. The orchestrator evaluates all checks.


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("seed")
    p.add_argument("output")
    p = sub.add_parser("workload")
    p.add_argument("--scenario", choices=["P01", "P03"], required=True)
    p.add_argument("--tokens", required=True)
    p.add_argument("--date", required=True)
    p.add_argument("--run", required=True)
    p.add_argument("--seed", type=int, default=42)
    p.add_argument("--limit", type=int, default=0)
    p.add_argument("--output", required=True)
    p = sub.add_parser("report")
    p.add_argument("--jtl", required=True)
    p.add_argument("--output", required=True)
    p.add_argument("--scenario", choices=["P01", "P03"], required=True)
    p.add_argument("--qps", type=int, required=True)
    p.add_argument("--label")
    p.add_argument("--smoke", action="store_true")
    p.add_argument("--profile", choices=["acceptance", "stress", "diagnostic", "legacy"], default="acceptance",
                   help="P01 acceptance is 150 QPS/P99<=1500 ms; stress is 200 QPS and never formal acceptance; legacy reproduces old reports")
    p.add_argument("--seconds", type=int, default=180)
    p.add_argument("--total", type=int, default=100)
    args = parser.parse_args()
    if args.command == "seed":
        seed(args.output)
    elif args.command == "workload":
        workload(args)
    else:
        report(args)


if __name__ == "__main__":
    main()
