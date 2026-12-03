"""Deployed missing-timing acceptance; every pass requires a hit barrier and business proof."""
import argparse
import base64
import concurrent.futures
import copy
import datetime as dt
import hashlib
import hmac
import http.client
import json
import os
import secrets
import socket
import sys
import time
import traceback
import urllib.parse
import uuid
from pathlib import Path

from archive_delivery import read
from fault_support import ROOT, build_agent, java_tools, run
from fault_cases import FaultCases

BOOK = 'com.stayora.reserve.booking.'
OUTBOX = 'com.stayora.common.messaging.Outbox.'
ROCKET = 'com.stayora.common.messaging.RocketEvents.'
HOTEL = 'com.stayora.hotel.HotelCache.'
PAY = 'com.stayora.pay.'
NOW = 'CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)'
SERVICES = ['user-service', 'hotel-service', 'reserve-service', 'pay-service', 'marketing-service', 'task-service']


def http_request(address, method='GET', body=None, headers=None, timeout=12):
    parsed = urllib.parse.urlsplit(address)
    connection = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=timeout)
    data = json.dumps(body).encode() if body is not None and not isinstance(body, bytes) else body
    try:
        connection.request(method, urllib.parse.urlunsplit(('', '', parsed.path or '/', parsed.query, '')),
                           data, dict({'Content-Type': 'application/json'}, **(headers or {})))
        response = connection.getresponse()
        raw = response.read()
        return response.status, json.loads(raw) if raw else None
    finally:
        connection.close()


class FaultSuite(FaultCases):
    def __init__(self, evidence, port_base=48081):
        self.evidence = evidence.resolve()
        self.evidence.mkdir(parents=True, exist_ok=False)
        self.project = 'stayora-' + evidence.name
        if not self.project.startswith('stayora-faults-'):
            raise ValueError('Only an isolated stayora-faults project is allowed')
        self.env = dict(os.environ)
        self.port_base = port_base
        self.ports = {name: port_base + i for i, name in enumerate(SERVICES + ['reserve-peer', 'hotel-peer', 'fault-peer'])}
        self.agents = {name: port_base + 100 + i for i, name in enumerate(SERVICES + ['reserve-peer', 'hotel-peer'])}
        self.env.update({name: secrets.token_hex(32) for name in
                         ['STAYORA_JWT_SECRET', 'STAYORA_CATALOG_SECRET', 'STAYORA_PAYMENT_SECRET',
                          'STAYORA_PROVIDER_SECRET', 'STAYORA_DEMO_PASSWORD', 'STAYORA_FAULT_CONTROL_TOKEN']})
        self.env.update(STAYORA_PROFILE='test,demo', STAYORA_MQ_ENABLED='true', STAYORA_HOTEL_CACHE_ENABLED='true',
                        STAYORA_ES_SEARCH_ENABLED='false', STAYORA_ARCHIVE_ENABLED='false',
                        STAYORA_PAYMENT_WINDOW_MS='1800000', STAYORA_CLOSE_DELAY_LEVEL='16',
                        STAYORA_DRAW_CHANCE_PERCENT='100', STAYORA_DRAW_SEED='42')
        self.compose_file = self.evidence / 'faults.compose.json'
        self.compose_args = ['docker', 'compose', '--project-directory', ROOT, '--env-file', ROOT / '.env.test.example',
                             '-p', self.project, '-f', self.compose_file, '--profile', 'apps']
        self.workers = concurrent.futures.ThreadPoolExecutor(max_workers=8)
        self.added = False
        self.case = ''
        self.counter = 0
        self.day = 19
        self.results = {f'F{i:02}': {'status': 'not_run', 'checks': []} for i in range(1, 20)}
        self.results['F17'] = {'status': 'requires_current_business_suite', 'checks': []}
        self.today = dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).date()
        self.log_no = 0

    def save(self, name, value):
        (self.evidence / name).write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')

    def require(self, condition, label, **proof):
        if not condition:
            raise AssertionError(self.case + ': ' + label)
        check = {'label': label, 'timeMs': int(time.time() * 1000), **proof}
        self.results[self.case]['checks'].append(check)
        with (self.evidence / 'results.log').open('a', encoding='utf-8') as output:
            output.write('PASS ' + self.case + ' ' + label + '\n')
        print('PASS ' + self.case + ' ' + label, flush=True)

    def docker(self, *arguments, timeout=180, stdin=None, check=True):
        self.log_no += 1
        return run([*self.compose_args, *arguments], timeout=timeout, stdin=stdin, env=self.env,
                   log=self.evidence / ('docker-%03d.log' % self.log_no), check=check)

    def sql(self, query):
        result = self.docker('exec', '-T', 'mysql', 'sh', '-c',
                            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -uroot -N -B',
                            stdin=query.encode(), timeout=25)
        # mysql -N -B represents one empty-string cell as a blank line. Preserve it;
        # trimming would make a valid empty initial namespace indistinguishable from no rows.
        return result.stdout.decode('utf-8-sig')

    def scalar(self, query):
        rows = self.sql(query).splitlines()
        if len(rows) != 1 or '\t' in rows[0]:
            raise ValueError('Expected exactly one SQL scalar cell; got %s row(s)' % len(rows))
        return rows[0]

    def redis(self, *arguments, cache=False):
        result = self.docker('exec', '-T', 'redis-cache' if cache else 'redis-state', 'redis-cli', '--raw', *map(str, arguments), timeout=20)
        text = result.stdout.decode('utf-8-sig').strip()
        if text.startswith(('ERR ', 'WRONGTYPE')):
            raise RuntimeError('Redis command failed')
        return text

    def url(self, service):
        return 'http://127.0.0.1:%s' % self.ports[service]

    def call(self, service, path, method='GET', body=None, *, operator=False, token=True, headers=None, expect=200):
        request_headers = dict(headers or {})
        if token:
            request_headers['Authorization'] = 'Bearer ' + (self.operator if operator else self.user)
        code, response = http_request(self.url(service) + path, method, body, request_headers)
        with (self.evidence / 'http-calls.jsonl').open('a', encoding='utf-8') as output:
            output.write(json.dumps({'case': self.case, 'service': service, 'path': path, 'method': method, 'status': code}) + '\n')
        allowed = (expect,) if isinstance(expect, int) else expect
        if code not in allowed:
            raise AssertionError('%s %s: HTTP %s, expected %s' % (service, path, code, allowed))
        return response

    def wait(self, function, label, timeout=60):
        deadline = time.monotonic() + timeout
        last = None
        while time.monotonic() < deadline:
            try:
                value = function()
                if value:
                    return value
            except (OSError, http.client.HTTPException, AssertionError) as error:
                last = type(error).__name__
            time.sleep(.25)
        raise AssertionError('Timed out: %s (%s)' % (label, last))

    def ready(self, service):
        self.wait(lambda: http_request(self.url(service) + '/actuator/health')[0] == 200, service + ' health', timeout=150)

    def control(self, service, path='status', **values):
        address = 'http://127.0.0.1:%s/%s' % (self.agents[service], path)
        if values:
            address += '?' + urllib.parse.urlencode(values)
        code, value = http_request(address, 'GET' if path == 'status' else 'POST',
                           headers={'X-Fault-Token': self.env['STAYORA_FAULT_CONTROL_TOKEN']})
        if code != 200:
            raise AssertionError('Fault controller rejected operation: ' + path)
        if path == 'status' and value['errors']:
            raise AssertionError('Agent transformation failed: ' + str(value['errors']))
        return value

    def arm(self, service, point, action='BLOCK', match=None, limit=1, exception=None):
        self.counter += 1
        rule = self.case + '-' + str(self.counter)
        values = dict(id=rule, point=point, action=action, limit=limit)
        values.update({'m.' + key: value for key, value in (match or {}).items()})
        if exception:
            values['exception'] = exception
        self.control(service, 'arm', **values)
        return rule

    def hit(self, service, rule, timeout=30):
        state = self.wait(lambda: (s if s['hits'].get(rule, 0) else None)
                          if (s := self.control(service)) else None, 'fault barrier ' + rule, timeout=timeout)
        self.save('agent-' + rule + '.json', state)
        self.require(True, 'exact fault checkpoint reached', service=service, rule=rule,
                     events=[e for e in state['events'] if e['rule'] == rule])
        return state

    def release(self, service, rule):
        self.control(service, 'release', id=rule)

    def wire(self, mode=None):
        if mode:
            code, value = http_request(self.url('fault-peer') + '/__fault/control', 'POST', mode.encode())
        else:
            code, value = http_request(self.url('fault-peer') + '/__fault/stats')
        if code != 200:
            raise AssertionError('Fault proxy failed')
        return value

    def new_input(self, coupon=None, room_type=102):
        self.day += 1
        if self.day > 89:
            raise AssertionError('No test day remains inside the real booking horizon')
        body = {'hotelId': 1, 'roomTypeId': room_type, 'checkInDate': str(self.today + dt.timedelta(days=self.day)),
                'checkOutDate': str(self.today + dt.timedelta(days=self.day + 1))}
        if coupon:
            body['couponCode'] = coupon
        return body

    def book(self, key, body, service='reserve-service', expect=(200, 201)):
        return self.call(service, '/reservations', 'POST', body, headers={'Idempotency-Key': key}, expect=expect)

    def key(self, suffix):
        return self.case.lower() + '-' + suffix + '-' + uuid.uuid4().hex[:8]

    def coupon(self):
        code = str(uuid.uuid4())
        self.sql("INSERT INTO reserve_db.user_coupon(coupon_code,user_id,room_type_id,discount_minor,expires_ms,status) "
                 "VALUES('%s',1,102,5000,%s+86400000,'AVAILABLE')" % (code, NOW))
        return code

    def paid(self, key=None, body=None):
        order = self.book(key or self.key('paid'), body or self.new_input())
        self.call('pay-service', '/orders/' + order['orderNo'] + '/payment', 'POST')
        charge = self.call('pay-service', '/operator/simulated-payments/' + order['orderNo'] + '/charge',
                           'POST', operator=True)
        self.wait(lambda: self.order(order['orderNo'])['status'] == 'PAID', 'capture receipt')
        return order, charge

    def order(self, number, service='reserve-service'):
        return self.call(service, '/orders/' + number)

    def cancel(self, number):
        return self.call('reserve-service', '/orders/' + number + '/cancel', 'POST')

    def maintenance(self, service='reserve-service'):
        return self.call('fault-peer', '/internal/payments/maintenance/' + uuid.uuid4().hex, 'POST', token=False,
                         headers={'X-Stayora-Payment-Key': self.env['STAYORA_PAYMENT_SECRET']})

    def effects(self, number, expect=(204, 503)):
        return self.call('reserve-service', '/operator/orders/' + number + '/deliver-effects', 'POST', operator=True, expect=expect)

    def token_for(self, key):
        token = self.scalar("SELECT attempt_token FROM reserve_db.booking_request WHERE request_id='%s'" % key)
        uuid.UUID(token)
        return token

    def hold_keys(self, body, token, namespace=None):
        if namespace is None:
            namespace = self.scalar('SELECT active_namespace FROM reserve_db.room_maintenance WHERE id=1')
        if namespace:
            uuid.UUID(namespace)
        prefix = 'booking:' + (namespace + ':' if namespace else '') + '{1:%s}:room:%s:' % (body['roomTypeId'], body['roomTypeId'] * 10 + 1)
        start = dt.date.fromisoformat(body['checkInDate'])
        return prefix + 'attempt:' + token, [prefix + (start + dt.timedelta(days=i)).strftime('%Y%m%d') for i in (0, 1)]

    def hold_observation(self, body, token):
        attempt, slices = self.hold_keys(body, token)
        uuid.UUID(token)
        marker = self.redis('GET', attempt)
        if marker not in ('', 'HELD', 'RELEASED'):
            raise ValueError('Unexpected Redis attempt marker')
        pieces = []
        for key in slices:
            members = self.redis('ZRANGEBYSCORE', key, '-inf', '+inf').splitlines()
            owned = []
            for member in members:
                owner, separator, ending = member.partition(':')
                if not separator or not ending.isdecimal():
                    raise ValueError('Malformed Redis hold member')
                uuid.UUID(owner)
                if owner == token:
                    owned.append(member)
            pieces.append({'key': key, 'members': members, 'ownedMembers': owned})
        observation = {'case': self.case, 'timeMs': int(time.time() * 1000), 'token': token,
                       'attemptKey': attempt, 'marker': marker, 'slices': pieces,
                       'released': marker != 'HELD' and all(not piece['ownedMembers'] for piece in pieces)}
        with (self.evidence / 'redis-hold-checks.jsonl').open('a', encoding='utf-8') as output:
            output.write(json.dumps(observation) + '\n')
        return observation

    def no_hold(self, body, token):
        return self.hold_observation(body, token)['released']

    def prepare(self, offline=False):
        if not offline:
            engine = run(['docker', 'info', '--format', '{{.ServerVersion}}'], timeout=20, check=False,
                         log=self.evidence / 'docker-engine.log')
            if engine.returncode:
                raise PermissionError('Docker engine is not accessible from this process; see docker-engine.log')
        self.env.update(STAYORA_MYSQL_PORT=str(self.port_base + 200), STAYORA_REDIS_STATE_PORT=str(self.port_base + 201),
                        STAYORA_REDIS_CACHE_PORT=str(self.port_base + 202), STAYORA_ES_PORT=str(self.port_base + 203))
        if not offline:
            for port in list(self.ports.values()) + list(self.agents.values()) + [self.port_base + n for n in (200, 201, 202)]:
                with socket.socket() as bound:
                    bound.bind(('127.0.0.1', port))
        agent = build_agent(self.evidence / 'agent')
        classes = self.evidence / 'proxy-classes'
        classes.mkdir()
        run([java_tools()['javac'], '-encoding', 'UTF-8', '-d', classes, ROOT / 'tests/faults/FaultPeer.java'],
            log=self.evidence / 'proxy-compile.log')
        run([java_tools()['java'], '-cp', classes, 'FaultPeer', 'self-test'], timeout=30,
            log=self.evidence / 'proxy-check.log')
        # Use Compose's own parser. Keep placeholders unexpanded, so no dependency on PyYAML or persisted secrets.
        rendered = run(['docker', 'compose', '--project-directory', ROOT, '--env-file', ROOT / '.env.test.example',
                        '-p', self.project, '--profile', 'apps', 'config', '--no-interpolate', '--no-normalize',
                        '--no-path-resolution', '--format', 'json'], env=self.env, timeout=30)
        config = json.loads(rendered.stdout)
        apps = config['services']
        apps['reserve-peer'] = copy.deepcopy(apps['reserve-service'])
        apps['hotel-peer'] = copy.deepcopy(apps['hotel-service'])
        app_ports = dict(zip(SERVICES, range(18081, 18087)), **{'reserve-peer': 18083, 'hotel-peer': 18082})
        for name in SERVICES + ['reserve-peer', 'hotel-peer']:
            service = apps[name]
            service['ports'] = ['127.0.0.1:%s:%s' % (self.ports[name], app_ports[name]),
                                '127.0.0.1:%s:19090' % self.agents[name]]
            service['environment'] = dict(service.get('environment', {}))
            service['environment'].update(JAVA_TOOL_OPTIONS='-Dcsp.sentinel.log.dir=/tmp/stayora-sentinel -javaagent:/faults/agent.jar=19090',
                                          STAYORA_FAULT_CONTROL_TOKEN='${STAYORA_FAULT_CONTROL_TOKEN}',
                                          STAYORA_FAULT_BOOT_RULES='/faults/boot.rules')
            boot = self.evidence / ('boot-' + name + '.rules')
            boot.write_text('', encoding='utf-8')
            service['volumes'] = [str(agent).replace('\\', '/') + ':/faults/agent.jar:ro',
                                  str(boot).replace('\\', '/') + ':/faults/boot.rules:ro']
        for name in ('reserve-service', 'reserve-peer'):
            apps[name]['environment'].update(STAYORA_DELAY_CONSUMER_ENABLED='false', STAYORA_PAY_URL='http://fault-peer:18183')
        apps['reserve-peer']['environment']['STAYORA_MQ_ENABLED'] = 'false'
        apps['hotel-peer']['environment']['STAYORA_MQ_ENABLED'] = 'false'
        apps['hotel-peer']['environment']['STAYORA_RESERVE_URL'] = 'http://reserve-peer:18183'
        apps['fault-peer'] = {'profiles': ['apps'], 'build': {'context': '.', 'dockerfile': 'reserve-service/Dockerfile'},
                              'entrypoint': ['java', '-Xms16m', '-Xmx64m', '-cp', '/probe', 'FaultPeer', 'serve', '18183',
                                             'http://reserve-service:18183', 'http://pay-service:18184'],
                              'volumes': [str(classes).replace('\\', '/') + ':/probe:ro'], 'mem_limit': '192m',
                              'ports': ['127.0.0.1:%s:18183' % self.ports['fault-peer']]}
        self.compose_file.write_text(json.dumps(config, indent=2), encoding='utf-8')
        if any(value in self.compose_file.read_text(encoding='utf-8') for name, value in self.env.items()
               if name in ('STAYORA_JWT_SECRET', 'STAYORA_CATALOG_SECRET', 'STAYORA_PAYMENT_SECRET',
                           'STAYORA_PROVIDER_SECRET', 'STAYORA_DEMO_PASSWORD', 'STAYORA_FAULT_CONTROL_TOKEN')):
            raise AssertionError('Generated Compose file contains a temporary credential')
        self.docker('config', '--no-interpolate', '--quiet', timeout=30)
        if offline:
            self.save('configuration-check.json', {'passed': True, 'credentialsExpanded': False,
                      'services': sorted(config['services']), 'scope': 'Compose parser only; containers not started'})
            return self.compose_file
        self.added = True
        self.docker('up', '-d', '--build', '--wait', '--wait-timeout', '180',
                    'mysql', 'redis-state', 'redis-cache', 'rocketmq-namesrv', 'rocketmq-broker', timeout=300)
        for topic in ('StayoraEvents', 'StayoraCloseDue'):
            self.docker('exec', '-T', 'rocketmq-broker', 'sh', 'mqadmin', 'updateTopic', '-n', 'rocketmq-namesrv:9876',
                        '-b', 'rocketmq-broker:10911', '-t', topic, timeout=30)
        self.docker('up', '-d', '--build', '--wait', '--wait-timeout', '180', *SERVICES,
                    'reserve-peer', 'hotel-peer', 'fault-peer', timeout=420)
        for service in SERVICES + ['reserve-peer', 'hotel-peer']:
            self.ready(service)
            self.control(service)
        self.user = self.call('user-service', '/auth/login', 'POST',
                              {'username': 'demo-user-a', 'password': self.env['STAYORA_DEMO_PASSWORD']}, token=False)['accessToken']
        self.operator = self.call('user-service', '/auth/login', 'POST',
                                  {'username': 'demo-operator', 'password': self.env['STAYORA_DEMO_PASSWORD']}, token=False)['accessToken']
        self.call('hotel-service', '/operator/catalog/sync', 'POST', operator=True)
        self.save('configuration.json', {'project': self.project, 'ports': self.ports, 'agentPorts': self.agents,
                  'applicationJarsModified': False, 'delayConsumersEnabled': False,
                  'scope': 'Deployed deterministic faults; acceptance-only external instrumentation; not performance measurement'})

    def setup(self):
        self.prepare()

    def cleanup(self):
        if not self.added:
            return 0
        for name in SERVICES + ['reserve-peer', 'hotel-peer']:
            try:
                self.save('agent-final-' + name + '.json', self.control(name))
                self.control(name, 'clear')
            except (OSError, http.client.HTTPException, AssertionError):
                pass
        self.docker('logs', '--no-color', '--tail', '500', timeout=40, check=False)
        return self.docker('down', '--volumes', '--remove-orphans', '--timeout', '10', timeout=90, check=False).returncode

    def execute(self):
        failure = None
        try:
            self.setup()
            for number in range(1, 20):
                if number == 17:
                    continue
                self.case = 'F%02d' % number
                print('[CASE] ' + self.case, flush=True)
                self.results[self.case]['status'] = 'running'
                getattr(self, self.case.lower())()
                self.results[self.case]['status'] = 'passed'
                self.save('fault-results.json', self.results)
                for service in ('reserve-service', 'reserve-peer', 'pay-service', 'hotel-service', 'hotel-peer'):
                    self.control(service, 'clear')
                self.wire('pass')
            self.case = 'F19'
            invariants = self.sql((ROOT / 'tests/sql/invariants.sql').read_text(encoding='utf-8-sig'))
            (self.evidence / 'invariants.tsv').write_text(invariants, encoding='utf-8')
            lines = [line.split() for line in invariants.splitlines() if line.strip()]
            self.require(len(lines) == 10 and all(parts[-1] == '0' for parts in lines), 'ten final SQL invariants are zero')
        except Exception as error:
            failure = {'type': type(error).__name__, 'message': str(error), 'phase': self.case or 'startup'}
            (self.evidence / 'failure-error.log').write_text(traceback.format_exc(), encoding='utf-8')
            print('[FAILED] %s: %s' % (failure['phase'], failure['message']), flush=True)
            if self.case:
                self.results[self.case]['status'] = 'failed'
        finally:
            try:
                cleanup = self.cleanup()
            except Exception as error:
                cleanup = -1
                failure = failure or {'type': type(error).__name__, 'message': 'Bounded cleanup failed; see Docker logs'}
            self.workers.shutdown(wait=False, cancel_futures=True)
            self.save('fault-results.json', self.results)
            self.save('summary.json', {'passed': failure is None and cleanup == 0,
                                      'status': 'blocked_environment' if failure and failure['type'] == 'PermissionError'
                                                else 'failed' if failure or cleanup else 'passed',
                                      'failure': failure, 'cleanupExitCode': cleanup, 'project': self.project,
                                      'scope': '18 missing-timing entries; F17 is linked to current business suite separately'})
        if failure or cleanup:
            raise RuntimeError('Fault acceptance incomplete: ' + str(failure))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--port-base', type=int, default=48081)
    parser.add_argument('--prepare-only', action='store_true')
    args = parser.parse_args()
    suite = FaultSuite(args.evidence, args.port_base)
    if args.prepare_only:
        try:
            path = suite.prepare(offline=True)
            suite.save('fault-results.json', suite.results)
            suite.save('summary.json', {'passed': False, 'status': 'prepared_pending_live', 'containersStarted': False})
            print('PASS configuration prepared and validated without container startup: ' + str(path))
        finally:
            suite.workers.shutdown(wait=False, cancel_futures=True)
    else:
        suite.execute()
