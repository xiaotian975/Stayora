'use strict';
// Official Newman receives temporary configuration on stdin, never in arguments.
const fs = require('fs');
const path = require('path');
const safeKeys = ['orderNo', 'tradeNo', 'couponCode', 'grantNo', 'bookingKey',
  'drawResult', 'prizeCode', 'amountMinor', 'checkoutOrderNo'];
const fixtureMarker = 'STAYORA_RUNTIME_FIXTURE_V1';
const uuid = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;

function safeVariables(values) {
  const result = {};
  for (const key of safeKeys) {
    const value = values && values[key];
    if (typeof value === 'string' || (typeof value === 'number' && Number.isFinite(value))) result[key] = value;
  }
  return result;
}

function appendFixtureBridge(collection) {
  // summary.collection is the input SDK collection, not the mutated sandbox
  // scope in Newman 6.1.3. Read pm.collectionVariables INSIDE the sandbox and
  // receive this allowlisted snapshot via Newman's documented console event.
  const script = ';(function(){var fixture={};' + JSON.stringify(safeKeys) +
    '.forEach(function(key){var value=pm.collectionVariables.get(key);' +
    'if(typeof value==="string"||typeof value==="number")fixture[key]=value;});' +
    'console.log(' + JSON.stringify(fixtureMarker) + ',JSON.stringify(fixture));})();';
  function visit(items) {
    for (const item of items) {
      if (item.item) { visit(item.item); continue; }
      item.event = item.event || [];
      let event = item.event.filter(e => e.listen === 'test' && !e.disabled && !(e.script || {}).disabled).pop();
      if (!event) {
        event = {listen: 'test', script: {type: 'text/javascript', exec: []}};
        item.event.push(event);
      }
      const lines = event.script.exec || [];
      event.script.exec = (Array.isArray(lines) ? lines : [lines]).concat(script);
    }
  }
  visit(collection.item);
}

function fixtureCollector() {
  const state = {received: false, invalid: false, count: 0, variables: {}};
  return {state, accept(error, args) {
    if (!args || !Array.isArray(args.messages) || args.messages[0] !== fixtureMarker) return;
    try {
      if (error || typeof args.messages[1] !== 'string') throw new Error('fixture event');
      const values = JSON.parse(args.messages[1]);
      if (!values || Array.isArray(values) || typeof values !== 'object') throw new Error('fixture object');
      state.variables = safeVariables(values); state.received = true; state.count++;
    } catch (_) { state.invalid = true; }
  }};
}

function fixtureErrors(state, requirements) {
  if (!state || !state.received || state.invalid) return ['runtime fixture missing or invalid'];
  const values = state.variables;
  if (requirements.collection === 'operator')
    return uuid.test(values.checkoutOrderNo || '') ? [] : ['checkoutOrderNo missing or invalid'];
  const errors = [];
  for (const key of ['orderNo', 'tradeNo'])
    if (!uuid.test(values[key] || '')) errors.push(key + ' missing or invalid');
  for (const key of ['couponCode', 'grantNo', 'bookingKey'])
    if (typeof values[key] !== 'string' || !values[key]) errors.push(key + ' missing');
  if (!['PENDING_REWARD', 'NOT_WON'].includes(values.drawResult)) errors.push('drawResult missing or invalid');
  if (!Number.isSafeInteger(Number(values.amountMinor)) || Number(values.amountMinor) <= 0) errors.push('amountMinor missing or invalid');
  if (requirements.mustWin && (values.drawResult !== 'PENDING_REWARD' || !values.prizeCode)) errors.push('winning fixture missing');
  return errors;
}

function reportSummary(error, summary, requiredNames = [], runtimeFixture, requirements = {}) {
  const failures = (summary && summary.run.failures || []).map(f => ({
    item: f.source && f.source.name || '', test: f.error && f.error.test || '',
    name: f.error && f.error.name || 'Error'
  }));
  const variables = safeVariables(runtimeFixture && runtimeFixture.variables);
  const missingFixture = fixtureErrors(runtimeFixture, requirements);
  const fixtureValid = missingFixture.length === 0;
  const executions = (summary && summary.run.executions || []).map(e => ({
    name: e.item.name, status: e.response && e.response.code || null,
    assertions: (e.assertions || []).map(a => ({name: a.assertion, passed: !a.error}))
  }));
  // Never emit request/response bodies, headers, configuration or error stacks.
  const names = new Set(executions.map(e => e.name));
  const complete = requiredNames.every(name => names.has(name));
  const passed = !error && complete && fixtureValid && !failures.length && executions.length > 0 &&
    executions.every(e => e.assertions.length > 0 && e.assertions.every(a => a.passed));
  return {engine: 'newman', passed, complete, fixtureValid, fixtureErrors: missingFixture,
    fixtureSnapshots: runtimeFixture && runtimeFixture.count || 0, failures, executions, variables};
}

if (require.main === module) {
  try {
    const config = JSON.parse(fs.readFileSync(0, 'utf8'));
    if (!['stayora', 'operator'].includes(config.collection)) throw new Error('collection');
    const collection = JSON.parse(fs.readFileSync(path.join(__dirname,
      config.collection + '.postman_collection.json'), 'utf8'));
    collection.variable = collection.variable.filter(v => !(v.key in (config.variables || {})));
    for (const [key, value] of Object.entries(config.variables || {}))
      collection.variable.push({key, value: String(value), type: 'string'});
    let requiredNames = collection.item.map(i => i.name);
    if (config.collection === 'stayora' && (config.variables || {}).flowMode === 'checkout')
      requiredNames = requiredNames.slice(0, requiredNames.indexOf('Reject premature checkout') + 1);
    appendFixtureBridge(collection);
    const collector = fixtureCollector();
    require('newman').run({collection, reporters: [], delayRequest: 500,
      timeout: 240000, timeoutRequest: 10000, timeoutScript: 5000, bail: true}, (error, summary) => {
      const report = reportSummary(error, summary, requiredNames, collector.state,
        {collection: config.collection, mustWin: (config.variables || {}).drawMustWin === 'true'});
      process.stdout.write(JSON.stringify(report));
      process.exitCode = report.passed ? 0 : 1;
    }).on('console', collector.accept);
  } catch (_) {
    process.stdout.write(JSON.stringify({engine: 'newman', passed: false, failure: 'runner setup failed'}));
    process.exitCode = 1;
  }
}
module.exports = {reportSummary, appendFixtureBridge, fixtureCollector};
