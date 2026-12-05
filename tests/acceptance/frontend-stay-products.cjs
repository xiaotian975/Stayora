const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const { randomUUID } = require('node:crypto');

function page(responses) {
  const calls = [], memory = new Map(), button = {}, coupon = { value: '' };
  const sandbox = { Intl, Date, console, crypto: { randomUUID },
    document: { querySelector: selector => selector === '#confirm-booking' ? button : selector === '#coupon-code' ? coupon : {} },
    sessionStorage: { getItem: () => null },
    localStorage: { getItem: key => memory.get(key) || null, setItem: (key,value) => memory.set(key,value) },
    setTimeout: callback => { callback(); return 1; }, clearTimeout: () => {},
    fetch: async (url, options) => {
      calls.push({url, ...options});
      const result = responses.shift();
      if (result instanceof Error) throw result;
      return { ok: result.status < 400, status: result.status, json: async () => result.body };
    }
  };
  vm.createContext(sandbox);
  const source = fs.readFileSync(path.join(__dirname,'../../frontend/src/main.js'),'utf8')
    .replace(/\r?\nrender\(\);\r?\nloadHotels\(\);\s*$/, '');
  vm.runInContext(source, sandbox);
  vm.runInContext(`closeModal = () => {}; openOrder = no => { globalThis.opened = no; };
    toast = message => { globalThis.message = message; }; showModal = content => { globalThis.modal = content; };`, sandbox);
  const api = vm.runInContext('({state,selection,chooseRoom,createBooking,money})',sandbox);
  Object.assign(api.state, {token:'test',username:'demo-user-a',selectedHotel:{id:2,name:'West Lake'},
    selectedRoom:{id:202},checkIn:'2026-12-15',checkOut:'2026-12-16'});
  return {...api,calls,sandbox};
}

test('hourly form submits selected guest counts and same-day time interval', async () => {
  const p=page([{status:201,body:{orderNo:'hourly',status:'PENDING_PAYMENT',amountMinor:47925}}]);
  Object.assign(p.state,{category:'hourly',adults:1,children:1,startTime:'10:30',hours:3});
  await p.createBooking();
  const body=JSON.parse(p.calls[0].body);
  assert.deepEqual(body,{hotelId:2,roomTypeId:202,bookingType:'HOURLY',adults:1,children:1,
    checkInDate:'2026-12-15',checkOutDate:'2026-12-15',startTime:'10:30',hours:3});
  assert.equal(p.sandbox.opened,'hourly');
  assert.equal(p.state.orders.length,1);
});

test('package confirmation displays the server quote and includes guest selection', () => {
  const p=page([]); Object.assign(p.state,{category:'package',adults:2,children:2});
  p.chooseRoom({id:202,name:'Family',packageName:'Breakfast',packagePriceMinor:69900,quote:{totalMinor:139800}});
  assert.match(p.sandbox.modal,/Breakfast/); assert.match(p.sandbox.modal,/1,398/);
  assert.match(p.sandbox.modal,/2 成人 2 儿童/);
});

test('processing response is queried until one successful order is remembered', async () => {
  const p=page([{status:202,body:{status:'PROCESSING',statusUrl:'/reservation-requests/same'}},
    {status:200,body:{status:'SUCCEEDED',orderNo:'finished'}}]);
  await p.createBooking();
  assert.equal(p.calls[1].url,'/reservation-requests/same');
  assert.equal(p.sandbox.opened,'finished'); assert.equal(p.state.orders.length,1);
  assert.equal(p.state.bookingRequestKey,'');
});

test('transport retry preserves the original payload and idempotency key', async () => {
  const p=page([new TypeError('network'),{status:201,body:{orderNo:'retry',amountMinor:63900}}]);
  await p.createBooking(); const first=p.calls[0];
  Object.assign(p.state,{category:'hourly',children:3});
  await p.createBooking();
  assert.equal(p.calls[1].headers['Idempotency-Key'],first.headers['Idempotency-Key']);
  assert.equal(p.calls[1].body,first.body); assert.equal(p.state.bookingRequestBody,null);
});

test('known capacity rejection clears the request for a corrected selection', async () => {
  const p=page([{status:409,body:{code:'GUEST_CAPACITY_EXCEEDED'}}]);
  await p.createBooking(); assert.equal(p.state.bookingRequestKey,'');
  assert.equal(p.state.bookingRequestBody,null);
});

test('fractional hourly price is displayed without rounding away cents', () => {
  assert.equal(page([]).money(13225),'¥132.25');
});
