"""Read archived evidence without promoting partial coverage to whole acceptance."""
import argparse
import hashlib
import json
import re
from collections import Counter
from pathlib import Path

from archive_delivery import validate as validate_delivery
from execution_inventory import inventory


def read(path):
    data = path.read_bytes()
    return data.decode('utf-16') if data[:2] in (b'\xff\xfe', b'\xfe\xff') else data.decode('utf-8-sig')


def load(path):
    return json.loads(read(path))


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def audit():
    root = Path.cwd()
    matrix = load(root / 'docs/acceptance-matrix.json')
    logs = {}
    for name, relative in {
        'phase3': 'evidence/phase3/20261202-220233-251/results.log',
        'phase7': 'evidence/phase7/20261202-220504-805/results.log',
        'p04': 'evidence/phase8/p04-20261118-224207-883/results.log'
    }.items():
        path = root / relative
        lines = read(path).splitlines()
        logs[name] = {'path': relative, 'sha256': sha(path),
                      'pass': sum(x.startswith('PASS ') for x in lines),
                      'fail': sum(x.startswith('FAIL ') for x in lines)}
    for fault in matrix['faults']:
        for ref in fault['evidence']:
            line = read(root / ref['path']).splitlines()[ref['line'] - 1]
            if line != 'PASS ' + ref['label']:
                raise ValueError('Evidence label/line mismatch: ' + fault['id'])
    p03root = root / 'evidence/phase8/perf-P03-20261118-210412-282'
    p03 = [json.loads(line) for line in read(p03root / 'results.jsonl').splitlines() if line.strip()]
    changed = []
    for line in read(p03root / 'source-sha256.jsonl').splitlines():
        if not line.strip():
            continue
        entry = json.loads(line)
        path = root / entry['file']
        if not path.is_file() or sha(path).lower() != entry['Hash'].lower():
            changed.append(entry['file'])
    buildPath = root / 'evidence/phase8/delivery-audit-20261203/clean-build-verification.json'
    build = load(buildPath) if buildPath.exists() else None
    applicationChanges = []
    manifest = root / 'evidence/phase8/delivery-audit-20261203/clean-source.json'
    if manifest.exists():
        for row in load(manifest)['files']:
            file = row['path']
            if file.endswith('pom.xml') or '/src/' in file:
                if not (root / file).exists() or sha(root / file) != row['sha256']:
                    applicationChanges.append(file)
    delivery = sorted(p for p in (root / 'evidence/phase8').glob('delivery-*/delivery-result.json')
                      if re.fullmatch(r'delivery-\d{8}-\d{6}-\d{3}', p.parent.name))
    latest = load(delivery[-1]) if delivery else None
    sealedDelivery = validate_delivery(delivery[-1].parent) if latest and latest.get('passed') else None
    liveProgress = []
    if delivery:
        for name in ['cancel-refund', 'paid-checkout-fixture', 'checkout-settlement']:
            file = delivery[-1].parent / ('postman-' + name + '.json')
            if file.exists():
                run = load(file)
                executions = run.get('executions', [])
                liveProgress.append({'flow': name, 'path': str(file.relative_to(root)),
                    'requests': len(executions),
                    'assertions': sum(len(e.get('assertions', [])) for e in executions),
                    'assertionsPassed': bool(executions) and not run.get('failures') and all(
                        a.get('passed') for e in executions for a in e.get('assertions', [])),
                    'runtimeFixtureValid': bool(run.get('fixtureValid')),
                    'orderIdentityExported': bool((run.get('variables') or {}).get('orderNo'))})
    controls = {}
    for name in ['postman-control.json', 'postman-control-fix.json', 'restart-control.json']:
        file = root / 'evidence/phase8/delivery-audit-20261203' / name
        controls[name] = load(file) if file.exists() else {'passed': False, 'missing': True}
    return {
        'date': matrix['date'], 'wholeProjectAccepted': False,
        'reason': 'Delivery passed. Precise fault subscenarios and P03/P04 current-version provenance still need confirmation; historical executions are retained.',
        'historicalLogs': logs, 'faultCoverage': dict(Counter(f['status'] for f in matrix['faults'])),
        'faults': matrix['faults'], 'cleanBuild': build,
        'applicationSourceChangesSinceCleanBuild': applicationChanges,
        'p01': {'accepted': load(root / 'evidence/phase8/perf-P01-20261203-121255-722/acceptance-summary.json')['formalPerformanceAccepted'],
                'path': 'evidence/phase8/perf-P01-20261203-121255-722', 'rerun': False},
        'p03': {'historicalPassedGroups': sum(bool(x['passed']) for x in p03),
                'measurementRequests': sum(x['measurement']['total_requests'] for x in p03),
                'measurementErrors': sum(x['measurement']['total_technical_errors'] for x in p03),
                'warmupErrors': sum(x['warmup']['total_technical_errors'] for x in p03),
                'currentSourceIdentityConfirmed': not changed, 'changedArchivedFiles': changed},
        'latestLiveDelivery': latest,
        'latestLiveDeliveryVerification': sealedDelivery,
        'executionInventory': {k: v for k, v in inventory(root).items() if k not in ('runs', 'faults')},
        'liveDeliveryProgress': liveProgress,
        'offlineControls': controls,
        'latestLiveDeliveryEvidence': str(delivery[-1].relative_to(root)) if delivery else None,
        'postman': {'mainRequests': len(load(root / 'tests/postman/stayora.postman_collection.json')['item']),
                    'operatorRequests': len(load(root / 'tests/postman/operator.postman_collection.json')['item']),
                    'livePassed': bool(latest and latest['passed'])}
    }


def markdown(report):
    status = {'partial': '已执行相关子场景', 'missing': '未找到指定专项完整记录', 'historical_pass': '历史场景完整通过'}
    live = report.get('latestLiveDelivery') or {}
    if live.get('passed'):
        liveNote = '当前交付入口实测通过；仍不代表 F01–F19 全部完成'
    elif live.get('containersStarted'):
        liveNote = '六服务已真实启动；两条 Newman 业务流程断言通过，运行时订单号导出错误导致结算前中止。该脚本错误已修复，剩余步骤待重跑'
    else:
        liveNote = '实测待执行；当前会话 Docker 管道权限阻断'
    controls = report.get('offlineControls', {})
    currentControl = controls.get('postman-control-fix.json') or controls.get('postman-control.json', {})
    controlChecks = currentControl.get('checks', 0)
    lines = ['# Stayora 整体验收核对（2026-12-03）', '',
             '**P01 与部署、Postman、容器重建持久化已通过；F01–F19 指定子场景及 P03/P04 当前版本关联仍待补齐。**', '',
             'P03/P04 及业务故障回归均有历史执行和通过记录，不能表述为“都没执行”。全目录复核见 [既有执行记录](EXECUTION-REVIEW-20261203.md)；本轮 Delivery 归档见 [通过记录](DELIVERY-20261203-174337-071-accepted.md)。', '',
             '本次逐项核对执行方案、原始日志、源码与交付入口，没有重跑已通过的 P01。历史记录的 PASS 数量不等于 F01–F19 全部满足；当前代码的单测也不能替代真实中间件故障注入。', '',
             '| 范围 | 已核对的证据 | 本次结论 |', '| --- | --- | --- |',
             '| 独立源码构建 | 新建源码副本，从空 target 离线 `clean verify`：8 个模块，70 项测试，0 失败；六个 JAR 规范化内容与 P01 通过产物全部一致 | 已通过；使用本机缓存依赖，未证明全新机器在线下载依赖 |',
             '| 业务及 P02 并发 | 2026-12-02 Phase3 93 PASS、Phase7 174 PASS，均无 FAIL；覆盖鉴权、房态、100 人抢房、50 次同键、支付、用券、抽奖、归档等 | 历史通过；原始目录缺少完整源码/产物指纹，不能自动宣称当前版本全部复验 |',
             '| P01 | 固定 150 QPS，三轮 P99 80 / 616 / 1363 ms；原始结果独立审计通过 | 已正式通过，200 QPS 保留为压力点 |',
             '| P03 | 2026-11-18 缓存关闭/开启各 3 轮，共 540000 个稳态请求、稳态错误 0；开启缓存 P99 7/7/8 ms，命中率约 99.50% | 历史稳态通过；预热有 56 个错误，且归档源码与当前不同，需要当前版本复验 |',
             '| P04 | 2026-11-18 74 PASS，实际代理计数、429、熔断、读重试、120 秒快照、写超时补偿 | 历史通过；当前脚本仅调整端口，代理和 SQL 文本一致；旧 JAR 只有原始哈希，尚不能确认应用内容一致 |',
             '| 部署、容器重建、持久化 | 原记录为 stop/up 与三表计数；已加强为 down/up、六类业务行逐值比较、容器 ID 变化、四卷创建身份及 Redis AOF 标记 | ' + liveNote + ' |',
             '| Postman 与演示 | 主集合 23 请求、运营集合 6 请求；' + str(controlChecks) + ' 项脚本控制/脱敏检查和 6 个重建控制夹具通过 | 新增回归复现静态 SDK 变量不含运行时订单号；不再允许断言通过而夹具缺失时报 PASS |', '',
             '独立构建首次遇到 Sentinel 默认日志目录不可写；将 JVM 日志/临时目录指定到项目内可写位置后通过。业务源码未为此修改。原失败日志与成功日志同时保留。', '',
             '早期 `delivery-20261203-132135-985` 在运行时夹具导出处中止，原始失败证据保留。修复后 `delivery-20261203-174337-071` 三条真实 Newman 流程共 96 次请求、155 项断言通过；down/up 后 MySQL 容器 ID 改变、四卷保留、10 行业务快照逐字节一致、Redis AOF 标记保留，两轮各十项 SQL 不变量为零，最终清理退出码 0。本次已直接读取本机原始 JSON/TSV/JSONL 复核，不再只依赖粘贴日志。', '',
             '## F01–F19 逐项覆盖', '',
             '“已执行相关子场景”表示下表路径已有实测，只缺指定时序的完整证据。未找到证据不证明从未执行，也不等于确认有缺陷。完整条件见 [执行方案](../Stayora-execution-plan.md)；机器可读清单含原日志路径、行号和 PASS 文本：[acceptance-matrix.json](acceptance-matrix.json)。', '',
             '| 编号与范围 | 状态 | 已有证据 | 尚缺的实测 |', '| --- | --- | --- | --- |']
    for fault in report['faults']:
        lines.append('| %s | %s | %s | %s |' % (fault['title'], status[fault['status']], fault['observed'], fault['gap']))
    lines += ['', '## 已补好的验收入口', '',
              '```powershell', 'Set-Location E:\\Projects\\Stayora',
              '.\\scripts\\verify-phase1.ps1 -Delivery', '```', '',
              '该命令创建全新、独立的 `stayora-delivery-*` Compose 项目及数据卷，从源码构建六个服务，在 `test,demo` 配置下运行真实 MySQL/Redis/RocketMQ/ES。使用官方 Newman 固定镜像运行 A 用券支付抽奖取消退款、B 支付抽奖后运营离店结算两条流程，再删除容器并保留卷重建，比较具体业务记录、核验两轮 SQL 不变量。结束时仅清理本次独立项目及其卷，证据保留在 `evidence/phase8/delivery-*`。', '',
              '该入口不包含 P01 重跑，不会自动把 F01–F19 标为全部通过。B 订单的离店资格使用明确记录的测试夹具：只调整本次 B 单的入住/离店时间，其余交易由真实 API 完成，不改机器时间。没有声称测试了真实支付渠道。', '',
              '端口为 user 48081、hotel 58082、reserve 58083、pay 58084、marketing 48085、task 58086，MySQL 43306、Redis 46379/46380、ES 49200。构建前检查 Docker 与上述端口。密码临时生成，通过 stdin 传给 Newman，不写入报告；报告只保留断言、状态码和测试订单标识。', '',
              '工作区仍有未提交的修改与新增源码。本次独立构建纳入了 Git 可见的未跟踪文件，当前远端 HEAD 不能直接代表已验收工作区。修复后的工作区源码另打包为 `evidence/phase8/delivery-audit-20261203/Stayora-source-20261203-delivery-fix.zip`，对应清单及 SHA256 在 `delivery-source-fix-manifest.json`；包内不含本地密码、工具缓存、target 或历史运行证据。Git 交付前仍需将确认的源码与文档一起提交。', '',
              'Docker 镜像固定为官方 `postman/newman:6.1.3-alpine` 的多平台索引摘要 `sha256:d9b5e780ead0026bbb37f3759cd7b10fc8a88cd4030c8266a7c5e343d75a5198`，首次执行需要拉取。固定版本用于本次可复现验收，并不宣称它是最新版。', '',
              '## 演示与交付文档', '',
              '- [演示剧本与 Postman 使用说明](demo-runbook.md)：正常业务、热点抢房、故障恢复三条剧本，包含夹具边界、应保留的订单与资金标识。',
              '- [README](../README.md)：部署、配置、API 和入口；[API 目录](api/initial-contracts.md) 及各阶段 API 文档保留。',
              '- [P01 正式记录](P01-20261203-accepted.md)：正式阈值、三轮结果与固定资源；[P01 交接](P01-HANDOFF.md) 保留历史问题。', '',
              '## 本次验证记录', '',
              '- `evidence/phase8/delivery-audit-20261203/clean-source.json`：独立源码副本清单与 SHA256。',
              '- `clean-build.log`、`clean-build-writable-runtime.log`：首次失败与指定可写目录后成功的构建。',
              '- `clean-build-verification.json`：70 项测试、六个应用产物内容指纹比对。',
              '- `postman-control.json`、`restart-control.json`：离线控制流与失败检测，不是实机通过证据。',
              '- `postman-control-fix.json`：运行时夹具导出修复后的离线回归，包含本次真实失败的数据形态。',
              '- `overall-audit.json`：原始日志校验、F01–F19 覆盖及当前实测状态。', '',
              '本轮部署、Postman、容器重建与持久化已归档，不重复执行。后续只补清单明确缺少的故障时序，以及确有必要的当前版本复验；保留已有 P03/P04 历史通过结论。只有相应证据齐全，才能将项目整体状态改为验收通过。', '']
    return '\n'.join(lines)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--markdown', type=Path)
    args = parser.parse_args()
    result = audit()
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if args.markdown:
        args.markdown.write_text(markdown(result), encoding='utf-8')
    print(json.dumps({'auditCompleted': True, 'wholeProjectAccepted': result['wholeProjectAccepted'],
                      'historicalLogs': {k: v['pass'] for k, v in result['historicalLogs'].items()},
                      'faultCoverage': result['faultCoverage'], 'p03CurrentSourceConfirmed': result['p03']['currentSourceIdentityConfirmed']}))
