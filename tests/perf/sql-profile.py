"""Compare cumulative MySQL digest snapshots; timer units are picoseconds."""
import argparse
import csv
import json
from pathlib import Path


def snapshot(path):
    result = {}
    with Path(path).open(encoding="utf-8-sig", newline="") as handle:
        for row in csv.reader(handle, delimiter="\t", quoting=csv.QUOTE_NONE):
            if not row:
                continue
            if len(row) != 10:
                raise ValueError("Expected ten columns in MySQL digest snapshot")
            result[(row[0], row[1])] = (row[2], [int(value) for value in row[3:]])
    return result


def compare(before, after):
    statements = []
    for key, (sql, values) in after.items():
        old = before.get(key, ("", [0] * 7))[1]
        delta = [current - previous for current, previous in zip(values, old)]
        if any(value < 0 for value in delta):
            raise ValueError("MySQL digest counters reset or changed identity during collection")
        count, timer, lock, examined, sent, disk, no_index = delta
        if count:
            statements.append(dict(schema=key[0], digest=key[1], sql=sql, executions=count,
                                   total_ms=timer / 1e9, avg_ms=timer / count / 1e9,
                                   lock_ms=lock / 1e9, rows_examined=examined,
                                   rows_examined_per_execution=examined / count, rows_sent=sent,
                                   disk_temp_tables=disk, no_index_executions=no_index))
    return dict(window="whole warmup and measurement load, including background work",
                units="ms, converted from performance_schema picoseconds",
                statements=sorted(statements, key=lambda item: item["total_ms"], reverse=True))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--before", required=True)
    parser.add_argument("--after", required=True)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    result = compare(snapshot(args.before), snapshot(args.after))
    Path(args.output).write_text(json.dumps(result, indent=2), encoding="utf-8")
    print("SQL profile: %d digest deltas saved to %s" % (len(result["statements"]), args.output))


if __name__ == "__main__":
    main()
