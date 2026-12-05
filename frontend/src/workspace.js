const workspace = { orderCursor: null, adminTab: 'orders', adminCursor: null };
const adminApi = (service, path, options) => api(`/api/operator/${service}/${path}`, options);
const datePlus = (date, days) => { const value = new Date(`${date}T12:00:00+08:00`); value.setUTCDate(value.getUTCDate() + days); return new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Shanghai'}).format(value); };
const localDateTime = value => value ? new Date(value).toLocaleString('zh-CN',{hour12:false,timeZone:'Asia/Shanghai'}) : '—';
const actionButton = (id, label, primary=false) => `<button type="button" id="${id}" class="${primary?'primary-button':'outline-button'} small">${label}</button>`;

function workspacePanel(title, content, wide=false) {
  showModal(`<div class="modal-head"><div><div class="eyebrow muted">STAYORA</div><h2>${escapeHtml(title)}</h2></div><button class="icon-button" aria-label="关闭" data-close>${icon('close')}</button></div><div data-workspace>${content}</div>`);
  if(wide) document.querySelector('.modal-card').classList.add('workspace-wide');
  return document.querySelector('[data-workspace]');
}
function workspaceError(root,error,retry) {
  if(!root?.isConnected) return;
  root.innerHTML=`<div class="workspace-error"><p>${escapeHtml(error.status===401?'登录已过期，请重新登录':error.message || '暂时无法读取，请重试')}</p>${actionButton('workspace-retry','重新加载')}</div>`;
  root.querySelector('#workspace-retry').onclick=retry;
}
function pager(next,previous) {
  return `<div class="workspace-pager">${previous?actionButton('page-first','返回第一页'):''}${next?actionButton('page-next','下一页'):''}</div>`;
}
function badge(value) { return `<span class="status-pill">${escapeHtml(({AVAILABLE:'可使用',LOCKED:'已锁定',REDEEMED:'已使用',EXPIRED:'已过期',VERIFIED:'核验一致',REVIEW_REQUIRED:'待核实',RETRY:'稍后重试',PENDING:'待处理',SUCCESS:'成功',FAILED:'失败'})[value] || value)}</span>`; }

async function showAccount() {
  if(!state.token) return showLogin();
  try { const me=await api('/auth/me'); state.role=me.role; sessionStorage.setItem('stayora-role',state.role); }
  catch(error){ if(error.status===401) return showLogin(showAccount); return toast(error.message); }
  const root=workspacePanel(`你好，${state.username}`,`<div class="account-menu"><button id="my-trips">我的订单与行程 ${icon('arrow')}</button><button id="my-coupons">我的优惠券 ${icon('arrow')}</button>${state.role==='OPERATOR'?'<button id="my-admin">运营管理 →</button>':''}<button id="sign-out">退出登录 →</button></div>`);
  root.querySelector('#my-trips').onclick=()=>showOrders();
  root.querySelector('#my-coupons').onclick=()=>showCoupons();
  root.querySelector('#my-admin')?.addEventListener('click',()=>showAdmin());
  root.querySelector('#sign-out').onclick=()=>{state.token='';state.username='';state.role='';state.bookingRequestKey='';state.bookingRequestBody=null;['stayora-token','stayora-user','stayora-role'].forEach(key=>sessionStorage.removeItem(key));closeModal();render();loadHotels(state.query);};
}

async function showOrders(cursor=null, filter='') {
  if(!state.token)return showLogin(()=>showOrders());
  if(typeof cursor!=='string'&&typeof cursor!=='number')cursor=null;
  const root=workspacePanel('我的订单',`<div class="workspace-toolbar"><select id="order-filter" aria-label="订单状态">${['','PENDING_PAYMENT','PAID','COMPLETED','CANCELLED','CLOSED_TIMEOUT'].map(value=>`<option value="${value}" ${value===filter?'selected':''}>${value?statusLabel(value):'全部订单'}</option>`).join('')}</select>${actionButton('orders-refresh','刷新')}</div><div class="loading-inline"><span class="spinner"></span>正在读取你的订单</div>`,true);
  try {
    const params=new URLSearchParams({limit:10,status:filter});if(cursor)params.set('beforeId',cursor);
    const page=await api(`/orders?${params}`); if(!root.isConnected)return;
    root.querySelector('.loading-inline').outerHTML=`<div class="orders-list">${page.items.map(order=>`<article class="order-item"><div class="order-head"><div><b>${escapeHtml(state.hotels.find(hotel=>hotel.id===order.hotelId)?.name || `酒店 ${order.hotelId}`)}</b><small>${escapeHtml(localDateTime(order.startsAt || order.checkInDate))} — ${escapeHtml(localDateTime(order.endsAt || order.checkOutDate))}</small><small>${escapeHtml(order.orderNo)} · ${order.adults || 2} 成人 ${order.children || 0} 儿童</small></div><span class="status-pill ${order.status.toLowerCase()}">${statusLabel(order.status)}</span></div><div class="order-bottom"><span>${money(order.amountMinor)}</span><div><button class="outline-button small" data-order-detail="${order.orderNo}">订单详情</button>${!['PENDING_PAYMENT','CLOSED_TIMEOUT'].includes(order.status)?`<button class="primary-button small" data-order-draw="${order.orderNo}">抽奖 / 奖品</button>`:''}${order.status==='PENDING_PAYMENT'?`<button class="primary-button small" data-order-pay="${order.orderNo}">支付单</button>`:''}${['PENDING_PAYMENT','PAID'].includes(order.status)?`<button class="quiet-button" data-order-cancel="${order.orderNo}">取消</button>`:''}</div></div></article>`).join('') || '<div class="empty-orders">当前没有此类订单。</div>'}</div>${pager(page.nextCursor,!!cursor)}`;
    root.querySelector('#order-filter').onchange=event=>showOrders(null,event.target.value);
    root.querySelector('#orders-refresh').onclick=()=>showOrders(cursor,filter);
    root.querySelector('#page-next')?.addEventListener('click',()=>showOrders(page.nextCursor,filter));root.querySelector('#page-first')?.addEventListener('click',()=>showOrders(null,filter));
    root.querySelectorAll('[data-order-detail]').forEach(button=>button.onclick=()=>showOrderDetails(button.dataset.orderDetail));
    root.querySelectorAll('[data-order-draw]').forEach(button=>button.onclick=()=>showDraw(button.dataset.orderDraw));
    root.querySelectorAll('[data-order-pay]').forEach(button=>button.onclick=()=>showPayment(button.dataset.orderPay,true));
    root.querySelectorAll('[data-order-cancel]').forEach(button=>button.onclick=()=>cancelOrder(button.dataset.orderCancel));
  }catch(error){workspaceError(root,error,()=>showOrders(cursor,filter));}
}
async function showOrderDetails(no) {
  const root=workspacePanel('订单详情','<div class="loading-inline">正在读取…</div>');
  try {
    const order=await api(`/orders/${encodeURIComponent(no)}`);if(!root.isConnected)return;
    root.innerHTML=`<div class="detail-facts"><div><span>订单</span><b>${escapeHtml(no)}</b></div><div><span>状态</span><b>${statusLabel(order.status)}</b></div><div><span>入住</span><b>${escapeHtml(localDateTime(order.startsAt))}</b></div><div><span>退房</span><b>${escapeHtml(localDateTime(order.endsAt))}</b></div><div><span>住客</span><b>${order.adults} 成人 · ${order.children} 儿童</b></div><div><span>产品</span><b>${escapeHtml(order.packageName || ({HOURLY:'钟点房',OVERNIGHT:'过夜房'})[order.bookingType] || '酒店套餐')}</b></div>${order.packageDescription?`<p>${escapeHtml(order.packageDescription)}</p>`:''}<div><span>原价 / 优惠</span><b>${money(order.originalAmountMinor)} / ${money(order.discountMinor)}</b></div><div><span>应付</span><b>${money(order.amountMinor)}</b></div><div><span>退款 / 结算</span><b>${escapeHtml(({NONE:'无退款',PENDING:'退款处理中',REFUNDED:'已退款'})[order.refundStatus] || order.refundStatus)} / ${escapeHtml(({NONE:'未结算',PENDING:'结算处理中',SETTLED:'已结算'})[order.settlementStatus] || order.settlementStatus)}</b></div></div><div class="workspace-toolbar">${actionButton('order-back','返回订单')}${actionButton('order-refresh','刷新')}${!['PENDING_PAYMENT','CLOSED_TIMEOUT'].includes(order.status)?actionButton('order-draw','抽奖 / 奖品',true):''}</div>`;
    root.querySelector('#order-back').onclick=()=>showOrders();root.querySelector('#order-refresh').onclick=()=>showOrderDetails(no);root.querySelector('#order-draw')?.addEventListener('click',()=>showDraw(no));
  }catch(error){workspaceError(root,error,()=>showOrderDetails(no));}
}

async function showDraw(no,submit=false) {
  const root=workspacePanel('预订抽奖','<div class="loading-inline">正在确认抽奖资格…</div>');
  try {
    const result=await api(`/orders/${encodeURIComponent(no)}/draw`,{method:submit?'POST':'GET'});if(!root.isConnected)return;
    const labels={ELIGIBLE:'可以抽奖',INELIGIBLE:'当前订单不符合抽奖条件',PROCESSING:'抽奖处理中',NOT_WON:'本次未中奖',PENDING_REWARD:'已中奖，离店后生效',ACTIVE:'奖品已生效',REVOKED:'订单取消，奖品已撤销'};
    root.innerHTML=`<div class="reward-card"><div>${icon('bag')}</div><h3>${labels[result.result] || escapeHtml(result.result)}</h3>${result.prizeCode?`<b>${escapeHtml(result.prizeCode)}</b>`:''}<p>每笔已支付订单有一次抽奖机会。中奖权益在订单完成后生效。</p></div><div class="workspace-toolbar">${result.result==='ELIGIBLE'?actionButton('draw-start','开始抽奖',true):''}${actionButton('draw-refresh','刷新结果')}${actionButton('draw-back','返回订单')}</div>`;
    root.querySelector('#draw-start')?.addEventListener('click',()=>showDraw(no,true));root.querySelector('#draw-refresh').onclick=()=>showDraw(no);root.querySelector('#draw-back').onclick=()=>showOrders();
  }catch(error){if(error.status===404)error.message='订单资格仍在同步，请稍后刷新。';workspaceError(root,error,()=>showDraw(no));}
}

async function showCoupons(onChoose=null,cursor=null) {
  if(!state.token)return showLogin(()=>showCoupons(onChoose));
  const root=workspacePanel('我的优惠券','<div class="loading-inline">正在读取优惠券…</div>');
  try {
    const params=new URLSearchParams({limit:10});if(cursor)params.set('beforeId',cursor);if(onChoose&&state.selectedRoom)params.set('roomTypeId',state.selectedRoom.id);
    const page=await api(`/coupons?${params}`);if(!root.isConnected)return;
    root.innerHTML=`<div class="coupon-list">${page.items.map(coupon=>`<article class="coupon-card"><strong>${money(coupon.discountMinor)}</strong><div><b>${coupon.roomTypeId?`适用房型 ${coupon.roomTypeId}`:'通用优惠券'}</b><small>有效期至 ${escapeHtml(localDateTime(Number(coupon.expiresMs)))}</small><code>${escapeHtml(coupon.couponCode)}</code></div>${onChoose&&coupon.status==='AVAILABLE'?`<button class="primary-button small" data-coupon="${escapeHtml(coupon.couponCode)}">使用</button>`:badge(coupon.status)}</article>`).join('') || '<div class="empty-orders">暂无优惠券。</div>'}</div>${pager(page.nextCursor,!!cursor)}${onChoose?actionButton('coupon-back','返回预订'):''}`;
    root.querySelectorAll('[data-coupon]').forEach(button=>button.onclick=()=>onChoose(button.dataset.coupon));
    root.querySelector('#coupon-back')?.addEventListener('click',()=>chooseRoom(state.selectedRoom));
    root.querySelector('#page-next')?.addEventListener('click',()=>showCoupons(onChoose,page.nextCursor));root.querySelector('#page-first')?.addEventListener('click',()=>showCoupons(onChoose));
  }catch(error){workspaceError(root,error,()=>showCoupons(onChoose,cursor));}
}

async function openCalendar(roomId,from=state.checkIn) {
  if(from<dateString(0))from=dateString(0);if(from>dateString(90))from=dateString(90);
  const end=[datePlus(from,14),dateString(91)].sort()[0];
  const root=workspacePanel('每日价格与房态',`<div class="loading-inline">正在读取日历…</div>`,true);
  try {
    const calendar=await api(`/room-types/${roomId}/calendar?startDate=${from}&endDate=${end}`);if(!root.isConnected)return;
    root.innerHTML=`<p class="workspace-note">标准过夜房日历 · 酒店当地时间 · 点击可订日期设为入住日。钟点房及套餐价格以区间报价为准。</p><div class="workspace-toolbar">${actionButton('calendar-prev','前 14 天')}<b>${escapeHtml(from)} — ${escapeHtml(datePlus(end,-1))}</b>${actionButton('calendar-next','后 14 天')}</div><div class="calendar-grid">${calendar.days.map(day=>`<button data-day="${day.date}" ${day.availableCount===0?'disabled':''}><b>${escapeHtml(day.date.slice(5))}</b><strong>${money(day.priceMinor)}</strong><small>${day.availableCount>0?`剩余 ${day.availableCount} 间`:'无房'}</small></button>`).join('')}</div><p class="workspace-note">${calendar.stale?'缓存快照 · ':''}更新于 ${escapeHtml(localDateTime(calendar.asOf))}；下单时再次核验房态。</p>${actionButton('calendar-back','返回房型')}`;
    root.querySelectorAll('[data-day]').forEach(button=>button.onclick=()=>{state.checkIn=button.dataset.day;state.checkOut=datePlus(state.checkIn,1);document.querySelector('#checkin').value=state.checkIn;document.querySelector('#checkout').value=state.checkOut;updateCategoryUI();openHotel(state.selectedHotel);});
    root.querySelector('#calendar-prev').disabled=from<=dateString(0);root.querySelector('#calendar-next').disabled=end>=dateString(91);
    root.querySelector('#calendar-prev').onclick=()=>openCalendar(roomId,datePlus(from,-14));root.querySelector('#calendar-next').onclick=()=>openCalendar(roomId,end);root.querySelector('#calendar-back').onclick=()=>openHotel(state.selectedHotel);
  }catch(error){workspaceError(root,error,()=>openCalendar(roomId,from));}
}

async function showAdmin(tab=workspace.adminTab,cursor=null) {
  if(!state.token)return showLogin(()=>showAdmin(tab));
  try {const me=await api('/auth/me');if(me.role!=='OPERATOR')return toast('此入口需要运营账号');state.role=me.role;}catch(error){return toast('请使用运营账号登录');}
  workspace.adminTab=tab;
  const root=workspacePanel('运营管理',`<nav class="admin-tabs">${Object.entries({orders:'订单与离店',catalog:'酒店与房型',coupons:'优惠券发放',funds:'资金核验',tasks:'巡检记录',events:'事件与告警'}).map(([key,label])=>`<button data-admin-tab="${key}" class="${key===tab?'active':''}">${label}</button>`).join('')}</nav><div id="admin-content"><div class="loading-inline">正在读取…</div></div>`,true);
  root.querySelectorAll('[data-admin-tab]').forEach(button=>button.onclick=()=>showAdmin(button.dataset.adminTab));
  const content=root.querySelector('#admin-content');
  try {await ({orders:adminOrders,catalog:adminCatalog,coupons:adminCoupons,funds:adminFunds,tasks:adminTasks,events:adminEvents})[tab](content,cursor);}
  catch(error){workspaceError(content,error,()=>showAdmin(tab,cursor));}
}
function adminMessage(root,message) {const target=root.querySelector('[data-admin-message]');if(target)target.textContent=message;else toast(message);}
function bindForm(root,id,action) {
  root.querySelector(`#${id}`).onsubmit=async event=>{event.preventDefault();const button=event.target.querySelector('[type=submit]');button.disabled=true;
    try{await action(Object.fromEntries(new FormData(event.target)),event.target);}catch(error){adminMessage(root,error.message);}finally{if(button.isConnected)button.disabled=false;}};
}
const field=(name,label,value='',type='text',required=true)=>`<label>${label}<input name="${name}" type="${type}" value="${escapeHtml(value ?? '')}" ${required?'required':''} ${type==='number'?'step="any"':''}/></label>`;
function table(headers,rows){return `<div class="workspace-table"><table><thead><tr>${headers.map(h=>`<th>${h}</th>`).join('')}</tr></thead><tbody>${rows.join('') || `<tr><td colspan="${headers.length}">暂无记录</td></tr>`}</tbody></table></div>`;}

async function adminOrders(root,cursor) {
  const page=await adminApi('reserve',`orders?limit=10${cursor?`&beforeId=${cursor}`:''}`);if(!root.isConnected)return;
  root.innerHTML=`<form id="admin-order-search" class="admin-inline">${field('number','订单号')}<button type="submit" class="primary-button">查询订单</button></form><p data-admin-message class="workspace-note"></p>`+table(['订单','状态','金额','操作'],page.items.map(order=>`<tr><td>${escapeHtml(order.orderNo)}<small>${escapeHtml(order.checkInDate)} — ${escapeHtml(order.checkOutDate)}</small></td><td>${statusLabel(order.status)}</td><td>${money(order.amountMinor)}</td><td><button data-admin-order="${order.orderNo}">选择</button></td></tr>`))+pager(page.nextCursor,!!cursor)+`<div id="admin-order-details"></div>`;
  const lookup=async no=>{const order=await adminApi('reserve',`orders/${encodeURIComponent(no)}`);const box=root.querySelector('#admin-order-details');if(!box)return;box.innerHTML=`<div class="admin-box"><b>${escapeHtml(no)}</b><p>${statusLabel(order.status)} · ${money(order.amountMinor)} · ${order.adults} 成人 ${order.children} 儿童</p><div class="workspace-toolbar">${order.status==='PENDING_PAYMENT'?actionButton('admin-pay','创建模拟支付单'):''}${order.status==='PENDING_PAYMENT'?actionButton('admin-charge','完成模拟支付',true):''}${order.status==='PAID'?actionButton('admin-checkout','确认离店并结算',true):''}${actionButton('admin-order-reload','刷新')}</div><small>仅演示环境提供模拟扣款。离店需到达计划退房时间。</small></div>`;
    box.querySelector('#admin-order-reload').onclick=()=>lookup(no).catch(error=>adminMessage(root,error.message));
    const mutate=async(path,service)=>{try{await adminApi(service,path,{method:'POST'});adminMessage(root,'已提交，请刷新查看最新状态');await lookup(no);}catch(error){adminMessage(root,error.message);}};
    box.querySelector('#admin-pay')?.addEventListener('click',()=>mutate(`orders/${no}/payment`,'pay'));
    box.querySelector('#admin-charge')?.addEventListener('click',()=>mutate(`simulated-payments/${no}/charge`,'pay'));
    box.querySelector('#admin-checkout')?.addEventListener('click',()=>mutate(`orders/${no}/checkout`,'reserve'));
  };
  bindForm(root,'admin-order-search',async data=>lookup(data.number.trim()));root.querySelectorAll('[data-admin-order]').forEach(button=>button.onclick=()=>lookup(button.dataset.adminOrder).catch(error=>adminMessage(root,error.message)));
  root.querySelector('#page-next')?.addEventListener('click',()=>showAdmin('orders',page.nextCursor));root.querySelector('#page-first')?.addEventListener('click',()=>showAdmin('orders'));
}

async function adminCatalog(root) {
  const hotels=await adminApi('hotel','hotels');if(!root.isConnected)return;
  root.innerHTML=`<label class="admin-selector">选择酒店 <select id="admin-hotel">${hotels.map(h=>`<option value="${h.id}">${escapeHtml(h.name)} (${h.id})</option>`).join('')}</select></label><p data-admin-message class="workspace-note"></p><div id="admin-catalog-forms"></div>`;
  const load=async id=>{const hotel=hotels.find(h=>Number(h.id)===Number(id));const [types,rooms]=await Promise.all([adminApi('hotel',`hotels/${id}/room-types`),adminApi('hotel',`hotels/${id}/rooms`)]);if(!root.isConnected)return;const box=root.querySelector('#admin-catalog-forms');
    box.innerHTML=`<form id="hotel-edit" class="admin-form admin-box"><h3>酒店资料</h3>${field('name','酒店名称',hotel.name)}${field('latitude','纬度',hotel.latitude,'number')}${field('longitude','经度',hotel.longitude,'number')}${field('tags','标签（逗号分隔）',hotel.tags,'text',false)}<label><input type="checkbox" name="enabled" ${hotel.enabled?'checked':''}/>营业中</label><button type="submit" class="primary-button">保存酒店</button></form><div class="admin-box"><h3>房型价格与容量</h3><select id="admin-type">${types.map(t=>`<option value="${t.id}">${escapeHtml(t.name)} (${t.id})</option>`).join('')}</select><div id="type-form"></div></div><div class="admin-box"><h3>物理房间</h3><select id="admin-room">${rooms.map(r=>`<option value="${r.id}">${escapeHtml(r.number)} (${r.id})</option>`).join('')}</select><div id="room-form"></div></div>`;
    bindForm(root,'hotel-edit',async data=>{await adminApi('hotel',`hotels/${id}`,{method:'PUT',body:JSON.stringify({name:data.name,tags:data.tags,latitude:Number(data.latitude),longitude:Number(data.longitude),enabled:data.enabled==='on'})});adminMessage(root,'酒店资料已保存并发起同步');});
    const typeForm=typeId=>{const t=types.find(row=>Number(row.id)===Number(typeId));if(!t)return;root.querySelector('#type-form').innerHTML=`<form id="type-edit" class="admin-form">${field('name','房型名称',t.name)}${field('price','每晚价格（元）',Number(t.priceMinor)/100,'number')}${field('hourly','每小时价格（元，0 关闭）',Number(t.hourlyPriceMinor)/100,'number')}${field('package','套餐每晚价格（元，0 关闭）',Number(t.packagePriceMinor)/100,'number')}${field('capacity','最多人数',t.maxGuests,'number')}${field('packageName','套餐名称',t.packageName,'text',false)}${field('packageDescription','套餐内容',t.packageDescription,'text',false)}<label><input type="checkbox" name="enabled" ${t.enabled?'checked':''}/>开放预订</label><button class="primary-button" type="submit">保存房型</button></form>`;
      bindForm(root,'type-edit',async data=>{await adminApi('hotel',`hotels/${id}/room-types/${typeId}`,{method:'PUT',body:JSON.stringify({name:data.name,priceMinor:Math.round(Number(data.price)*100),hourlyPriceMinor:Math.round(Number(data.hourly)*100),packagePriceMinor:Math.round(Number(data.package)*100),maxGuests:Number(data.capacity),packageName:data.packageName,packageDescription:data.packageDescription,enabled:data.enabled==='on'})});adminMessage(root,'房型已保存并发起同步');});};
    const roomForm=roomId=>{const room=rooms.find(row=>Number(row.id)===Number(roomId));if(!room)return;root.querySelector('#room-form').innerHTML=`<form id="room-edit" class="admin-form">${field('number','房号',room.number)}<label><input name="enabled" type="checkbox" ${room.enabled?'checked':''}/>可用</label><button type="submit" class="primary-button">保存房间</button></form>`;bindForm(root,'room-edit',async data=>{await adminApi('hotel',`hotels/${id}/room-types/${room.roomTypeId}/rooms/${roomId}`,{method:'PUT',body:JSON.stringify({number:data.number,enabled:data.enabled==='on'})});adminMessage(root,'房间已保存并发起同步');});};
    root.querySelector('#admin-type').onchange=event=>typeForm(event.target.value);root.querySelector('#admin-room').onchange=event=>roomForm(event.target.value);if(types.length)typeForm(types[0].id);if(rooms.length)roomForm(rooms[0].id);
  };root.querySelector('#admin-hotel').onchange=event=>load(event.target.value).catch(error=>adminMessage(root,error.message));if(hotels.length)await load(hotels[0].id);
}

async function adminCoupons(root) {
  root.innerHTML=`<p data-admin-message class="workspace-note">创建券模板后，将模板编号填入发放表单。</p><div class="admin-columns"><form id="coupon-template" class="admin-form admin-box"><h3>新建优惠券模板</h3>${field('discount','优惠金额（元）','','number')}${field('hours','有效时长（小时）',24,'number')}${field('room','适用房型编号（留空通用）','','number',false)}<button type="submit" class="primary-button">创建模板</button></form><form id="coupon-grant" class="admin-form admin-box"><h3>发放优惠券</h3>${field('grant','发放编号',crypto.randomUUID())}${field('template','模板编号','','number')}${field('user','用户编号','','number')}<button type="submit" class="primary-button">确认发放</button>${actionButton('grant-status','查询发放状态')}</form></div>`;
  bindForm(root,'coupon-template',async data=>{const template=await adminApi('marketing','coupons/templates',{method:'POST',body:JSON.stringify({discountMinor:Math.round(Number(data.discount)*100),validityHours:Number(data.hours),...(data.room?{roomTypeId:Number(data.room)}:{})})});root.querySelector('[name=template]').value=template.id;adminMessage(root,`已创建模板 ${template.id}`);});
  const resultMessage=result=>adminMessage(root,result.issued?`已发放，券码：${result.coupon.couponCode}`:'发放处理中，请查询发放状态');
  bindForm(root,'coupon-grant',async data=>resultMessage(await adminApi('marketing',`coupons/grants/${encodeURIComponent(data.grant)}`,{method:'PUT',body:JSON.stringify({templateId:Number(data.template),userId:Number(data.user)})})));
  root.querySelector('#grant-status').onclick=async()=>{try{resultMessage(await adminApi('marketing',`coupons/grants/${encodeURIComponent(root.querySelector('[name=grant]').value)}`));}catch(error){adminMessage(root,error.message);}};
}
async function adminFunds(root,cursor) {
  const rows=await adminApi('reserve',`funds/audits?limit=50${cursor?`&beforeId=${cursor}`:''}`);if(!root.isConnected)return;
  root.innerHTML=`<p class="workspace-note">核对订单与渠道扣款。待核实记录会阻止离店结算；恢复真实证据并重新核验后才可解除。</p><div class="workspace-toolbar">${actionButton('funds-run','执行业务巡检',true)}${actionButton('funds-refresh','刷新')}</div><p data-admin-message class="workspace-note"></p>`+table(['订单','核验状态','原因','核验时间'],rows.map(row=>`<tr><td>${escapeHtml(row.order_no)}</td><td>${badge(row.status)}</td><td>${escapeHtml(row.reason)}</td><td>${escapeHtml(localDateTime(Number(row.checked_ms)))}</td></tr>`))+pager(rows.length===50?rows[rows.length-1].order_id:null,!!cursor);
  root.querySelector('#funds-run').onclick=async event=>{event.target.disabled=true;try{const result=await adminApi('reserve','maintenance/run',{method:'POST'});adminMessage(root,`本轮资金核验 ${result.fundsChecks} 笔，关单 ${result.closed} 笔，处理补偿 ${result.effects} 项`);}catch(error){adminMessage(root,error.message);}finally{if(event.target.isConnected)event.target.disabled=false;}};
  root.querySelector('#funds-refresh').onclick=()=>showAdmin('funds',cursor);root.querySelector('#page-next')?.addEventListener('click',()=>showAdmin('funds',rows[rows.length-1].order_id));root.querySelector('#page-first')?.addEventListener('click',()=>showAdmin('funds'));
}
async function adminTasks(root,cursor) {
  const rows=await adminApi('task',`maintenance/runs?limit=50${cursor?`&beforeId=${cursor}`:''}`);if(!root.isConnected)return;
  root.innerHTML=`<div class="workspace-toolbar">${actionButton('tasks-refresh','刷新记录')}</div>`+table(['执行时间','服务','结果','摘要'],rows.map(row=>`<tr><td>${escapeHtml(localDateTime(Number(row.created_ms)))}</td><td>${escapeHtml(row.target)}</td><td>${badge(row.state)}</td><td>${escapeHtml(row.detail)}</td></tr>`))+pager(rows.length===50?rows[rows.length-1].id:null,!!cursor);
  root.querySelector('#tasks-refresh').onclick=()=>showAdmin('tasks',cursor);root.querySelector('#page-next')?.addEventListener('click',()=>showAdmin('tasks',rows[rows.length-1].id));root.querySelector('#page-first')?.addEventListener('click',()=>showAdmin('tasks'));
}
async function adminEvents(root) {
  root.innerHTML=`<form id="event-search" class="admin-inline"><label>服务<select name="service"><option value="reserve">预订</option><option value="pay">支付</option><option value="hotel">酒店</option><option value="marketing">营销</option></select></label>${field('order','订单或业务编号')}<button type="submit" class="primary-button">查询事件与业务结果</button></form><p data-admin-message class="workspace-note"></p><div id="event-results"></div>`;
  bindForm(root,'event-search',async data=>{
    const aggregate=encodeURIComponent(data.order);
    const [events,failures,results]=await Promise.all([adminApi(data.service,`events/aggregate/${aggregate}`),adminApi(data.service,`events/failures/${aggregate}`),adminApi(data.service,`events/results/${aggregate}`)]);
    const target=root.querySelector('#event-results');
    target.innerHTML=table(['事件','类型','状态','错误与操作'],events.map(event=>`<tr><td>${escapeHtml(event.event_id)}</td><td>${escapeHtml(event.event_type)}</td><td>${escapeHtml(event.status)}</td><td>${escapeHtml(event.last_error || '')}<button data-replay="${escapeHtml(event.event_id)}">按原编号重投</button></td></tr>`))+
      `<h3>业务结果核验</h3><p class="workspace-note">自动核对目标消费组及业务结果，缺失时使用原事件编号补投。</p>${actionButton('events-reconcile','立即核验业务结果')}`+
      table(['事件 / 消费组','状态','检查次数','原因'],results.map(row=>`<tr><td>${escapeHtml(row.event_id)}<small>${escapeHtml(row.consumer_name)}</small></td><td>${badge(row.status)}</td><td>${Number(row.attempts)}</td><td>${escapeHtml(row.reason)}</td></tr>`))+
      '<h3>消费失败记录</h3>'+table(['记录'],failures.map(row=>`<tr><td>${escapeHtml(JSON.stringify(row))}</td></tr>`));
    target.querySelector('#events-reconcile').onclick=async event=>{
      event.target.disabled=true;try{const result=await adminApi(data.service,'events/reconcile',{method:'POST'});adminMessage(root,`已核验 ${result.checked} 项，确认 ${result.verified} 项，补投 ${result.replayed} 项，请重新查询结果`);}
      catch(error){adminMessage(root,error.message);}finally{if(event.target.isConnected)event.target.disabled=false;}
    };
    target.querySelectorAll('[data-replay]').forEach(button=>button.onclick=async()=>{button.disabled=true;try{await adminApi(data.service,`events/${button.dataset.replay}/replay`,{method:'POST'});adminMessage(root,'已提交重投，请稍后重新查询');}catch(error){adminMessage(root,error.message);}finally{if(button.isConnected)button.disabled=false;}});
  });
}

if(state.token && !state.role) api('/auth/me').then(me=>{state.role=me.role;sessionStorage.setItem('stayora-role',state.role);render();loadHotels(state.query);}).catch(()=>{});
