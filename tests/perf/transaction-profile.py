"""Validate and summarize diagnostic-only aggregate connection/transaction timings."""
import argparse
import csv
import json
import math
from pathlib import Path

BOUNDS = [.5, 1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, None]
TARGETS = {'com.stayora.common.messaging.Outbox', 'com.stayora.reserve.booking.BookingService',
           'com.zaxxer.hikari.HikariDataSource', 'com.zaxxer.hikari.pool.ProxyConnection',
           'org.springframework.transaction.interceptor.TransactionInterceptor'}

def read(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))

def percentile_bound(histogram, quantile):
    if not sum(histogram):
        return None
    target = math.ceil(sum(histogram)*quantile)
    cumulative = 0
    for count, bound in zip(histogram, BOUNDS):
        cumulative += count
        if cumulative >= target:
            return bound
    return None

def delta(before, after):
    result = {}
    for key, current in after['metrics'].items():
        previous = before['metrics'].get(key, {})
        fields = {name: current[name] - previous.get(name,0) for name in ('count','totalNanos','failed')}
        histogram = [a-b for a,b in zip(current['histogram'], previous.get('histogram',[0]*len(BOUNDS)))]
        if any(value<0 for value in fields.values()) or any(value<0 for value in histogram):
            raise ValueError('Probe counters reset: '+key)
        if not fields['count']:
            continue
        result[key] = dict(count=fields['count'], totalMs=fields['totalNanos']/1e6,
                           meanMs=fields['totalNanos']/fields['count']/1e6, failed=fields['failed'],
                           p50UpperBoundMs=percentile_bound(histogram,.5),
                           p95UpperBoundMs=percentile_bound(histogram,.95),
                           p99UpperBoundMs=percentile_bound(histogram,.99), histogram=histogram,
                           histogramCount=sum(histogram),
                           cumulativeMaxObservedMs=current['maxNanos']/1e6)
    return result

def waits(path):
    with path.open(encoding='utf-8-sig',newline='') as handle:
        return {r[0]:[int(v) for v in r[1:]] for r in csv.reader(handle,delimiter='\t') if r}

def summarize(root):
    folder=root/'off-1'
    samples=[json.loads(line) for line in (root/'transaction-profile/probe.jsonl').read_text(encoding='utf-8-sig').splitlines() if line.strip()]
    if not samples or not samples[-1]['final'] or any(row['errors'] for row in samples):
        raise ValueError('Probe did not finish cleanly')
    if set(samples[-1]['transformed']) != TARGETS:
        raise ValueError('Some probe target classes were not instrumented')
    before=read(folder/'transaction-before-load.json'); after=read(folder/'transaction-after-load.json')
    result=delta(before,after)
    with (folder/'load.jtl').open(encoding='utf-8-sig',newline='') as handle:
        rows=list(csv.DictReader(handle))
    count=len(rows)
    for stage in ('booking.prepare','booking.holdAndPlace'):
        for op in ('scope','acquire','usage','commit'):
            item=result.get(op+':'+stage)
            if not item or item['count']<count:
                raise ValueError('Insufficient complete booking probe coverage: '+op+':'+stage)
    phases={}
    for label in ('Stayora warmup','Stayora measurement'):
        phase_rows=[r for r in rows if r['label']==label]
        start=min(int(r['timeStamp']) for r in phase_rows)
        end=max(int(r['timeStamp'])+int(r['elapsed']) for r in phase_rows)
        older=[s for s in samples if s['timestampMs']<=start]
        newer=[s for s in samples if s['timestampMs']>=end]
        if older and newer:
            a=older[-1]; b=newer[0]
            phases[label]=dict(requestStartMs=start,requestEndMs=end,snapshotStartMs=a['timestampMs'],
                               snapshotEndMs=b['timestampMs'],metrics=delta(a,b))
    old=waits(folder/'commit-waits-before-load.tsv'); new=waits(folder/'commit-waits-after-load.tsv')
    sql=[]
    for event,values in new.items():
        prior=old.get(event,[0,0,0]); count=values[0]-prior[0]; total=values[1]-prior[1]
        if count<0 or total<0: raise ValueError('SQL wait counters reset')
        if count:
            sql.append(dict(event=event,count=count,totalMs=total/1e9,meanMs=total/count/1e9,
                            cumulativeMaxObservedMs=values[2]/1e9))
    return dict(valid=True, formalPerformanceAccepted=False,
                scope='Instrumented reserve JVM only; profiler overhead changes this diagnostic. Whole-load markers '
                      'enclose warmup, sampling, driver startup and up to one sampling interval afterward. Phase snapshots '
                      'bracket requests at two-second resolution and include concurrent background work. Live counters '
                      'are non-atomic; scope/usage/commit overlap and must not be added. Shutdown final means the recorder '
                      'finished, and can overlap application shutdown hooks. Histogram percentiles are bucket bounds; '
                      'max fields are cumulative maxima, not window maxima. SQL wait totals overlap across threads.',
                samples=len(samples),instrumentedClasses=samples[-1]['transformed'],
                markerStartMs=before['timestampMs'],markerEndMs=after['timestampMs'],
                markerWindowSeconds=(after['timestampMs']-before['timestampMs'])/1000,
                openLeasesAtMarkerStart=before['openLeases'],openLeasesAtMarkerEnd=after['openLeases'],
                wholeLoad=result,approximatePhases=phases,
                sqlWaits=sorted(sql,key=lambda r:r['totalMs'],reverse=True))

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('directory',type=Path)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args()
    result=summarize(args.directory)
    args.output.write_text(json.dumps(result,indent=2),encoding='utf-8')
    print('PASS complete transaction probe coverage and SQL waits: '+str(args.output))

if __name__=='__main__':
    main()
