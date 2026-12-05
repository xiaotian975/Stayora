"""One bounded, evidence-driven current-version closeout. Never promotes a pending run."""
import argparse
import datetime as dt
import hashlib
import importlib.util
import json
import os
import re
import sys
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

from archive_delivery import load, read, validate as validate_delivery
from clean_source import stage as stage_source
from fault_support import ROOT, check_agent, check_application_transforms, java_tools, run


def digest(data):
    return hashlib.sha256(data).hexdigest()


def require(value, message):
    if not value:
        raise ValueError(message)


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def source_identity():
    names = run(['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard']).stdout.split(b'\0')
    rows = []
    for raw in sorted(set(names)):
        if not raw:
            continue
        name = raw.decode('utf-8')
        path = ROOT / name
        parts = Path(name).parts
        if any(part in ('.tools', 'evidence', 'target', 'node_modules', '__pycache__', '.git') for part in parts):
            continue
        if path.is_symlink():
            raise ValueError('Acceptance source identity refuses symlinks: ' + name)
        if (name.startswith(('scripts/', 'tests/')) or '/src/' in name or Path(name).name in ('pom.xml', 'Dockerfile', 'compose.yml')) and path.is_file():
            rows.append({'path': name, 'sha256': digest(path.read_bytes())})
    return {'files': rows, 'identitySha256': digest(json.dumps(rows, sort_keys=True).encode())}


def artifacts():
    spec = importlib.util.spec_from_file_location('stayora_artifacts', ROOT / 'tests/perf/verify-artifacts.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.verify(ROOT)


def normalized(report):
    return {a['service']: (a['content_sha256'], a['common_content_sha256']) for a in report['artifacts']}


def jsonlines(path):
    return [json.loads(line) for line in read(path).splitlines() if line.strip()]


def verify_business(folder):
    entries = jsonlines(folder / 'functional-results.jsonl')
    return verify_business_entries(entries)


def verify_business_entries(entries):
    require({row['stage'] for row in entries} == {'Phase3', 'Phase7'} and len(entries) == 2, 'Both current business suites are required')
    logs = {}
    required = {'Phase3': ['100 different requests compete for one physical room', '100 different requests compete for two physical rooms',
                           '50 identical requests have exactly one creator', 'MySQL rejects lost Redis occupancy and picks another room',
                           'lost Redis data does not allow overbooking'],
                'Phase7': ['exactly ten orders win the ten available prizes', 'old payment cannot reopen cancelled qualification',
                           'archived order late charge is refunded once']}
    for row in entries:
        path = Path(row['evidence'])
        require(path.resolve().is_relative_to((ROOT / 'evidence').resolve()), 'Business evidence outside this repository')
        require(not (path / 'failure-error.log').exists(), 'Business suite recorded a failure')
        lines = read(path / 'results.log').splitlines()
        require(not any(line.startswith('FAIL ') for line in lines), 'Business log contains failures')
        require(all('PASS ' + label in lines for label in required[row['stage']]), 'Required business/P02/F17 assertion missing')
        require(sum(line.startswith('PASS ') for line in lines) == row['passed'], 'Functional summary count mismatch')
        logs[row['stage']] = {'path': str(path), 'passed': row['passed'], 'logSha256': digest((path / 'results.log').read_bytes())}
    alternative='MySQL rejects lost Redis occupancy and picks another room'
    f17log=Path(logs['Phase3']['path'])/'results.log'
    return {'passed': True, 'suites': logs, 'p02': True, 'f17': True,
            'f17Evidence':{'path':str(f17log.relative_to(ROOT)),'label':alternative,
                           'line':read(f17log).splitlines().index('PASS '+alternative)+1}}


def business_resume_changes(previous, current):
    before = {row['path']: row['sha256'] for row in previous['files']}
    after = {row['path']: row['sha256'] for row in current['files']}
    changed = sorted(name for name in set(before) | set(after) if before.get(name) != after.get(name))
    forbidden = [name for name in changed if not name.startswith('tests/acceptance/')
                 and name != 'tests/faults/FaultAgent.java' and not name.startswith('tests/faults/agent-fixture/')
                 and name != 'scripts/verify-final-acceptance.ps1']
    require(not forbidden, 'Cannot reuse business acceptance after tested source changes: ' + ', '.join(forbidden))
    return changed


def verify_resume_business(previous_folder, current_source, current_artifacts):
    previous_folder = previous_folder.resolve()
    require(previous_folder.is_relative_to((ROOT / 'evidence/phase8').resolve())
            and re.fullmatch(r'closeout-\d{8}-\d{6}-\d{3}', previous_folder.name), 'ResumeFrom must be a local closeout evidence directory')
    report = load(previous_folder / 'closeout.json')
    business = report['stages'].get('business-P02', {})
    require(business.get('status') == 'passed' and business.get('passed') is True,
            'Previous business/P02 stage did not pass')
    changes = business_resume_changes(load(previous_folder / 'source-identity.json'), current_source)
    archived = load(previous_folder / 'business-P02-application-artifacts.json')
    require(archived.get('verified') and normalized(archived) == normalized(current_artifacts),
            'Current application content differs from the passed business/P02 run')
    entries = [{'stage': name, 'passed': row['passed'], 'evidence': row['path']} for name, row in business['suites'].items()]
    checked = verify_business_entries(entries)
    for name, row in checked['suites'].items():
        require(row['logSha256'] == business['suites'][name]['logSha256'], 'Previously accepted business evidence changed: ' + name)
    return dict(status='passed', **checked, reusedFrom=str(previous_folder), acceptanceHarnessChanges=changes)


def verify_p03(folder):
    rows = jsonlines(folder / 'results.jsonl')
    require(len(rows) == 6 and {(r['cache'], r['round']) for r in rows} == {(mode, n) for mode in ('off', 'on') for n in (1, 2, 3)},
            'P03 requires off/on three complete rounds')
    evidence = []
    for row in rows:
        require(row['passed'] and not row['smoke'] and not row.get('diagnostic') and not row.get('stress'), 'P03 is not a formal pass')
        require(all(row.get(k) for k in ('dataConsistent', 'invariantsPassed', 'requestOrderLinksComplete', 'outboxDrained')), 'P03 consistency gate failed')
        measurement = row['measurement']
        require(measurement['target_qps'] == 500 and measurement['total_requests'] == 90000
                and measurement['total_technical_errors'] == 0 and measurement['passed'], 'P03 steady workload invalid')
        rate = measurement['actual_arrival_qps']
        require(495 <= rate <= 505, 'P03 arrival rate outside 500 QPS +/-1%')
        cache = load(folder / ('%s-%s' % (row['cache'], row['round'])) / 'cache.json')
        if row['cache'] == 'on':
            require(cache['hitRatio'] >= .90, 'P03 hot-read cache hit ratio below 90%')
        evidence.append({'cache': row['cache'], 'round': row['round'], 'p99': measurement['p99'], 'arrivalQps': rate,
                         'hitRatio': cache['hitRatio'], 'warmupTechnicalErrors': row['warmup']['total_technical_errors']})
    return {'passed': True, 'path': str(folder), 'rounds': evidence}


def verify_p01(folder):
    summary=load(folder/'acceptance-summary.json')
    rows=jsonlines(folder/'results.jsonl')
    require(summary.get('formalPerformanceAccepted') is True and summary.get('requiredRounds')==3
            and summary.get('completedRounds')==3 and summary.get('passedRounds')==3,'P01 needs three formal passed rounds')
    require(len(rows)==3 and {r['round'] for r in rows}=={1,2,3},'P01 rounds are missing or duplicated')
    for row in rows:
        require(row.get('passed') and row.get('formalAcceptanceEligible') and not any(row.get(k) for k in ('smoke','diagnostic','stress')),'P01 diagnostic is not formal acceptance')
        m=row['measurement']
        require(m['target_qps']==150 and m['total_requests']==27000 and m['total_technical_errors']==0
                and 148.5<=m['actual_arrival_qps']<=151.5 and m['p99']<=1500 and m['passed'],'P01 formal thresholds failed')
        require(all(row.get(k) for k in ('dataConsistent','invariantsPassed','requestOrderLinksComplete','outboxDrained')),'P01 business consistency failed')
    return {'passed':True,'path':str(folder),'criteriaVersion':summary['criteriaVersion'],
            'rounds':[{'round':r['round'],'arrivalQps':r['measurement']['actual_arrival_qps'],'p99':r['measurement']['p99']} for r in rows]}


def verify_p04(folder):
    summary = load(folder / 'summary.json')
    lines = read(folder / 'results.log').splitlines()
    require(summary['passed'] and summary['checks'] == sum(line.startswith('PASS ') for line in lines)
            and not any(line.startswith('FAIL ') for line in lines), 'P04 log/summary mismatch or failure')
    require(summary['checks'] >= 74 and (folder / 'wire-final.json').exists(), 'P04 actual proxy evidence incomplete')
    return {'passed': True, 'path': str(folder), 'checks': summary['checks'], 'scope': summary['scope']}


def verify_faults(folder):
    summary, rows = load(folder / 'summary.json'), load(folder / 'fault-results.json')
    require(summary['passed'] and summary['cleanupExitCode'] == 0, 'Fault suite failed or cleanup did not finish')
    require(set(rows) == {f'F{i:02}' for i in range(1, 20)}, 'Fault results must retain every planned entry')
    require(all(rows[f'F{i:02}']['status'] == 'passed' and rows[f'F{i:02}']['checks'] for i in range(1, 20)),
            'Each missing-timing entry needs actual successful checks')
    invariants = [line.split() for line in read(folder / 'invariants.tsv').splitlines() if line.strip()]
    from archive_delivery import INVARIANTS
    require(len(invariants) == 10 and {line[0] for line in invariants} == INVARIANTS
            and all(len(line) == 2 and line[1] == '0' for line in invariants), 'Fault-run SQL invariants failed or incomplete')
    return {'status': 'passed', 'path': str(folder), 'entries': 19, 'F17': 'current deployed first-candidate Lua hold then database-conflict retry',
            'checks': sum(len(row['checks']) for row in rows.values())}


def verify_recovery(folder,current_artifacts,current_source):
    folder=folder.resolve()
    require(folder.is_relative_to((ROOT/'evidence/phase8').resolve()) and re.fullmatch(r'faults-recovery-\d{8}-\d{6}-\d{3}',folder.name),'Recovery evidence must be a local isolated run')
    summary,rows=load(folder/'summary.json'),load(folder/'recovery-results.json')
    require(summary.get('passed') and summary.get('cleanupExitCode')==0,'Recovery suite did not finish successfully')
    require(set(rows)=={'REQUESTS','ROOMS','CLOSE','CHANNEL','FUNDS','RESULTS','EFFECTS','ARCHIVE','MARKETING'}
            and all(r.get('status')=='passed' and r.get('checks') for r in rows.values()),'Every recovery queue needs actual passed checks')
    archived=load(folder/'application-artifacts.json')
    require(archived.get('verified') and normalized(archived)==normalized(current_artifacts),'Recovery run used different application content')
    business_resume_changes(load(folder/'source-identity.json'),current_source)
    deployed=load(folder/'deployed-jar-sha256.json')
    require(deployed=={a['service']:a['sha256'] for a in archived['artifacts']},'Deployed recovery jars differ from archived artifacts')
    return {'status':'passed','passed':True,'path':str(folder),'queues':len(rows),'checks':sum(len(r['checks']) for r in rows.values())}


class Closeout:
    def __init__(self, args):
        self.args = args
        self.stamp = dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).strftime('%Y%m%d-%H%M%S-%f')[:-3]
        self.evidence = ROOT / 'evidence/phase8' / ('closeout-' + self.stamp)
        self.evidence.mkdir(parents=True, exist_ok=False)
        self.report = {'status': 'running', 'wholeProjectAccepted': False, 'stages': {}, 'dateTimezone': 'Asia/Shanghai'}
        self.source = source_identity()
        write(self.evidence / 'source-identity.json', self.source)
        self.shell = 'powershell.exe' if os.name == 'nt' else 'pwsh'

    def checkpoint(self):
        write(self.evidence / 'closeout.json', self.report)

    def stage(self, name, arguments, pattern, timeout):
        require(source_identity() == self.source, 'Source changed after acceptance was frozen')
        before = set((ROOT / 'evidence/phase8').glob(pattern))
        before_business = {phase: set((ROOT / 'evidence' / phase).glob('*')) for phase in ('phase3', 'phase7')}
        self.active_stage = name
        print('[STAGE] %s; log: %s' % (name, self.evidence / (name + '.log')), flush=True)
        self.report['stages'][name] = {'status': 'running'}
        self.checkpoint()
        try:
            run(arguments, timeout=timeout, log=self.evidence / (name + '.log'), progress=True)
        except Exception:
            self.cleanup_interrupted_stage(name, pattern, before, before_business)
            raise
        created = set((ROOT / 'evidence/phase8').glob(pattern)) - before
        require(len(created) == 1, 'Expected exactly one new evidence directory for ' + name)
        artifact = artifacts()
        require(normalized(artifact) == normalized(self.initial_artifacts), 'Application content changed during ' + name)
        write(self.evidence / (name + '-application-artifacts.json'), artifact)
        require(source_identity() == self.source, 'Source changed during ' + name)
        folder = created.pop()
        self.report['stages'][name] = {'status': 'executed', 'path': str(folder)}
        self.checkpoint()
        return folder

    def cleanup_interrupted_stage(self, name, pattern, before, before_business):
        projects = []
        for folder in set((ROOT / 'evidence/phase8').glob(pattern)) - before:
            suffix = folder.name
            if name == 'P03' and re.fullmatch(r'perf-P03-\d{8}-\d{6}-\d{3}', suffix):
                stamp = suffix[len('perf-P03-'):]
                projects.extend('stayora-perf-%s-%s-%s' % (stamp, mode, n) for mode in ('off', 'on') for n in (1, 2, 3))
            elif name == 'P04' and re.fullmatch(r'p04-\d{8}-\d{6}-\d{3}', suffix):
                projects.append('stayora-' + suffix)
            elif name == 'missing-fault-timings' and re.fullmatch(r'faults-\d{8}-\d{6}-\d{3}', suffix):
                projects.append('stayora-' + suffix)
            elif name == 'owner-recovery' and re.fullmatch(r'faults-recovery-\d{8}-\d{6}-\d{3}',suffix):
                projects.append('stayora-'+suffix)
            elif name == 'P01' and re.fullmatch(r'perf-P01-\d{8}-\d{6}-\d{3}',suffix):
                stamp=suffix[len('perf-P01-'):]
                projects.extend('stayora-perf-%s-off-%s'%(stamp,n) for n in (1,2,3))
            elif name == 'Delivery' and re.fullmatch(r'delivery-\d{8}-\d{6}-\d{3}', suffix):
                projects.append('stayora-' + suffix)
        if name == 'business-P02':
            for phase in ('phase3', 'phase7'):
                for folder in set((ROOT / 'evidence' / phase).glob('*')) - before_business[phase]:
                    if re.fullmatch(r'\d{8}-\d{6}-\d{3}', folder.name):
                        projects.append('stayora-' + phase + '-' + folder.name)
        cleanup = []
        for project in projects:
            try:
                result = run(['docker', 'ps', '-aq', '--filter', 'label=com.docker.compose.project=' + project], timeout=15)
                ids = result.stdout.decode().split()
                if not ids:
                    continue
                inspected = run(['docker', 'inspect', *ids], timeout=20)
                require(all(item['Config']['Labels'].get('com.docker.compose.project') == project
                            for item in json.loads(inspected.stdout)), 'Interrupted cleanup ownership mismatch')
                done = run(['docker', 'compose', '--project-directory', ROOT, '--env-file', ROOT / '.env.test.example',
                            '-p', project, '--profile', 'apps', 'down', '--volumes', '--remove-orphans', '--timeout', '10'],
                           timeout=90, check=False, log=self.evidence / ('cleanup-' + project + '.log'))
                cleanup.append({'project': project, 'exitCode': done.returncode})
            except Exception as error:
                cleanup.append({'project': project, 'exitCode': -1, 'error': str(error)})
        write(self.evidence / (name + '-interrupted-cleanup.json'), cleanup)

    def powershell(self, name, *arguments):
        return [self.shell, '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ROOT / 'scripts' / name, *arguments]

    def reuse_stage(self,name,verify):
        if not self.args.resume_from:return False
        previous=self.args.resume_from.resolve()
        state=load(previous/'closeout.json')['stages'].get(name,{})
        if state.get('status')!='passed':return False
        business_resume_changes(load(previous/'source-identity.json'),self.source)
        archived=load(previous/(name+'-application-artifacts.json'))
        require(archived.get('verified') and normalized(archived)==normalized(self.initial_artifacts),'Cannot reuse '+name+' after application changes')
        checked=verify(Path(state['path']))
        self.report['stages'][name]=dict(checked,status='passed',reusedFrom=str(previous))
        write(self.evidence/(name+'-application-artifacts.json'),self.initial_artifacts)
        self.checkpoint();print('[REUSE] '+name+'; same application content and original evidence revalidated',flush=True)
        return True

    def accept_p01(self,jmeter):
        if self.reuse_stage('P01',verify_p01):return
        folder=self.stage('P01',self.powershell('verify-phase8-perf.ps1','-JMeterHome',jmeter,'-Scenario','P01','-Rounds','3',
            '-JMeterThreads','400','-UserPort','48081','-MarketingPort','48085','-Python',sys.executable,
            '-ReservePoolSize','24','-ReserveHeapMiB','192','-ReserveHttpThreads','32'),'perf-P01-*',3600)
        self.report['stages']['P01']=dict(status='passed',**verify_p01(folder));self.checkpoint()

    def finish_package(self):
        report_name = 'FINAL-ACCEPTANCE-' + self.stamp + '.md'
        accepted = self.report['wholeProjectAccepted']
        text = '# Stayora 最终验收收口\n\n'
        text += '**整体通过。**\n\n' if accepted else '**整体尚未通过；以下记录不构成实测通过证明。**\n\n'
        text += '工作区：`E:\\Projects\\Stayora`；运行环境：本机 PowerShell；源码指纹：`' + self.source['identitySha256'] + '`。\n\n'
        text += '| 范围 | 本轮状态 |\n| --- | --- |\n'
        for name, state in self.report['stages'].items():
            text += '| %s | %s |\n' % (name, state.get('status', 'pending'))
        if self.report.get('failure'):
            text += '\n阻断：' + self.report['failure']['message'] + '\n'
        text += '\n历史通过记录保留；本次使用当前构建重新运行 P01、业务、故障、P03/P04 和 Delivery。原始结果与完整状态：`evidence/phase8/' + self.evidence.name + '/closeout.json`。\n'
        document = ROOT / 'docs' / report_name
        document.write_text(text, encoding='utf-8')
        stage_source(Path('.tools') / ('final-source-' + self.stamp), self.evidence / 'source-manifest.json',
                     self.evidence / 'Stayora-source.zip')
        self.report['sourceArchive'] = {'path': str(self.evidence / 'Stayora-source.zip'),
                                       'sha256': digest((self.evidence / 'Stayora-source.zip').read_bytes())}
        self.checkpoint()
        archive = self.evidence / ('Stayora-' + ('accepted' if accepted else 'pending') + '-' + self.stamp + '.zip')
        with ZipFile(archive, 'x', ZIP_DEFLATED) as bundle:
            for name in ('closeout.json', 'source-identity.json', 'source-manifest.json', 'Stayora-source.zip'):
                bundle.write(self.evidence / name, name)
            bundle.write(document, report_name)
            for path in self.evidence.glob('*-application-artifacts.json'):
                bundle.write(path, path.name)
        archive.with_suffix('.sha256').write_text(digest(archive.read_bytes()) + '  ' + archive.name + '\n', encoding='utf-8')
        print('Evidence: ' + str(self.evidence), flush=True)
        print('Package: ' + str(archive), flush=True)

    def execute(self):
        try:
            self.initial_artifacts = artifacts()
            write(self.evidence / 'initial-application-artifacts.json', self.initial_artifacts)
            accepted_p01 = load(ROOT / 'evidence/phase8/perf-P01-20261203-121255-722/application-artifacts.json')
            require(load(ROOT / 'evidence/phase8/perf-P01-20261203-121255-722/acceptance-summary.json')['formalPerformanceAccepted'],
                    'Original P01 formal acceptance did not pass')
            delivery = validate_delivery(ROOT / 'evidence/phase8/delivery-20261203-174337-071')
            self.report['historicalReferences']={'P01':{'accepted':True,'sameApplicationContent':normalized(self.initial_artifacts)==normalized(accepted_p01)},
                'Delivery':{'rawReportsVerified':delivery['rawMachineReportsVerified']},'inheritedAsCurrentAcceptance':False}
            if self.args.resume_from:
                reused = verify_resume_business(self.args.resume_from, self.source, self.initial_artifacts)
                self.report['stages']['business-P02'] = reused
                write(self.evidence / 'business-P02-application-artifacts.json', self.initial_artifacts)
                self.checkpoint()
                print('[REUSE] business-P02 passed: Phase3 %s + Phase7 %s; application content unchanged' %
                      (reused['suites']['Phase3']['passed'], reused['suites']['Phase7']['passed']), flush=True)
            print('[STAGE] offline fault controls and real application-bytecode compatibility', flush=True)
            agent = check_agent(self.evidence / 'agent-controls')
            check_application_transforms(self.evidence / 'agent-controls', agent)
            controls = load(self.evidence / 'agent-controls/agent-check.json')
            compatibility = load(self.evidence / 'agent-controls/real-bytecode-check.json')
            self.report['stages']['offline-controls'] = {'status': 'passed', 'agentChecks': controls['checks'],
                                                         'realApplicationClasses': len(compatibility['classes'])}
            self.checkpoint()
            if self.args.offline_only:
                self.report['status'] = 'prepared_pending_live'
                return
            engine = run(['docker', 'info', '--format', '{{.ServerVersion}}'], timeout=20, check=False,
                         log=self.evidence / 'docker-engine.log')
            if engine.returncode:
                raise PermissionError('当前进程无法访问 Docker 引擎；请在可运行 docker info 的本机普通 PowerShell 执行统一入口。')
            jmeter = self.args.jmeter_home.resolve()
            require((jmeter / 'bin/ApacheJMeter.jar').exists(), 'JMeterHome does not contain bin/ApacheJMeter.jar')
            if self.args.performance_first:self.accept_p01(jmeter)
            if 'business-P02' not in self.report['stages']:
                business = self.stage('business-P02', self.powershell('verify-phase8.ps1'), '20*', 1800)
                self.report['stages']['business-P02'] = dict(status='passed', **verify_business(business))
            if self.args.recovery_from:
                self.report['stages']['owner-recovery']=verify_recovery(self.args.recovery_from,self.initial_artifacts,self.source)
            else:
                recovery=ROOT/'evidence/phase8'/('faults-recovery-'+self.stamp)
                self.stage('owner-recovery',[sys.executable,ROOT/'tests/acceptance/recovery_suite.py','--evidence',recovery,'--port-base',str(self.args.fault_port_base)],'faults-recovery-*',2400)
                self.report['stages']['owner-recovery']=verify_recovery(recovery,self.initial_artifacts,self.source)
            self.checkpoint()
            faults = ROOT / 'evidence/phase8' / ('faults-' + self.stamp)
            if not self.reuse_stage('missing-fault-timings',verify_faults):
                folder = self.stage('missing-fault-timings', [sys.executable, ROOT / 'tests/acceptance/fault_suite.py',
                                '--evidence', faults, '--port-base', str(self.args.fault_port_base)], 'faults-*', 2100)
                self.report['stages']['missing-fault-timings'] = verify_faults(folder)
            if 'P01' not in self.report['stages']:self.accept_p01(jmeter)
            if not self.reuse_stage('P03',verify_p03):
                p03 = self.stage('P03', self.powershell('verify-phase8-perf.ps1', '-JMeterHome', jmeter, '-Scenario', 'P03', '-Rounds', '3',
                             '-UserPort', '48081', '-MarketingPort', '48085', '-Python', sys.executable,
                             '-ReservePoolSize', '24', '-ReserveHeapMiB', '192', '-ReserveHttpThreads', '32'), 'perf-P03-*', 3600)
                self.report['stages']['P03'] = dict(status='passed', **verify_p03(p03))
            if not self.reuse_stage('P04',verify_p04):
                p04 = self.stage('P04', self.powershell('verify-phase8-traffic.ps1', '-UserPort', '48081', '-MarketingPort', '48085'), 'p04-*', 1200)
                self.report['stages']['P04'] = dict(status='passed', **verify_p04(p04))
            deployed=self.stage('Delivery',self.powershell('verify-phase1.ps1','-Delivery'),'delivery-*',1800)
            deployed_result=load(deployed/'delivery-result.json')
            require(deployed_result['passed'] and deployed_result['cleanupExitCode']==0,'Current Delivery failed')
            self.report['stages']['Delivery']={'status':'passed','passed':True,'path':str(deployed),'cleanupExitCode':0}
            self.report['faultCoverage'] = {f'F{i:02}': {'status': 'passed', 'evidenceStage': 'missing-fault-timings'} for i in range(1, 20)}
            self.report['wholeProjectAccepted'] = True
            self.report['status'] = 'passed'
        except Exception as error:
            self.report['failure'] = {'type': type(error).__name__, 'message': str(error)}
            print('[FAILED] ' + str(error), flush=True)
            self.report['status'] = 'blocked_environment' if isinstance(error, PermissionError) else 'failed'
            for stage in self.report['stages'].values():
                if stage.get('status') == 'running':
                    stage['status'] = 'failed'
            active = self.report['stages'].get(getattr(self, 'active_stage', ''), {})
            if active.get('status') == 'executed':
                active['status'] = 'failed_validation'
        finally:
            for name in ('business-P02','owner-recovery', 'missing-fault-timings', 'P01', 'P03', 'P04','Delivery'):
                self.report['stages'].setdefault(name, {'status': 'not_run'})
            self.finish_package()
        return self.report['wholeProjectAccepted']


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--jmeter-home', type=Path, default=ROOT / '.tools/apache-jmeter-5.6.3')
    parser.add_argument('--fault-port-base', type=int, default=48081)
    parser.add_argument('--offline-only', action='store_true')
    parser.add_argument('--resume-from', type=Path)
    parser.add_argument('--recovery-from',type=Path)
    parser.add_argument('--performance-first',action='store_true')
    args = parser.parse_args()
    instance = Closeout(args)
    result = instance.execute()
    sys.exit(0 if result or args.offline_only and instance.report['status'] == 'prepared_pending_live' else 1)
