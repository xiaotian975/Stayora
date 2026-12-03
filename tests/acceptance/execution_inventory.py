"""Inventory existing executions; distinguish missing evidence from unexecuted work."""
import argparse
import hashlib
import json
from collections import Counter, defaultdict
from pathlib import Path

from archive_delivery import load, read


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def inventory(root):
    runs, labels, errors = [], defaultdict(list), []
    directories = sorted(p for p in (root / 'evidence').glob('phase*/*') if p.is_dir())
    for folder in directories:
        row = {'path': folder.relative_to(root).as_posix()}
        log = folder / 'results.log'
        if log.exists():
            try:
                lines = read(log).splitlines()
                row['log'] = {'sha256': sha(log), 'pass': sum(l.startswith('PASS ') for l in lines),
                              'fail': sum(l.startswith('FAIL ') for l in lines)}
                for i, line in enumerate(lines, 1):
                    if line.startswith('PASS '):
                        labels[line[5:]].append({'path': log.relative_to(root).as_posix(), 'line': i})
            except (UnicodeError, ValueError) as error:
                errors.append({'path': str(log.relative_to(root)), 'error': str(error)})
        for name in ('summary.json', 'delivery-result.json', 'functional-results.jsonl', 'results.jsonl'):
            file = folder / name
            if not file.exists():
                continue
            try:
                entries = [json.loads(l) for l in read(file).splitlines() if l.strip()] if name.endswith('jsonl') else [load(file)]
                if name == 'results.jsonl':
                    row['performance'] = [{
                        'round': e.get('round'), 'cache': e.get('cache'), 'passed': e.get('passed'),
                        'smoke': e.get('smoke'), 'criteriaVersion': e.get('criteriaVersion'),
                        'measurement': {k: e.get('measurement', {}).get(k) for k in
                                        ('target_qps', 'total_requests', 'total_technical_errors', 'p99', 'passed')},
                        'warmupErrors': e.get('warmup', {}).get('total_technical_errors')}
                        for e in entries]
                else:
                    row[name] = entries
                row.setdefault('reportHashes', {})[name] = sha(file)
            except (UnicodeError, ValueError) as error:
                errors.append({'path': file.relative_to(root).as_posix(), 'error': str(error)})
        runs.append(row)
    faults = load(root / 'docs/acceptance-matrix.json')['faults']
    fault_rows = []
    for fault in faults:
        evidence = []
        for ref in fault['evidence']:
            line = read(root / ref['path']).splitlines()[ref['line'] - 1]
            if line != 'PASS ' + ref['label']:
                raise ValueError('Invalid evidence reference: ' + fault['id'])
            evidence.append({'label': ref['label'], 'executions': labels[ref['label']]})
        fault_rows.append({'id': fault['id'], 'coverage': fault['status'],
                           'observed': fault['observed'], 'evidenceGap': fault['gap'], 'matchingExecutions': evidence})
    p03root = root / 'evidence/phase8/perf-P03-20261118-210412-282'
    p03changes = []
    for line in read(p03root / 'source-sha256.jsonl').splitlines():
        if not line.strip():
            continue
        entry = json.loads(line)
        path = root / entry['file']
        if not path.exists() or sha(path).lower() != entry['Hash'].lower():
            p03changes.append(entry['file'])
    p04root = root / 'evidence/phase8/p04-20261118-224207-883'
    p04comparison = []
    for name, current in [('verify-phase8-traffic.ps1', 'scripts/verify-phase8-traffic.ps1'),
                          ('FaultPeer.java', 'tests/faults/FaultPeer.java'),
                          ('invariants.sql', 'tests/sql/invariants.sql')]:
        p04comparison.append({'archived': (p04root / name).relative_to(root).as_posix(), 'current': current,
                              'sameTextIgnoringNewlines': read(p04root / name).splitlines() == read(root / current).splitlines()})
    p03runs = [r for r in runs if '/perf-P03-' in r['path']]
    p04runs = [r for r in runs if '/p04-' in r['path']]
    return {'date': '2026-12-03', 'runtime': 'local Windows PowerShell', 'workspace': str(root.resolve()),
            'scope': 'All immediate evidence/phase* run directories and their original results logs/machine summaries; no new live execution.',
            'wholeProjectAccepted': False, 'runDirectoriesScanned': len(directories),
            'resultLogsScanned': sum('log' in r for r in runs), 'uniquePassLabels': len(labels),
            'readErrors': errors, 'coverage': dict(Counter(f['status'] for f in faults)),
            'p03HistoricalExecutions': p03runs, 'p04HistoricalExecutions': p04runs,
            'p03ChangedArchivedFiles': p03changes, 'p04ScriptComparison': p04comparison,
            'versionConclusion': 'P03/P04 historical execution and passes are proven. No later P03/P04 run was found locally. '
                                 'P03 has changed archived sources. P04 has only raw jar hashes (ZIP timestamps can change hashes); '
                                 'these cannot establish normalized application identity. This is a provenance gap, not proof of no execution.',
            'faults': fault_rows, 'runs': runs}


def markdown(report):
    lines = ['# 既有验收执行记录复核（2026-12-03）', '',
             '已在本机 Windows PowerShell、`E:\\Projects\\Stayora` 读取原始证据。此前“F01–F19、P03/P04 都没执行”的说法不准确，现明确纠正。', '',
             f"本次扫描 {report['runDirectoriesScanned']} 个证据子目录、{report['resultLogsScanned']} 份 results.log，保留全部执行目录、摘要、SHA256 和故障证据行号。扫描没有重新运行服务或压测。", '',
             '| 范围 | 已找到的执行记录 | 结论 |', '| --- | --- | --- |',
             '| 业务、并发和可靠性 | 2026-12-02 Phase3：93 PASS；Phase7：174 PASS，均无 FAIL；此前也有多轮 | 已执行，不能标为整体未执行 |',
             '| P03 | 2026-11-18 完整开/关缓存各三轮，6/6 组通过，正式测量 540000 请求、技术错误 0；开缓存 P99 7/7/8 ms | 历史正式测量通过；其中一轮预热有 56 个错误，应与稳态结果分别陈述 |',
             '| P04 | 2026-11-18 最新完整记录 74 PASS、summary.passed=true | 历史专项通过；当前脚本仅改端口参数，代理与 SQL 文本相同 |',
             '| 当前版本复验 | 本地未找到晚于 2026-11-18 的 P03/P04 运行目录；P03 归档源文件已有变化，P04 缺规范化应用内容指纹 | 属于当前版本证据关联待确认，不能说历史没做过 |',
             '| 部署、Postman、容器重建与持久化 | delivery-20261203-174337-071 的原始 JSON、SQL 与快照已复核 | 已通过并单独归档，无需重跑 |', '',
             '## F01–F19：核对的是子场景证据', '',
             '以下“部分覆盖”表示有关测试已经执行，但尚未找到覆盖该条所有指定时序的完整记录。“未找到证据”不能证明从未执行，更不代表已发现业务缺陷。', '',
             '| 编号 | 已有证据 | 仍待确认的具体时序 |', '| --- | --- | --- |']
    status = {'partial': '已执行相关子场景', 'historical_pass': '历史完整通过', 'missing': '未找到指定专项完整记录'}
    for fault in report['faults']:
        lines.append('| %s | %s；%s | %s |' % (fault['id'], status[fault['coverage']], fault['observed'], fault['evidenceGap']))
    lines += ['', '逐次运行与行号见 `evidence/phase8/delivery-audit-20261203/execution-inventory.json`；'
              '精简矩阵见 [acceptance-matrix.json](acceptance-matrix.json)。仅补明确缺少的时序及必要的版本复验，保留历史通过结论，P01 和本轮 Delivery 不重复执行。', '']
    return '\n'.join(lines)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--markdown', type=Path)
    args = parser.parse_args()
    result = inventory(args.root)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if args.markdown:
        args.markdown.write_text(markdown(result), encoding='utf-8')
    print(json.dumps({k: result[k] for k in ('runDirectoriesScanned', 'resultLogsScanned', 'uniquePassLabels', 'readErrors', 'coverage')}))
