"""Validate original Delivery reports and seal an explicit, secret-free evidence set."""
import argparse
import hashlib
import json
import re
from pathlib import Path
from uuid import UUID
from zipfile import ZIP_DEFLATED, ZipFile


FLOWS = ('cancel-refund', 'paid-checkout-fixture', 'checkout-settlement')
INPUTS = ('delivery-result.json', 'persistence-result.json',
          'persistence-before.jsonl', 'persistence-after.jsonl',
          'invariants-before-restart.tsv', 'invariants-after-restart.tsv',
          'results.log', 'build.log', 'demo-fixtures.json', 'postman-runner-image.txt',
          *('postman-' + flow + '.json' for flow in FLOWS))
INVARIANTS = {
    'overlapping_active_room_occupancies', 'active_orders_without_exact_occupancy',
    'terminal_orders_with_active_occupancy', 'invalid_order_identity_location',
    'incorrect_refund_amount', 'refunded_and_settled_same_charge',
    'invalid_settlement_order', 'locked_coupon_owner_mismatch',
    'prize_inventory_ledger_mismatch', 'cancelled_order_with_usable_prize'}


def read(path):
    data = path.read_bytes()
    return data.decode('utf-16') if data[:2] in (b'\xff\xfe', b'\xfe\xff') else data.decode('utf-8-sig')


def load(path):
    return json.loads(read(path))


def digest(data):
    return hashlib.sha256(data).hexdigest()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def validate(evidence):
    evidence = evidence.resolve()
    require(re.fullmatch(r'delivery-\d{8}-\d{6}-\d{3}', evidence.name), 'Invalid Delivery directory')
    for name in INPUTS:
        file = evidence / name
        require(file.is_file() and not file.is_symlink() and file.resolve().parent == evidence,
                'Missing or redirected evidence: ' + name)
    result = load(evidence / 'delivery-result.json')
    require(result.get('passed') is True and result.get('flowsPassed') is True
            and result.get('containersStarted') is True and result.get('cleanupExitCode') == 0,
            'Delivery, flows or final cleanup did not pass')
    require(result.get('project') == 'stayora-' + evidence.name, 'Project does not match evidence')
    runs = {}
    for flow in FLOWS:
        run = load(evidence / ('postman-' + flow + '.json'))
        executions = run.get('executions', [])
        assertions = [a for e in executions for a in e.get('assertions', [])]
        require(all(run.get(k) is True for k in ('passed', 'complete', 'fixtureValid'))
                and not run.get('failures') and not run.get('fixtureErrors')
                and executions and assertions and all(a.get('passed') is True for a in assertions),
                'Newman flow incomplete or failed: ' + flow)
        variables = run.get('variables', {})
        key = 'checkoutOrderNo' if flow == 'checkout-settlement' else 'orderNo'
        UUID(variables.get(key, ''))
        if key == 'orderNo':
            UUID(variables.get('tradeNo', ''))
            UUID(variables.get('couponCode', ''))
            require(bool(variables.get('grantNo')) and bool(variables.get('bookingKey'))
                    and isinstance(variables.get('amountMinor'), int) and variables['amountMinor'] > 0,
                    'Missing runtime booking/payment fixture: ' + flow)
        runs[flow] = {'requests': len(executions), 'assertions': len(assertions), 'variables': variables}
    cancelled = runs['cancel-refund']['variables']
    completed = runs['paid-checkout-fixture']['variables']
    require(cancelled['orderNo'] != completed['orderNo'], 'Both flows used the same order')
    require(runs['checkout-settlement']['variables']['checkoutOrderNo'] == completed['orderNo'],
            'Operator checkout used another order')
    before = (evidence / 'persistence-before.jsonl').read_bytes()
    after = (evidence / 'persistence-after.jsonl').read_bytes()
    require(before == after, 'Business records changed across recreation')
    rows = [json.loads(line) for line in read(evidence / 'persistence-before.jsonl').splitlines() if line.strip()]
    require({row[0] for row in rows} == {'order_identity', 'order', 'charge', 'refund', 'settlement', 'draw'},
            'Persistence snapshot does not include every business record kind')
    persistence = load(evidence / 'persistence-result.json')
    require(persistence.get('mode') == 'compose-down-up-preserve-volumes'
            and all(persistence.get(k) is True for k in
                    ('containerRecreated', 'sameVolumes', 'sameBusinessRecords', 'redisAofMarkerPreserved')),
            'Container recreation or persistence did not pass')
    require(bool(persistence.get('oldMysql')) and bool(persistence.get('newMysql'))
            and persistence['oldMysql'] != persistence['newMysql'], 'MySQL container was not recreated')
    require(persistence.get('recordCount') == len(rows)
            and str(persistence.get('beforeSha256', '')).lower() == digest(before)
            and str(persistence.get('afterSha256', '')).lower() == digest(after), 'Snapshot hash/count mismatch')
    for variables, outcome in [(cancelled, 'REVOKED'), (completed, 'ACTIVE')]:
        order_no, trade_no, amount = variables['orderNo'], variables['tradeNo'], variables['amountMinor']
        identity = [r for r in rows if r[0] == 'order_identity' and r[2] == order_no]
        order = [r for r in rows if r[0] == 'order' and r[2] == order_no]
        charge = [r for r in rows if r[0] == 'charge' and r[1] == trade_no and r[3] == order_no]
        refund = [r for r in rows if r[0] == 'refund' and r[2] == trade_no]
        settlement = [r for r in rows if r[0] == 'settlement' and (r[1] == order_no or r[3] == trade_no)]
        draw = [r for r in rows if r[0] == 'draw' and r[1] == order_no]
        require(len(identity) == len(order) == len(charge) == len(draw) == 1,
                'Missing or duplicate order/charge/draw')
        require(order[0][11] == charge[0][4] == amount and order[0][9] - order[0][10] == amount
                and order[0][12] == charge[0][5] == 'CNY', 'Incorrect price/currency')
        require(draw[0][-1] == outcome, 'Incorrect final draw state')
        if outcome == 'REVOKED':
            require(len(refund) == 1 and not settlement and refund[0][3] == amount
                    and refund[0][4] == 'CNY', 'Cancelled charge must have one full refund and no settlement')
        else:
            require(len(settlement) == 1 and not refund and settlement[0][1] == order_no
                    and settlement[0][3] == trade_no and settlement[0][4] == amount
                    and settlement[0][5] == 'CNY', 'Completed charge must have one settlement and no refund')
    for name in ('invariants-before-restart.tsv', 'invariants-after-restart.tsv'):
        values = [line.split() for line in read(evidence / name).splitlines() if line.strip()]
        require(len(values) == len(INVARIANTS) and {v[0] for v in values} == INVARIANTS
                and all(len(v) == 2 and v[1] == '0' for v in values), 'SQL invariant failed or missing: ' + name)
    logs = read(evidence / 'results.log').splitlines()
    require(not any(line.startswith('FAIL ') for line in logs), 'Delivery contains a failed check')
    build = read(evidence / 'build.log')
    require('BUILD SUCCESS' in build and 'BUILD FAILURE' not in build, 'Clean build did not pass')
    inputs = [{'name': name, 'bytes': (evidence / name).stat().st_size,
               'sha256': digest((evidence / name).read_bytes())} for name in INPUTS]
    return {'deliveryAccepted': True, 'rawMachineReportsVerified': True, 'wholeProjectAccepted': False,
            'project': result['project'], 'evidence': evidence.name, 'cleanupExitCode': 0,
            'passRecords': sum(line.startswith('PASS ') for line in logs),
            'flows': {name: {k: v for k, v in run.items() if k != 'variables'} for name, run in runs.items()},
            'businessRecords': len(rows), 'persistenceSha256': digest(before),
            'invariantsBeforeAndAfter': len(INVARIANTS), 'inputs': inputs}


def seal(evidence, output):
    report = validate(evidence)
    payloads = {name: (evidence / name).read_bytes() for name in INPUTS}
    require(all(digest(payloads[r['name']]) == r['sha256'] for r in report['inputs']),
            'Evidence changed while sealing')
    output.parent.mkdir(parents=True, exist_ok=True)
    # Exclusive creation prevents replacing an earlier accepted archive.
    with output.open('xb') as stream:
        with ZipFile(stream, 'w', ZIP_DEFLATED) as archive:
            for name, data in payloads.items():
                archive.writestr('evidence/' + name, data)
            archive.writestr('acceptance.json', json.dumps(report, ensure_ascii=False, indent=2) + '\n')
            archive.writestr('README.md', '# Stayora Delivery evidence\n\n'
                             'Validated original machine reports; Delivery passed. '
                             'This archive does not assert F01-F19 completion or P03/P04 current-version acceptance.\n')
    report['archive'] = output.name
    report['archiveSha256'] = digest(output.read_bytes())
    output.with_suffix('.sha256').write_text(report['archiveSha256'] + '  ' + output.name + '\n', encoding='utf-8')
    output.with_suffix('.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    result = seal(args.evidence, args.output) if args.output else validate(args.evidence)
    print(json.dumps({k: v for k, v in result.items() if k != 'inputs'}, ensure_ascii=True))
