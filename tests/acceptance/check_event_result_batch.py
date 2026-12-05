"""Compile and execute the actual MySQL checker with the verified application libraries; no downloads."""
import datetime,json,os,subprocess,zipfile
from pathlib import Path
from fault_support import ROOT,java_tools,run

def main():
    stamp=datetime.datetime.now().strftime('%Y%m%d-%H%M%S-%f')
    work=ROOT/'.tools'/('event-result-mysql-'+stamp);libraries=work/'lib';classes=work/'classes'
    libraries.mkdir(parents=True);classes.mkdir()
    with zipfile.ZipFile(ROOT/'reserve-service/target/app.jar') as archive:
        for name in archive.namelist():
            if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
                (libraries/Path(name).name).write_bytes(archive.read(name))
    java=java_tools();classpath=str(libraries/'*')
    run([java['javac'],'-encoding','UTF-8','-cp',classpath,'-d',classes,ROOT/'tests/acceptance/EventResultBatchCheck.java'],log=work/'compile.log')
    inspection=json.loads(subprocess.check_output(['docker','--context','default','inspect','stayora-mysql-1']))[0]
    environment=dict(value.split('=',1) for value in inspection['Config']['Env'] if '=' in value)
    mapping=subprocess.check_output(['docker','--context','default','port','stayora-mysql-1','3306/tcp'],text=True).splitlines()[0]
    port=int(mapping.rsplit(':',1)[1]);report=ROOT/'evidence/five-items-20261204/event-batch-mysql.json'
    configuration={'url':'jdbc:mysql://127.0.0.1:%s/reserve_db?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC'%port,
                   'password':environment['MYSQL_ROOT_PASSWORD'],'report':str(report)}
    run([java['java'],'-cp',str(classes)+os.pathsep+classpath,'com.stayora.common.messaging.EventResultBatchCheck'],
        stdin=json.dumps(configuration).encode(),timeout=60,log=work/'run.log')
    result=json.loads(report.read_text(encoding='utf-8'))
    if not result['passed']:raise AssertionError('Actual MySQL batching check did not pass')
    print(json.dumps({'passed':True,'checks':len(result['checks']),'ledgerWritesPerHundred':result['firstLedgerWrites'],'report':str(report)}))

if __name__=='__main__':main()
