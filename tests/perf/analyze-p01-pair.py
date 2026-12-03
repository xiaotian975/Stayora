"""Read two completed P01 runs offline; never change workload or acceptance results."""
import argparse
import csv
import json
import math
import re
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def read_jsonl(path):
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8-sig").splitlines() if line.strip()]


def distribution(values):
    values = sorted(values)
    if not values:
        return None
    return dict(count=len(values), mean=sum(values) / len(values), min=values[0], max=values[-1],
                **{"p%d" % p: values[math.ceil(len(values) * p / 100) - 1] for p in (50, 95, 99)})


def metric(row, name, statistic="VALUE"):
    item = row.get(name)
    if not isinstance(item, dict):
        return None
    return next((r["value"] for r in item.get("measurements", []) if r["statistic"] == statistic), None)


def sections(lines):
    result = {}
    key = None
    for line in lines:
        if line.startswith("FILE "):
            key = line[5:]
            result[key] = []
        elif key:
            result[key].append(line)
    return result


def counters(lines):
    return {p[0]: int(p[1]) for line in lines if len(p := line.split()) == 2}


def memory_samples(folder):
    result = defaultdict(list)
    for row in read_jsonl(folder / "container-memory.jsonl"):
        if "data" not in row:
            continue
        data = sections(row["data"])
        prefix = "/sys/fs/cgroup/"
        if prefix + "memory.current" not in data:
            continue
        current = dict(timestamp=row["timestamp"], stage=row["stage"])
        for key in ("memory.current", "memory.max", "memory.peak", "memory.swap.current"):
            values = data.get(prefix + key)
            current[key] = int(values[0]) if values and values[0] != "max" else None
        for key in ("memory.events", "memory.stat", "cpu.stat"):
            current[key] = counters(data.get(prefix + key, []))
        for key in ("memory.pressure", "cpu.pressure", "io.pressure"):
            current[key] = {
                parts[0]: {k: float(v) for k, v in (p.split("=") for p in parts[1:])}
                for line in data.get(prefix + key, []) if (parts := line.split())
            }
        result[row["service"]].append(current)
    summaries = {}
    for service, rows in result.items():
        first, last = rows[0], rows[-1]
        summaries[service] = dict(
            samples=len(rows), first=first["timestamp"], last=last["timestamp"],
            peak_mib=max(r["memory.peak"] or 0 for r in rows) / 2**20,
            peak_swap_mib=max(r["memory.swap.current"] or 0 for r in rows) / 2**20,
            max_events_delta=last["memory.events"].get("max", 0) - first["memory.events"].get("max", 0),
            oom_events_delta=last["memory.events"].get("oom", 0) - first["memory.events"].get("oom", 0),
            direct_scan_pages_delta=last["memory.stat"].get("pgscan_direct", 0) - first["memory.stat"].get("pgscan_direct", 0),
            pressure_total_delta_ms={
                key: (last[key].get("some", {}).get("total", 0) - first[key].get("some", {}).get("total", 0)) / 1000
                for key in ("memory.pressure", "cpu.pressure", "io.pressure")},
        )
    return summaries


def file_io(folder):
    def snapshot(name):
        with (folder / name).open(encoding="utf-8-sig", newline="") as handle:
            return {r[0]: list(map(int, r[1:])) for r in csv.reader(handle, delimiter="\t") if r}
    before = snapshot("file-io-before-load.tsv")
    after = snapshot("file-io-after-load.tsv")
    result = []
    for name, current in after.items():
        values = [v - p for v, p in zip(current, before.get(name, [0] * len(current)))]
        if any(v < 0 for v in values):
            raise ValueError("File I/O counters reset: " + name)
        read_count, read_time, write_count, write_time, misc_count, misc_time, read_bytes, write_bytes = values
        total = (read_time + write_time + misc_time) / 1e9
        if total:
            result.append(dict(event=name, total_ms=total, read_ms=read_time / 1e9,
                               write_ms=write_time / 1e9, misc_ms=misc_time / 1e9,
                               reads=read_count, writes=write_count, misc=misc_count,
                               written_mib=write_bytes / 2**20))
    return sorted(result, key=lambda r: r["total_ms"], reverse=True)[:8]


def analyze(run, round_name="off-1"):
    folder = run / round_name
    environment = read_json(run / "environment.json")
    expected_measurement = environment["targetQps"] * environment["measureSeconds"]
    expected_total = environment["targetQps"] * (environment["warmSeconds"] + environment["measureSeconds"])
    with (folder / "load.jtl").open(encoding="utf-8-sig", newline="") as handle:
        rows = list(csv.DictReader(handle))
    key_counts = Counter(r["requestKey"] for r in rows)
    if len(rows) != expected_total or len(key_counts) != expected_total or set(key_counts.values()) != {1}:
        raise ValueError("Expected %d unique full-length requests: %s" % (expected_total, run))
    if any(r["success"] != "true" or r["responseCode"] != "201" for r in rows):
        raise ValueError("Non-success request in " + str(run))
    formal = [r for r in rows if r["label"] == "Stayora measurement"]
    if len(formal) != expected_measurement:
        raise ValueError("Expected %d measurement-labelled requests" % expected_measurement)
    invariants = [line.split("\t") for line in (folder / "invariants.tsv").read_text(encoding="utf-8-sig").splitlines() if line]
    if len(invariants) != 10 or any(row[-1] != "0" for row in invariants):
        raise ValueError("Raw SQL invariants failed")
    if int((folder / "linked-orders.txt").read_text(encoding="utf-8-sig")) != expected_total:
        raise ValueError("Raw order linkage count differs from workload")
    outcomes = [line.split("\t") for line in (folder / "request-outcomes.tsv").read_text(encoding="utf-8-sig").splitlines() if line]
    if len(outcomes) != expected_total or {row[1] for row in outcomes} != set(key_counts) or any(row[2] != "SUCCEEDED" for row in outcomes):
        raise ValueError("Request outcome identities/statuses differ from JTL")
    if len({row[3] for row in outcomes}) != expected_total:
        raise ValueError("Order numbers are not unique")
    baseline = min(int(r["timeStamp"]) for r in formal)
    official_end = baseline + environment["measureSeconds"] * 1000
    official = read_json(folder / "measurement-summary.json")
    latency_limit = official.get("latency_limit_ms") or 200
    formal_keys = {r["requestKey"] for r in formal}
    log = folder / "services.log"
    with log.open("rb") as handle:
        encoding = "utf-16" if handle.read(2) in (b"\xff\xfe", b"\xfe\xff") else "utf-8-sig"
    traces, timings, http = {}, {}, {}
    with log.open(encoding=encoding) as handle:
        for line in handle:
            if not line.startswith("reserve-service"):
                continue
            text = line.split("|", 1)[-1].strip().partition(" ")[2]
            if not text.startswith("{"):
                continue
            event = json.loads(text)
            message, trace = event.get("message", ""), event.get("requestId")
            if not trace:
                continue
            timing = re.search(r"booking_timing key=(\S+)", message)
            if timing:
                key = timing.group(1)
                if key in traces:
                    raise ValueError("Duplicate booking timing key")
                traces[key] = trace
                timings[key] = {k: int(v) for k, v in re.findall(r"(\w+)=(\d+)", message)}
            duration = re.search(r"http_request method=POST status=201 elapsedMs=(\d+)", message)
            if duration:
                http[trace] = dict(filterMs=int(duration.group(1)),
                                   endedMs=datetime.fromisoformat(event["@timestamp"].replace("Z", "+00:00")).timestamp() * 1000)
    boundaries, all_boundaries = [], []
    for row in formal:
        key = row["requestKey"]
        event = http.get(key) or http.get(traces.get(key))
        if event is None:
            continue
        start, elapsed = int(row["timeStamp"]), int(row["elapsed"])
        # Wall-clock estimates have millisecond precision and assume aligned host/container clocks.
        before = event["endedMs"] - event["filterMs"] - start
        after = start + elapsed - event["endedMs"]
        boundary = dict(clientMs=elapsed, beforeFilterMs=before, filterMs=event["filterMs"], afterFilterMs=after,
                        officialWindow=start < official_end)
        all_boundaries.append(boundary)
        if key in timings:
            boundaries.append(dict(boundary, **timings[key]))
    for row in all_boundaries:
        if abs(row["clientMs"] - row["beforeFilterMs"] - row["filterMs"] - row["afterFilterMs"]) > .001:
            raise ValueError("Boundary arithmetic mismatch")
    snapshots = read_jsonl(folder / "metrics.jsonl")
    names = ["hikaricp.connections.pending", "hikaricp.connections.active", "hikaricp.connections.acquire",
             "tomcat.threads.busy", "stayora.booking.redis.pool.enabled", "stayora.booking.redis.connections.active",
             "stayora.booking.redis.connections.idle", "stayora.booking.redis.connections.waiting"]
    metric_summary = {}
    for name in names:
        statistic = "MAX" if name.endswith("acquire") else "VALUE"
        values = [v for row in snapshots if (v := metric(row, name, statistic)) is not None]
        metric_summary[name] = dict(samples=len(values), min=min(values), max=max(values)) if values else None
    sql = read_json(folder / "sql-profile.json")["statements"]
    sql_total = sum(r["total_ms"] for r in sql)
    sql_commits = [r for r in sql if r["sql"] == "COMMIT"]
    official_boundaries = [row for row in all_boundaries if row["officialWindow"]]
    over_limit = [row for row in official_boundaries if (row["clientMs"] > latency_limit
                  if official.get("latency_comparison") == "<=" else row["clientMs"] >= latency_limit)]
    round_number = int(round_name.rsplit("-", 1)[1])
    windows = defaultdict(list)
    for row in formal:
        windows[(int(row["timeStamp"]) - baseline) // 30000].append(int(row["elapsed"]))
    result = dict(
        run=run.name, round=round_name, redis=read_json(run / "booking-redis-configuration.json"),
        official=official,
        result=next(row for row in read_jsonl(run / "results.jsonl") if row["round"] == round_number and row["cache"] == "off"),
        cleanup=read_json(folder / "cleanup-result.json"), outbox=read_json(folder / "outbox-drain.json"),
        request_count=len(rows), unique_request_count=len(key_counts), measurement_label_count=len(formal),
        all_measurement_client_ms=distribution([int(r["elapsed"]) for r in formal]),
        all_measurement_connect_ms=distribution([int(r["Connect"]) for r in formal]),
        all_measurement_after_first_byte_ms=distribution([int(r["elapsed"]) - int(r["Latency"]) for r in formal]),
        all_load_server_filter_ms=distribution([r["filterMs"] for r in http.values()]),
        slow_method_measurement_count=sum(k in formal_keys for k in timings),
        matched_slow_method_count=len(boundaries),
        all_request_trace_matches=len(all_boundaries),
        all_request_trace_complete=len(all_boundaries) == len(formal),
        raw_invariants_verified=True, raw_request_order_links_verified=True,
        measurement_start_span_seconds=(max(int(row["timeStamp"]) for row in formal)-baseline)/1000,
        official_window_trace_matches=len(official_boundaries),
        official_window_boundaries={key: distribution([r[key] for r in official_boundaries]) for key in
                                    ("clientMs", "beforeFilterMs", "filterMs", "afterFilterMs")},
        over_latency_limit_boundaries={key: distribution([r[key] for r in over_limit]) for key in
                                      ("clientMs", "beforeFilterMs", "filterMs", "afterFilterMs")},
        all_request_trace_boundaries={key: distribution([r[key] for r in all_boundaries]) for key in
                                      ("clientMs", "beforeFilterMs", "filterMs", "afterFilterMs")},
        matched_slow_method={key: distribution([r[key] for r in boundaries]) for key in
                             ("clientMs", "beforeFilterMs", "filterMs", "afterFilterMs", "prepareMs", "holdAndPlaceMs", "otherMs")},
        matched_client_at_least_1000ms={key: distribution([r[key] for r in boundaries if r["clientMs"] >= 1000])
                                      for key in ("clientMs", "beforeFilterMs", "filterMs", "afterFilterMs")},
        matched_attempts=dict(Counter(r["attempts"] for r in boundaries)),
        exploratory_30s_windows={str(k * 30): distribution(v) for k, v in sorted(windows.items())},
        metrics=metric_summary, memory=memory_samples(folder), file_io=file_io(folder),
        commit_sql=sql_commits, commit_statement_time_share=sum(r["total_ms"] for r in sql_commits) / sql_total,
        application_artifacts=read_json(run / "application-artifacts.json")["artifacts"],
    )
    return result


def main():
    parser = argparse.ArgumentParser(__doc__)
    parser.add_argument("fresh", type=Path)
    parser.add_argument("pooled", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    fresh, pooled = analyze(args.fresh), analyze(args.pooled)
    artifacts = lambda run: {r["service"]: r["sha256"] for r in run["application_artifacts"]}
    source = lambda path: {r["file"]: r["Hash"] for r in read_jsonl(path / "source-sha256.jsonl")}
    source_a, source_b = source(args.fresh), source(args.pooled)
    content_a = {r["service"]: r.get("content_sha256") for r in fresh["application_artifacts"]}
    content_b = {r["service"]: r.get("content_sha256") for r in pooled["application_artifacts"]}
    env_a, env_b = read_json(args.fresh / "environment.json"), read_json(args.pooled / "environment.json")
    result = dict(
        scope="Offline analysis of completed full-length runs. Original acceptance summaries are unchanged. "
              "Matched boundaries cover only requests whose booking method logged >=150 ms. "
              "Before-filter includes client/transport/dispatch; these data do not identify each component. "
              "Resource/SQL totals include warmup/background work; cumulative SQL time is not request wall time. "
              "Sequential runs have uncontrolled host activity, so a difference is not a causal pool regression.",
        same_application_jars=artifacts(fresh) == artifacts(pooled),
        same_application_content=(content_a == content_b) if all(content_a.values()) and all(content_b.values()) else None,
        source_snapshot_differences=[k for k in sorted(source_a.keys() | source_b.keys()) if source_a.get(k) != source_b.get(k)],
        environment_differences=[k for k in sorted(env_a.keys() | env_b.keys()) if env_a.get(k) != env_b.get(k)],
        provenance_limit="Older reports lack normalized JAR content hashes and a BookingRedis.java source snapshot; "
                         "equal listed source hashes cannot prove all executable content is identical.",
        runs=[fresh, pooled], formalPerformanceAccepted=False,
    )
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(json.dumps({"output": str(args.output), "same_application_jars": result["same_application_jars"],
                      "source_snapshot_differences": result["source_snapshot_differences"],
                      "runs": [{k: r[k] for k in ("run", "official", "matched_slow_method", "matched_client_at_least_1000ms", "metrics", "memory", "file_io")} for r in result["runs"]]}, indent=2))


if __name__ == "__main__":
    main()
