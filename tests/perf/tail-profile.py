"""Describe latency bursts and sampled resource usage; does not alter acceptance criteria."""
import argparse
import csv
import json
import math
from collections import defaultdict
from pathlib import Path


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def read_jsonl(path):
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8-sig").splitlines() if line.strip()]


def metric(row, name, statistic="VALUE"):
    data = row.get(name)
    if isinstance(data, dict):
        return next((item["value"] for item in data.get("measurements", [])
                     if item["statistic"] == statistic), None)


def peak(values):
    return max((value for value in values if value is not None), default=None)


def describe(directory):
    measurement = read_json(directory / "measurement-summary.json")
    limit = (measurement.get("latency_limit_ms") or 200) if measurement.get("scenario") == "P01" else None
    comparison = measurement.get("latency_comparison", "<") if limit is not None else None
    violates = ((lambda value: value > limit) if comparison == "<=" else
                (lambda value: value >= limit)) if limit is not None else (lambda value: False)
    with (directory / "load.jtl").open(encoding="utf-8-sig", newline="") as handle:
        formal = [row for row in csv.DictReader(handle) if row["label"] == "Stayora measurement"]
    if not formal:
        raise ValueError("No measurement requests")
    start = min(int(row["timeStamp"]) for row in formal)
    buckets = defaultdict(list)
    for row in formal:
        buckets[(int(row["timeStamp"]) - start) // 1000].append(int(row["elapsed"]))
    bursts = []
    for second, values in buckets.items():
        ordered = sorted(values)
        bursts.append(dict(second=second, requests=len(values), at_least_200ms=sum(v >= 200 for v in values),
                           latency_violations=sum(violates(v) for v in values),
                           p99_ms=ordered[math.ceil(len(values) * .99) - 1], max_ms=max(values)))
    snapshots = read_jsonl(directory / "metrics.jsonl")
    stats = read_jsonl(directory / "docker-stats.jsonl")
    percentages = [float(container["MemPerc"].rstrip("%")) for row in stats
                   for container in row["containers"] if container["Name"].endswith("-reserve-service-1")]
    sql = read_json(directory / "sql-profile.json")["statements"] if (directory / "sql-profile.json").exists() else []
    total_sql = sum(row["total_ms"] for row in sql)
    commit_sql = [row for row in sql if row["sql"] == "COMMIT"]
    gc_max = peak(metric(row, "jvm.gc.pause", "MAX") for row in snapshots)
    return dict(
        scope="Descriptive samples, not request-level attribution; resource and SQL samples include warmup and background work",
        measurement_population="All measurement-labelled rows, including late arrivals; original acceptance is preserved in measurement",
        measurement=measurement,
        latency_limit_ms=limit,
        latency_comparison=comparison,
        measurement_latency_violations=sum(violates(int(row["elapsed"])) for row in formal) if limit is not None else None,
        formal_requests_at_least_200ms=sum(int(row["elapsed"]) >= 200 for row in formal),
        worst_seconds=sorted(bursts, key=lambda row: row["latency_violations"], reverse=True)[:12],
        reserve_memory=dict(samples=len(percentages), peak_percent=peak(percentages),
                            samples_at_least_95_percent=sum(value >= 95 for value in percentages)),
        connections=dict(peak_pending=peak(metric(row, "hikaricp.connections.pending") for row in snapshots),
                         peak_active=peak(metric(row, "hikaricp.connections.active") for row in snapshots)),
        max_observed_gc_pause_ms=None if gc_max is None else round(gc_max * 1000, 3),
        sql_commits=dict(executions=sum(row["executions"] for row in commit_sql),
                         fraction_of_cumulative_statement_time=None if not total_sql else
                         sum(row["total_ms"] for row in commit_sql) / total_sql),
        container_memory_samples=len(read_jsonl(directory / "container-memory.jsonl")),
    )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    report = describe(args.directory)
    args.output.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print("Tail profile saved: " + str(args.output))


if __name__ == "__main__":
    main()
