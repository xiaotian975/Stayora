"""Bounded subprocesses and isolated acceptance-agent build (Windows/Linux)."""
import json
import os
import shutil
import subprocess
import signal
import time
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

ROOT = Path(__file__).resolve().parents[2]


def run(arguments, *, timeout=120, stdin=None, env=None, cwd=ROOT, log=None, check=True, progress=False):
    started = time.monotonic()
    process = subprocess.Popen([str(a) for a in arguments], stdin=subprocess.PIPE if stdin is not None else subprocess.DEVNULL,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, cwd=cwd, env=env,
                               start_new_session=os.name != 'nt')
    try:
        first = True
        while True:
            remaining = timeout - (time.monotonic() - started)
            if remaining <= 0:
                raise subprocess.TimeoutExpired(arguments, timeout)
            try:
                output, _ = process.communicate(input=stdin if first else None, timeout=min(30, remaining))
                break
            except subprocess.TimeoutExpired as error:
                first = False
                if log:
                    Path(log).write_bytes(error.stdout or b'')
                if progress:
                    print('[RUNNING] %s; %ss; log: %s' % (Path(str(arguments[0])).name, int(time.monotonic() - started), log), flush=True)
    except subprocess.TimeoutExpired as error:
        if process.poll() is None:
            if os.name == 'nt':
                subprocess.run(['taskkill', '/PID', str(process.pid), '/T', '/F'], stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, timeout=15)
            else:
                os.killpg(process.pid, signal.SIGKILL)
        output, _ = process.communicate(timeout=15)
        if log:
            Path(log).write_bytes(output or b'')
        raise RuntimeError('Command exceeded %ss: %s' % (timeout, Path(str(arguments[0])).name)) from error
    result = subprocess.CompletedProcess(arguments, process.returncode, output)
    if log:
        Path(log).write_bytes(result.stdout)
    if check and result.returncode:
        # Arguments may contain credentials; only executable and short engine error are shown.
        raise RuntimeError('%s exited %s: %s' % (Path(str(arguments[0])).name, result.returncode,
                                                result.stdout.decode('utf-8', errors='replace')[-1000:]))
    return result


def java_tools():
    homes = [ROOT / '.tools/temurin8/jdk-8.0.512.9-hotspot']
    if os.environ.get('JAVA_HOME'):
        homes.append(Path(os.environ['JAVA_HOME']))
    for home in homes:
        suffix = '.exe' if os.name == 'nt' else ''
        if (home / ('bin/javac' + suffix)).exists():
            return {name: home / ('bin/' + name + suffix) for name in ('java', 'javac')}
    raise RuntimeError('JDK 8 compiler not found')


def build_agent(destination):
    destination.mkdir(parents=True, exist_ok=True)
    tools = java_tools()
    relative = 'net/bytebuddy/byte-buddy/1.10.22/byte-buddy-1.10.22.jar'
    candidates = [ROOT / '.tools/phase6-maven' / relative, Path.home() / '.m2/repository' / relative]
    buddy = next((p for p in candidates if p.exists()), None)
    if buddy is None:
        raise RuntimeError('Cached Byte Buddy 1.10.22 required; no network download performed')
    classes = destination / 'classes'
    classes.mkdir(exist_ok=True)
    run([tools['javac'], '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-cp', buddy,
         '-d', classes, ROOT / 'tests/faults/FaultAgent.java'], log=destination / 'compile.log')
    output = destination / 'stayora-fault-agent.jar'
    manifest = 'Manifest-Version: 1.0\r\nPremain-Class: com.stayora.faults.FaultAgent\r\n\r\n'
    with ZipFile(output, 'w', ZIP_DEFLATED) as archive:
        archive.writestr('META-INF/MANIFEST.MF', manifest)
        with ZipFile(buddy) as dependency:
            for name in dependency.namelist():
                if not name.endswith('/') and name != 'META-INF/MANIFEST.MF' and not name.endswith(('.SF', '.RSA', '.DSA')):
                    archive.writestr(name, dependency.read(name))
        for file in classes.rglob('*.class'):
            archive.write(file, file.relative_to(classes).as_posix())
    return output


def check_agent(destination):
    import secrets
    import socket
    agent = build_agent(destination)
    classes = destination / 'fixture-classes'
    classes.mkdir(exist_ok=True)
    tools = java_tools()
    sources = sorted((ROOT / 'tests/faults/agent-fixture').rglob('*.java'))
    run([tools['javac'], '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-cp', agent, '-d', classes, *sources],
        log=destination / 'fixture-compile.log')
    with ZipFile(ROOT / 'reserve-service/target/app.jar') as app:
        name = next(n for n in app.namelist() if n.startswith('BOOT-INF/lib/jedis-') and n.endswith('.jar'))
        jedis = destination / 'jedis.jar'
        jedis.write_bytes(app.read(name))
    with socket.socket() as server:
        server.bind(('127.0.0.1', 0))
        port = server.getsockname()[1]
    env = dict(os.environ, STAYORA_FAULT_CONTROL_TOKEN=secrets.token_hex(24))
    result = run([tools['java'], '-javaagent:%s=%s' % (agent, port), '-cp', os.pathsep.join(map(str, (classes, agent, jedis))),
                  'FaultAgentCheck', str(port)], env=env, timeout=35, log=destination / 'agent-check.log')
    passed = b'FAULT_AGENT_CHECKS=18' in result.stdout
    if not passed:
        raise RuntimeError('Agent fixture did not complete every check')
    (destination / 'agent-check.json').write_text(json.dumps({'passed': passed, 'checks': 18, 'scope': 'offline instrumentation controls; not deployed fault acceptance'}, indent=2), encoding='utf-8')
    return agent


def check_application_transforms(destination, agent):
    import secrets
    import socket
    libraries = destination / 'application-libraries'
    libraries.mkdir(exist_ok=True)
    classpath = [str(agent)]
    for service in ('user-service', 'hotel-service', 'reserve-service', 'pay-service', 'marketing-service', 'task-service'):
        classes = destination / ('application-' + service)
        classes.mkdir(exist_ok=True)
        classpath.append(str(classes))
        with ZipFile(ROOT / service / 'target/app.jar') as app:
            for name in app.namelist():
                if name.endswith('/'):
                    continue
                if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
                    target = libraries / Path(name).name
                elif name.startswith('BOOT-INF/classes/'):
                    target = classes / name[len('BOOT-INF/classes/'):]
                else:
                    continue
                # Reject archive traversal even though these are locally built jars.
                if not target.resolve().is_relative_to(destination.resolve()):
                    raise ValueError('Unexpected application jar entry')
                target.parent.mkdir(parents=True, exist_ok=True)
                data = app.read(name)
                if target.exists() and target.read_bytes() != data:
                    raise ValueError('Inconsistent packaged dependency: ' + name)
                target.write_bytes(data)
    check_classes = destination / 'load-check-classes'
    check_classes.mkdir(exist_ok=True)
    tools = java_tools()
    run([tools['javac'], '-cp', agent, '-d', check_classes, ROOT / 'tests/faults/agent-fixture/FaultAgentLoadCheck.java'],
        log=destination / 'load-check-compile.log')
    classpath.extend([str(check_classes), str(libraries / '*')])
    names = ['com.stayora.reserve.booking.' + name for name in
             ('BookingHold', 'BookingService', 'BookingPlacement', 'RoomRebuild', 'OrderLifecycle', 'OrderLocation', 'OrderArchive')]
    names += ['com.stayora.common.messaging.Outbox', 'com.stayora.common.messaging.RocketEvents',
              'com.stayora.pay.PaymentStore', 'com.stayora.pay.PaymentController', 'com.stayora.hotel.HotelCache',
              'org.springframework.jdbc.core.JdbcTemplate', 'org.apache.rocketmq.client.impl.MQClientAPIImpl']
    with socket.socket() as bound:
        bound.bind(('127.0.0.1', 0))
        port = bound.getsockname()[1]
    result = run([tools['java'], '-Xmx256m', '-javaagent:%s=%s' % (agent, port), '-cp', os.pathsep.join(classpath),
                  'FaultAgentLoadCheck', *names], timeout=45,
                 env=dict(os.environ, STAYORA_FAULT_CONTROL_TOKEN=secrets.token_hex(24)),
                 log=destination / 'real-bytecode-check.log')
    if b'PASS real application bytecode transformed' not in result.stdout:
        raise RuntimeError('Actual application class transformation check did not finish')
    (destination / 'real-bytecode-check.json').write_text(json.dumps({'passed': True, 'classes': names,
        'scope': 'actual built class transformation; middleware fault sequences still require deployed tests'}, indent=2), encoding='utf-8')
