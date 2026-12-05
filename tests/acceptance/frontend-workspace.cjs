const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');

// A small DOM adapter exercises requests, rendering and event handoffs without credentials.
function workspacePage(responses) {
  const elements=new Map(), calls=[];
  const get=selector=>{
    if(!elements.has(selector)) elements.set(selector,{innerHTML:'',outerHTML:'',value:'',isConnected:true,
      classList:{add(){},remove(){},toggle(){}},querySelector:get,querySelectorAll:()=>[],
      addEventListener(type,handler){this['on'+type]=handler;}});
    return elements.get(selector);
  };
  const sandbox={Intl,Date,URLSearchParams,console,
    FormData:class{constructor(form){return new Map(Object.entries(form.data||{}));}},
    document:{querySelector:get,querySelectorAll:()=>[],addEventListener(){}},
    sessionStorage:{getItem:()=>null,setItem(){},removeItem(){}},localStorage:{getItem:()=>null},
    setTimeout,clearTimeout,crypto:{randomUUID:()=> 'stable-id'}};
  vm.createContext(sandbox);
  vm.runInContext(fs.readFileSync(path.join(__dirname,'../../frontend/src/main.js'),'utf8')
    .replace(/\r?\nrender\(\);\r?\nloadHotels\(\);\s*$/,''),sandbox);
  // Mimic the real defer order: main binds navigation before workspace is evaluated.
  vm.runInContext('bind();',sandbox);
  sandbox.mockApi=async (url,options={})=>{calls.push({url,...options});const value=responses.shift();if(value instanceof Error)throw value;return value;};
  vm.runInContext('api=mockApi;showModal=html=>{globalThis.modal=html;};toast=message=>{globalThis.message=message;};',sandbox);
  vm.runInContext(fs.readFileSync(path.join(__dirname,'../../frontend/src/workspace.js'),'utf8'),sandbox);
  const entry=vm.runInContext('({state,showOrders,showDraw,showCoupons,openCalendar,showAdmin,datePlus})',sandbox);
  Object.assign(entry.state,{token:'test-only',role:'USER',orders:['local-only'],checkIn:'2026-12-15'});
  return {...entry,calls,sandbox,get};
}

test('initial header loads server orders even though workspace is loaded after main',async()=>{
  const p=workspacePage([{items:[],hasMore:true,nextCursor:43},{items:[],hasMore:false,nextCursor:null}]);
  let prevented=false;
  p.get('#orders-link').onclick({preventDefault(){prevented=true;}});
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(prevented,true);assert.equal(p.calls[0].url,'/orders?limit=10&status=');
  await p.get('#page-next').onclick();
  assert.equal(p.calls[1].url,'/orders?limit=10&status=&beforeId=43');
  assert.ok(p.calls.every(call=>!call.url.includes('local-only')));
});

test('draw eligibility and reward state use the marketing resource with explicit POST only on start',async()=>{
  const p=workspacePage([{result:'ELIGIBLE'},{result:'PENDING_REWARD',prizeCode:'SPA'}]);
  await p.showDraw('order-1');assert.match(p.get('[data-workspace]').innerHTML,/开始抽奖/);
  await p.get('#draw-start').onclick();
  assert.deepEqual(p.calls.map(call=>[call.url,call.method]),[['/orders/order-1/draw','GET'],['/orders/order-1/draw','POST']]);
  assert.match(p.get('[data-workspace]').innerHTML,/离店后生效/);assert.match(p.get('[data-workspace]').innerHTML,/SPA/);
});

test('coupon selection requests only the chosen room type and does not offer expired coupons',async()=>{
  const p=workspacePage([{items:[{couponCode:'expired',status:'EXPIRED',discountMinor:500,expiresMs:1}],nextCursor:null}]);
  p.state.selectedRoom={id:202};await p.showCoupons(()=>{});
  assert.equal(p.calls[0].url,'/coupons?limit=10&roomTypeId=202');
  assert.match(p.get('[data-workspace]').innerHTML,/已过期/);assert.doesNotMatch(p.get('[data-workspace]').innerHTML,/data-coupon=/);
});

test('daily calendar has real stock, disables sold-out dates, and bounds each page to fourteen days',async()=>{
  const from=new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Shanghai'}).format(new Date(Date.now()+7*86400000));
  const p=workspacePage([{days:[{date:from,priceMinor:13225,availableCount:0}],asOf:new Date().toISOString(),stale:true}]);
  await p.openCalendar(202,from);
  assert.equal(p.calls[0].url,`/room-types/202/calendar?startDate=${from}&endDate=${p.datePlus(from,14)}`);
  assert.match(p.get('[data-workspace]').innerHTML,/disabled/);assert.match(p.get('[data-workspace]').innerHTML,/132.25/);
  assert.match(p.get('[data-workspace]').innerHTML,/缓存快照/);
});

test('ordinary accounts cannot invoke operator resources from the UI',async()=>{
  const p=workspacePage([{role:'USER'}]);await p.showAdmin('funds');
  assert.deepEqual(p.calls.map(call=>call.url),['/auth/me']);assert.match(p.sandbox.message,/运营账号/);
});

test('operator funds panel shows durable anomalies and invokes authenticated maintenance',async()=>{
  const p=workspacePage([{role:'OPERATOR'},[{order_no:'audit-1',status:'REVIEW_REQUIRED',reason:'MISSING',checked_ms:1}],
    {fundsChecks:5,closed:0,effects:1}]);
  await p.showAdmin('funds');assert.match(p.get('#admin-content').innerHTML,/待核实/);
  const button=p.get('#funds-run');await button.onclick({target:button});
  assert.equal(p.calls[2].url,'/api/operator/reserve/maintenance/run');assert.equal(p.calls[2].method,'POST');assert.equal(button.disabled,false);
});

test('operator event lookup exposes missing business results and invokes the real reconcile resource',async()=>{
  const p=workspacePage([{role:'OPERATOR'},[{event_id:'original',event_type:'ORDER_PAID',status:'SENT'}],[],
    [{event_id:'original',consumer_name:'stayora-marketing-draw-orders',status:'MISSING',attempts:2,reason:'BUSINESS_RESULT_MISSING'}],
    {checked:1,verified:0,replayed:1}]);
  await p.showAdmin('events');const form=p.get('#event-search');form.data={service:'reserve',order:'my-order'};
  await form.onsubmit({preventDefault(){},target:form});
  assert.deepEqual(p.calls.slice(1).map(row=>row.url),['/api/operator/reserve/events/aggregate/my-order','/api/operator/reserve/events/failures/my-order','/api/operator/reserve/events/results/my-order']);
  assert.match(p.get('#event-results').innerHTML,/stayora-marketing-draw-orders/);
  const button=p.get('#events-reconcile');await button.onclick({target:button});
  assert.equal(p.calls[4].url,'/api/operator/reserve/events/reconcile');assert.equal(p.calls[4].method,'POST');
});
