'use strict';
// Offline tests of collection control flow and reporting, NOT a Newman/API run.
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');
const {reportSummary, appendFixtureBridge, fixtureCollector} = require('./run-newman');
const collections = ['stayora', 'operator'].map(n => JSON.parse(fs.readFileSync(
  path.join(__dirname, n + '.postman_collection.json'), 'utf8')));
let checks = 0;
function execute(name, body, initial = {}, code = 200, listen = 'test') {
  const item = collections.flatMap(c => c.item).find(i => i.name === name);
  assert(item, name);
  const values = new Map(Object.entries(initial));
  const failures = []; let next = undefined;
  const pm = {
    info: {requestName: name}, response: {code, json: () => body},
    collectionVariables: {get: k => values.get(k), set: (k, v) => values.set(k, v), unset: k => values.delete(k)},
    variables: {replaceIn: () => '00000000-0000-0000-0000-000000000001'},
    execution: {setNextRequest: v => {next = v;}},
    test: (label, callback) => {try {callback();} catch (_) {failures.push(label);}},
    expect: actual => {
      const chain = {eql: expected => assert.deepStrictEqual(actual, expected),
        oneOf: expected => assert(expected.includes(actual)),
        a: expected => assert.strictEqual(typeof actual, expected)};
      chain.to = chain.be = chain; return chain;
    }
  };
  for (const event of item.event.filter(e => e.listen === listen))
    vm.runInNewContext(event.script.exec.join('\n'), {pm, Date, Number, Boolean, Error}, {timeout: 1000});
  return {values, failures, next};
}
function check(condition) {assert(condition); checks++;}
for (const collection of collections) {
  check(new Set(collection.item.map(i => i.name)).size === collection.item.length);
  for (const item of collection.item) {
    for (const event of item.event) new vm.Script(event.script.exec.join('\n'));
    check(item.event.some(e => e.listen === 'test' && e.script.exec.join('').includes('pm.test')));
  }
}
const polling = [
  ['Wait for coupon receipt', 'grantPolls', {issued: false}, {issued: true, coupon: {couponCode: 'C'}}, {couponCode: 'C'}],
  ['Wait for paid reservation', 'paidPolls', {status: 'PENDING_PAYMENT'}, {status: 'PAID', settlementStatus: 'NONE'}],
  ['Wait for terminal draw', 'drawPolls', {result: 'PROCESSING'}, {result: 'PENDING_REWARD', prizeCode: 'PRIZE'}, {drawMustWin: 'true'}],
  ['Wait for refund', 'refundPolls', {status: 'CANCELLED', refundStatus: 'PENDING'}, {status: 'CANCELLED', refundStatus: 'REFUNDED', settlementStatus: 'NONE'}],
  ['Wait for revoked reward', 'revokePolls', {result: 'PENDING_REWARD'}, {result: 'REVOKED'}, {drawResult: 'PENDING_REWARD'}],
  ['Wait for settlement', 'settledPolls', {settlementStatus: 'PENDING'}, {status: 'COMPLETED', settlementStatus: 'SETTLED', refundStatus: 'NONE'}],
  ['Wait for active reward', 'activePolls', {result: 'PENDING_REWARD'}, {result: 'ACTIVE', prizeCode: 'PRIZE'}, {expectedPrizeCode: 'PRIZE'}]
];
for (const [name, counter, pending, done, config] of polling) {
  const first = execute(name, pending, config);
  check(first.next === name && first.failures.length === 0 && first.values.get(counter) === 1);
  const exhausted = execute(name, pending, Object.assign({}, config, {[counter]: 89}));
  check(exhausted.next === undefined && exhausted.failures.length > 0);
  const complete = execute(name, done, Object.assign({}, config, {[counter]: 12}));
  check(!complete.values.has(counter) && complete.failures.length === 0);
}
check(execute('Wait for terminal draw', {result: 'NOT_WON'}, {drawMustWin: 'true', drawPolls: 89}).failures.length > 0);
check(execute('Wait for refund', {status: 'CANCELLED', refundStatus: 'REFUNDED', settlementStatus: 'SETTLED'}).failures.length > 0);
check(execute('Wait for active reward', {result: 'ACTIVE', prizeCode: 'OTHER'}, {expectedPrizeCode: 'ORIGINAL'}).failures.length > 0);
check(execute('Reject premature checkout', {}, {flowMode: 'checkout'}, 409).next === null);
check(execute('Reject premature checkout', {}, {flowMode: 'cancel'}, 409).next === undefined);
check(execute('Reject premature checkout', {}, {flowMode: 'cancel'}, 200).failures.length > 0);
const reset = execute('Sign in user', {}, {flowMode: 'cancel', demoPassword: 'local-secret', paidPolls: 89, token: 'old'}, 200, 'prerequest');
check(!reset.values.has('paidPolls') && !reset.values.has('token'));
const summary = {
  // Reproduce Newman 6.1.3: the input SDK object never received runtime setters.
  collection: {variables: {toObject: () => ({checkoutOrderNo: ''})}},
  run: {failures: [], executions: [{item: {name: 'Request'}, response: {code: 200, headers: 'SECRET_HEADER', body: 'SECRET_BODY'}, assertions: [{assertion: 'HTTP 200'}]}]}
};
const runtimeValues = new Map(Object.entries({
  orderNo: '00000000-0000-0000-0000-000000000001',
  tradeNo: '00000000-0000-0000-0000-000000000002',
  couponCode: 'COUPON', grantNo: 'GRANT', bookingKey: 'REQUEST', amountMinor: '34900',
  drawResult: 'PENDING_REWARD', prizeCode: 'PRIZE', token: 'SECRET_JWT', demoPassword: 'SECRET_PASSWORD'
}));
const bridged = {item: [{name: 'Request', event: [{listen: 'test', script: {exec: [
  "pm.collectionVariables.set('orderNo','00000000-0000-0000-0000-000000000003');"
]}}]}]};
appendFixtureBridge(bridged);
const collector = fixtureCollector();
let bridgeMessage = '';
vm.runInNewContext(bridged.item[0].event[0].script.exec.join('\n'), {
  pm: {collectionVariables: {get: key => runtimeValues.get(key), set: (key,value) => runtimeValues.set(key,value)}},
  console: {log: (...messages) => {bridgeMessage = messages.join(' '); collector.accept(null,{messages});}}
});
const reportFor = (error, value, required = []) => reportSummary(error, value, required,
  collector.state, {collection: 'stayora', mustWin: true});
const report = reportFor(null, summary);
check(report.passed && report.fixtureValid && report.variables.orderNo === '00000000-0000-0000-0000-000000000003');
check(!bridgeMessage.includes('SECRET_'));
check(collector.state.count === 1);
check(!reportSummary(null, summary, []).passed); // Static SDK variables cannot substitute for the runtime.
check(!JSON.stringify(report).includes('SECRET_'));
check(!reportFor(new Error('SECRET_PASSWORD'), summary).passed);
check(!reportFor(null, summary, ['Missing final step']).passed);
check(!reportFor(null, {collection: summary.collection, run: {failures: [], executions: []}}).passed);
const beforeNoise = JSON.stringify(collector.state);
collector.accept(null, {messages: ['unrelated log', 'SECRET_TOKEN']});
check(JSON.stringify(collector.state) === beforeNoise);
const invalidUuid = {received: true, variables: Object.assign({}, report.variables, {orderNo: 'bad'})};
check(!reportSummary(null, summary, [], invalidUuid).passed);
const missingTrade = {received: true, variables: Object.assign({}, report.variables, {tradeNo: undefined})};
check(!reportSummary(null, summary, [], missingTrade).passed);
const operatorFixture = {received: true, variables: {checkoutOrderNo: runtimeValues.get('orderNo')}};
check(reportSummary(null, summary, [], operatorFixture, {collection: 'operator'}).passed);
check(!reportSummary(null, summary, [], {received: true, variables: {}}, {collection: 'operator'}).passed);
const noWin = {received: true, variables: Object.assign({}, report.variables, {drawResult: 'NOT_WON', prizeCode: ''})};
check(!reportSummary(null, summary, [], noWin, {mustWin: true}).passed);
check(reportSummary(null, summary, [], noWin).passed);
const badEvent = fixtureCollector();
badEvent.accept(null, {messages: ['STAYORA_RUNTIME_FIXTURE_V1', '{invalid JSON']});
check(badEvent.state.invalid && !reportSummary(null, summary, [], badEvent.state).passed);
summary.run.executions[0].assertions[0].error = {message: 'SECRET_BODY'};
check(!reportFor(null, summary).passed);
check(!JSON.stringify(reportFor(null, summary)).includes('SECRET_'));
console.log(JSON.stringify({kind: 'offline collection control and redaction tests', checks, passed: true, liveNewmanExecuted: false}));
