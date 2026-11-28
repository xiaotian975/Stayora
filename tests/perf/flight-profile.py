"""Aggregate whitelisted JFR events in the JMeter load window, without credentials or SQL values."""
import argparse
import collections
import csv
import json
import re
from pathlib import Path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('events')
    parser.add_argument('--output', required=True)
    args = parser.parse_args()
    counts = collections.Counter()
    cpu = collections.Counter()
    native = collections.Counter()
    blocking = collections.defaultdict(lambda: [0, 0])
    exceptions = []
    for row in csv.reader(Path(args.events).open(encoding='utf-8-sig'), delimiter='\t', quoting=csv.QUOTE_NONE):
        if len(row) != 6:
            raise ValueError('Expected six fields from the Java JFR reader')
        event, nanos, thread, port, throws, stack = row
        role = 'reserve-http' if thread.startswith('http-nio-18083-exec-') else re.sub(r'\d+$', '#', thread)
        counts[event] += 1
        if event == 'jdk.ExecutionSample':
            cpu[(role, stack)] += 1
        elif event == 'jdk.NativeMethodSample':
            native[(role, stack)] += 1
        elif event == 'jdk.ExceptionStatistics':
            if int(throws) >= 0:
                exceptions.append(int(throws))
        else:
            group = (event, port, role, stack)
            blocking[group][0] += 1
            blocking[group][1] += int(nanos)
    if not counts:
        raise ValueError('No JFR events overlapped the JMeter load window')
    result = dict(scope='Diagnostic JMeter load window; CPU samples are not elapsed time; blocking durations sum across threads',
                  formalPerformanceAccepted=False, eventCounts=dict(counts),
                  exceptionCountDelta=max(exceptions)-min(exceptions) if len(exceptions) > 1 else None,
                  cpuStacks=[dict(thread=key[0], stack=key[1], samples=value) for key, value in cpu.most_common(40)],
                  nativeStacks=[dict(thread=key[0], stack=key[1], samples=value) for key, value in native.most_common(40)],
                  blockingStacks=[dict(event=key[0], port=key[1], thread=key[2], stack=key[3], count=value[0], cumulativeMs=value[1]/1e6)
                                  for key, value in sorted(blocking.items(), key=lambda item: item[1][1], reverse=True)[:40]])
    Path(args.output).write_text(json.dumps(result, indent=2), encoding='utf-8')
    print('JFR diagnostic summary saved: ' + args.output)


if __name__ == '__main__':
    main()
