const app = document.querySelector('#app');
const state = {
  token: sessionStorage.getItem('stayora-token') || '',
  username: sessionStorage.getItem('stayora-user') || '',
  hotels: [],
  selectedHotel: null,
  roomTypes: [],
  selectedRoom: null,
  orders: JSON.parse(localStorage.getItem('stayora-orders') || '[]'),
  loading: false,
  query: '',
  checkIn: dateString(1),
  checkOut: dateString(2),
  message: '',
  sort: 'recommended',
  tagFilter: '',
  catalogError: null,
  location: { lat: 26.0745, lon: 119.2965, label: '福州中心参考位置', precise: false }
};

function dateString(offset) {
  const date = new Date();
  date.setDate(date.getDate() + offset);
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(date);
}

function escapeHtml(value = '') {
  return String(value).replace(/[&<>"']/g, (char) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  })[char]);
}

function money(minor) {
  return new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY', maximumFractionDigits: 0 })
    .format(Number(minor || 0) / 100);
}

function nights() {
  return Math.max(1, Math.round((new Date(`${state.checkOut}T00:00:00`) - new Date(`${state.checkIn}T00:00:00`)) / 86400000));
}

async function api(path, options = {}) {
  const headers = { ...(options.body ? { 'Content-Type': 'application/json' } : {}), ...options.headers };
  if (state.token) headers.Authorization = `Bearer ${state.token}`;
  const response = await fetch(path, { ...options, headers });
  const body = response.status === 204 ? null : await response.json().catch(() => null);
  if (!response.ok) {
    const error = new Error(body?.code || body?.message || `请求失败（${response.status}）`);
    error.status = response.status;
    throw error;
  }
  return body;
}

function icon(name) {
  const paths = {
    pin: '<path d="M20 10c0 5-8 12-8 12S4 15 4 10a8 8 0 1 1 16 0Z"/><circle cx="12" cy="10" r="2.5"/>',
    calendar: '<rect x="3" y="5" width="18" height="16" rx="2"/><path d="M16 3v4M8 3v4M3 10h18"/>',
    bed: '<path d="M3 18v-7a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v7M3 14h18M7 9V6a2 2 0 0 1 2-2h6a2 2 0 0 1 2 2v3"/>',
    arrow: '<path d="M5 12h14m-6-6 6 6-6 6"/>',
    close: '<path d="m18 6-12 12M6 6l12 12"/>',
    check: '<path d="m5 12 4 4L19 6"/>',
    search: '<circle cx="11" cy="11" r="7"/><path d="m20 20-4-4"/>',
    bag: '<path d="M5 8h14l1 13H4L5 8Z"/><path d="M9 8V6a3 3 0 0 1 6 0v2"/>'
  };
  return `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${paths[name]}</svg>`;
}

function render() {
  app.innerHTML = `
    <div class="utility-bar"><div class="wide utility-inner"><span>欢迎来到 Stayora 酒店预订</span><div><a href="#help">帮助中心</a><a href="#orders" id="orders-link">我的订单${state.orders.length ? ` (${state.orders.length})` : ''}</a><button id="account-button">${state.token ? `你好，${escapeHtml(state.username)}` : '登录 / 注册'}</button></div></div></div>
    <header class="site-header"><div class="wide header-inner"><a class="brand" href="#top"><span class="brand-mark">S</span><span>Stayora</span><small>酒店预订</small></a><nav class="main-nav"><button class="selected" data-category="hotel">酒店</button><button data-category="homestay">民宿</button><button data-category="hourly">钟点房</button><button data-category="package">酒店套餐</button></nav><div class="header-benefits"><span>安心预订</span><span>实时房态</span></div></div></header>
    <main class="wide page-shell" id="top">
      <div class="crumbs">首页 <span>›</span> 酒店预订</div>
      <section class="booking-box"><div class="booking-tabs"><button class="active" data-category="hotel">国内酒店</button><button data-category="overseas">海外酒店</button><button data-category="homestay">民宿公寓</button></div>
        <div class="search-fields">
          <label class="field destination-field"><small>酒店 / 标签</small><span>${icon('pin')}<input id="destination" placeholder="输入酒店名称或酒店标签" value="${escapeHtml(state.query)}" /></span></label>
          <label class="field"><small>入住日期</small><span>${icon('calendar')}<input type="date" id="checkin" value="${state.checkIn}" min="${dateString(1)}" /></span></label>
          <label class="field"><small>离店日期</small><span>${icon('calendar')}<input type="date" id="checkout" value="${state.checkOut}" min="${state.checkIn}" /></span></label>
          <label class="field guests-field"><small>房间及住客</small><span>${icon('bed')}<select id="guests" disabled><option>1间 · 2位成人</option></select></span></label>
          <button class="search-button" id="search-button">搜索酒店</button>
        </div><div class="search-hints"><span>入住时间以酒店当地时间为准</span><span id="night-count">${nights()} 晚</span></div>
        <div class="location-strip"><span class="location-pin">${icon('pin')}</span><span id="location-label">${state.location.label}</span><button id="locate-button">定位我的位置</button><small>距离为直线估算</small></div>
      </section>
      <div class="page-title-row"><div><div class="crumbs">酒店列表 <span>›</span> 全部住宿</div><h1>发现适合你的酒店</h1></div><div class="results-total" id="result-count">正在加载住宿…</div></div>
      <div class="results-layout"><aside class="filters-panel"><div class="filter-heading"><b>筛选条件</b><button id="clear-filters">重置</button></div>
        <div class="filter-group"><b>住宿类型</b><label><input type="radio" name="tag" value="" checked /> 全部住宿</label><label><input type="radio" name="tag" value="hotel" /> 酒店</label><label><input type="radio" name="tag" value="民宿" /> 民宿 / 公寓</label></div>
        <div class="filter-group"><b>入住日期</b><span class="filter-date" id="filter-date">${state.checkIn} — ${state.checkOut}</span></div>
        <div class="filter-promo"><b>预订提示</b><p>选择日期后查看可订房型。最终房态以提交订单时的实时结果为准。</p></div>
      </aside><section class="hotel-results"><div class="sort-bar"><div class="sort-options"><span class="sort-label">排序</span><button class="sort-chip ${state.sort === 'recommended' ? 'active' : ''}" data-sort="recommended" aria-pressed="${state.sort === 'recommended'}">推荐排序${state.sort === 'recommended' ? '<i>默认</i>' : ''}</button><button class="sort-chip ${state.sort === 'price' ? 'active' : ''}" data-sort="price" aria-pressed="${state.sort === 'price'}">价格优先</button><button class="sort-chip ${state.sort === 'name' ? 'active' : ''}" data-sort="name" aria-pressed="${state.sort === 'name'}">酒店名称</button></div><span class="sort-hint">${state.catalogError?.status === 401 ? '登录后显示结果，当前排序会保留' : '按所选方式排序'}</span><button class="refresh-button" id="refresh-button">重新加载</button></div><div class="hotel-list" id="hotel-grid"><div class="loading-card"><div class="spinner"></div>正在加载酒店列表…</div></div></section></div>
    </main><footer class="site-footer"><div class="wide"><b>Stayora</b><span>房态清晰，预订安心</span><span>© 2026 Stayora</span></div></footer>
    <div id="modal-root"></div><div id="toast" class="toast ${state.message ? 'show' : ''}">${escapeHtml(state.message)}</div>
  `;
  bind();
  renderHotels();
}

function bind() {
  document.querySelector('#search-button').onclick = searchHotels;
  document.querySelector('#refresh-button').onclick = () => loadHotels(state.query);
  document.querySelector('#destination').addEventListener('keydown', (event) => { if (event.key === 'Enter') searchHotels(); });
  document.querySelector('#destination').addEventListener('input', (event) => { state.query = event.target.value; });
  document.querySelector('#checkin').onchange = (event) => {
    state.checkIn = event.target.value;
    const checkOut = document.querySelector('#checkout');
    checkOut.min = state.checkIn;
    if (checkOut.value <= state.checkIn) checkOut.value = dateString(2);
    state.checkOut = checkOut.value;
  };
  document.querySelector('#checkout').onchange = (event) => { state.checkOut = event.target.value; };
  document.querySelector('#account-button').onclick = () => state.token ? showAccount() : showLogin();
  document.querySelector('#locate-button').onclick = locateMe;
  document.querySelector('#orders-link').onclick = showOrders;
  document.querySelectorAll('[name="tag"]').forEach((radio) => radio.onchange = () => { state.tagFilter = radio.value; renderHotels(); });
  document.querySelectorAll('[data-sort]').forEach((button) => button.onclick = () => { state.sort = button.dataset.sort; document.querySelectorAll('[data-sort]').forEach((item) => item.classList.toggle('active', item === button)); renderHotels(); });
  document.querySelectorAll('[data-category]').forEach((button) => button.onclick = () => selectCategory(button.dataset.category));
  document.querySelector('#clear-filters').onclick = () => { state.tagFilter = ''; state.query = ''; document.querySelector('#destination').value = ''; document.querySelector('[name="tag"][value=""]').checked = true; selectCategory('hotel'); loadHotels(); };
  document.querySelector('#checkin').onchange = () => { document.querySelector('#filter-date').textContent = `${document.querySelector('#checkin').value} — ${document.querySelector('#checkout').value}`; };
  document.querySelector('#checkout').onchange = () => { document.querySelector('#filter-date').textContent = `${document.querySelector('#checkin').value} — ${document.querySelector('#checkout').value}`; };
}

async function loadHotels(query = '') {
  const grid = document.querySelector('#hotel-grid');
  grid.innerHTML = '<div class="loading-card"><div class="spinner"></div>正在为你寻找好去处</div>';
  try {
    const catalog = await api('/hotels/search');
    const keyword = query.trim().toLocaleLowerCase('zh-CN');
    const matched = keyword ? catalog.filter((hotel) => `${hotel.name || ''} ${hotel.tags || ''}`.toLocaleLowerCase('zh-CN').includes(keyword)) : catalog;
    state.hotels = await Promise.all(matched.map(async (hotel) => {
      try { const rooms = await api(`/hotels/${hotel.id}/room-types`); return { ...hotel, rooms, priceMinor: rooms.length ? Math.min(...rooms.map((room) => Number(room.priceMinor))) : null }; }
      catch { return { ...hotel, rooms: [], priceMinor: null }; }
    }));
    state.catalogError = null;
    document.querySelector('#result-count').textContent = `${state.hotels.length} 家住宿`;
    document.querySelector('.sort-hint').textContent = '按所选方式排序';
    renderHotels();
  } catch (error) {
    showCatalogError(error);
  }
}

function showCatalogError(error) {
  state.catalogError = error;
  const grid = document.querySelector('#hotel-grid');
  if (!grid) return;
  const unauthorized = error.status === 401;
  const unavailable = error.status === 503;
  grid.innerHTML = `<div class="connection-state"><div class="connection-symbol">${icon('pin')}</div><h2>${unauthorized ? '登录后查看酒店目录' : unavailable ? '酒店服务尚未启动' : '暂时无法加载酒店'}</h2><p>${unauthorized ? '登录演示账号后，即可查看当前可预订的酒店。' : unavailable ? '前端已连接，但酒店服务 18082 没有响应。请先启动 Docker 后端服务，再重试。' : escapeHtml(error.message || '请稍后重试。')}</p><div class="connection-actions">${unauthorized ? '<button class="primary-button" id="directory-login">登录并查看</button>' : ''}<button class="outline-button" id="retry-load">重新加载</button></div></div>`;
  if (unauthorized) grid.querySelector('#directory-login').onclick = () => showLogin(() => loadHotels(state.query));
  grid.querySelector('#retry-load').onclick = () => loadHotels(state.query);
  document.querySelector('#result-count').textContent = unavailable ? '酒店服务未连接' : '请登录';
  document.querySelector('.sort-hint').textContent = unauthorized ? '登录后显示结果，当前排序会保留' : '等待酒店服务连接';
}

function locateMe() {
  if (!navigator.geolocation) return toast('当前浏览器不支持定位，请允许浏览器访问位置信息');
  const button = document.querySelector('#locate-button');
  button.disabled = true;
  button.textContent = '正在定位…';
  navigator.geolocation.getCurrentPosition((position) => {
    state.location = { lat: position.coords.latitude, lon: position.coords.longitude, label: '当前位置', precise: true };
    document.querySelector('#location-label').textContent = state.location.label;
    button.disabled = false;
    button.textContent = '更新位置';
    renderHotels();
    toast('已按当前位置更新附近酒店距离');
  }, () => {
    button.disabled = false;
    button.textContent = '重新定位';
    toast('未能获取位置，请在浏览器中允许定位，当前仍显示福州参考位置');
  }, { enableHighAccuracy: false, timeout: 10000, maximumAge: 300000 });
}

function distanceKm(lat, lon) {
  const radians = (degrees) => degrees * Math.PI / 180;
  const dLat = radians(Number(lat) - state.location.lat);
  const dLon = radians(Number(lon) - state.location.lon);
  const a = Math.sin(dLat / 2) ** 2 + Math.cos(radians(state.location.lat)) * Math.cos(radians(Number(lat))) * Math.sin(dLon / 2) ** 2;
  return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

async function searchHotels() {
  state.checkIn = document.querySelector('#checkin').value;
  state.checkOut = document.querySelector('#checkout').value;
  state.query = document.querySelector('#destination').value.trim();
  if (!state.checkIn || !state.checkOut || state.checkOut <= state.checkIn) return toast('请选择有效的入住和退房日期');
  document.querySelector('#night-count').textContent = `${nights()} 晚`;
  document.querySelector('#filter-date').textContent = `${state.checkIn} — ${state.checkOut}`;
  await loadHotels(state.query);
  document.querySelector('#hotel-grid').scrollIntoView({ behavior: 'smooth', block: 'start' });
}

function selectCategory(category) {
  if (['hourly', 'package', 'overseas'].includes(category)) {
    const names = { hourly: '钟点房', package: '酒店套餐', overseas: '海外酒店' };
    toast(`${names[category]}暂未接入 Stayora 目录和预订接口，当前可使用国内酒店预订。`);
    return;
  }
  state.category = category;
  state.tagFilter = category === 'homestay' ? '民宿' : '';
  document.querySelectorAll('[data-category]').forEach((button) => button.classList.toggle('selected', button.dataset.category === category));
  document.querySelectorAll('.booking-tabs [data-category]').forEach((button) => button.classList.toggle('active', button.dataset.category === category));
  const filter = document.querySelector(`[name="tag"][value="${state.tagFilter}"]`);
  if (filter) filter.checked = true;
  document.querySelector('.page-title-row h1').textContent = category === 'homestay' ? '发现特色民宿' : '发现适合你的酒店';
  renderHotels();
}

function renderHotels() {
  const grid = document.querySelector('#hotel-grid');
  if (!grid) return;
  if (state.catalogError) return showCatalogError(state.catalogError);
  let hotels = state.hotels.filter((hotel) => state.tagFilter !== '民宿' || (hotel.tags || '').includes('民宿'));
  hotels = hotels.map((hotel) => ({ ...hotel, distanceKm: distanceKm(hotel.latitude, hotel.longitude) }));
  if (state.sort === 'recommended') hotels.sort((a, b) => a.distanceKm - b.distanceKm);
  if (state.sort === 'price') hotels = [...hotels].sort((a, b) => (a.priceMinor ?? Number.MAX_SAFE_INTEGER) - (b.priceMinor ?? Number.MAX_SAFE_INTEGER));
  if (state.sort === 'name') hotels = [...hotels].sort((a, b) => a.name.localeCompare(b.name, 'zh-CN'));
  if (!hotels.length) {
    grid.innerHTML = `<div class="empty-state"><h3>${state.tagFilter === '民宿' ? '当前目录还没有民宿房源' : '没有符合条件的酒店'}</h3><p>${state.tagFilter === '民宿' ? 'Stayora 当前演示目录只包含酒店房型。' : '试试重置筛选条件，或修改酒店名称关键词。'}</p><button class="outline-button" id="clear-search">${state.tagFilter === '民宿' ? '返回酒店' : '重置条件'}</button></div>`;
    grid.querySelector('#clear-search').onclick = () => { state.tagFilter = ''; document.querySelector('[name="tag"][value=""]').checked = true; selectCategory('hotel'); };
    return;
  }
  const pictures = [
    'https://images.unsplash.com/photo-1566073771259-6a8506099945?auto=format&fit=crop&w=700&q=82',
    'https://images.unsplash.com/photo-1542314831-068cd1dbfeeb?auto=format&fit=crop&w=700&q=82',
    'https://images.unsplash.com/photo-1445019980597-93fa8acb246c?auto=format&fit=crop&w=700&q=82',
    'https://images.unsplash.com/photo-1511895426328-dc8714191300?auto=format&fit=crop&w=700&q=82'
  ];
  grid.innerHTML = hotels.map((hotel, index) => {
    const tags = (hotel.tags || '').split(',').map((part) => part.trim()).filter(Boolean);
    const roomCount = hotel.rooms?.length || 0;
    return `<article class="hotel-card" data-hotel="${hotel.id}"><img class="hotel-photo" src="${pictures[index % pictures.length]}" alt="${escapeHtml(hotel.name)}" loading="lazy"/><div class="hotel-copy"><div class="hotel-kicker">${tags.slice(0, 2).map((tag) => `<span>${escapeHtml(tag)}</span>`).join('') || '<span>Stayora 精选</span>'}</div><h2>${escapeHtml(hotel.name)}</h2><div class="hotel-address">${icon('pin')} <span>${tags[0] ? escapeHtml(tags[0]) : '酒店预订 · 查看可订房型'} · 距${state.location.precise ? '你' : '参考位置'} ${hotel.distanceKm < 1 ? `${Math.round(hotel.distanceKm * 1000)} 米` : `${hotel.distanceKm.toFixed(1)} 公里`}</span></div><div class="hotel-feature">${roomCount ? `可选 ${roomCount} 种房型` : '房型详情'} <span>·</span> 支持在线预订</div><div class="hotel-policy">提交订单前实时核验空房</div></div><div class="hotel-price"><small>每晚起</small><strong>${hotel.priceMinor == null ? '查看房型' : `<i>¥</i>${Math.floor(Number(hotel.priceMinor) / 100)}`}</strong><button>查看房型 ${icon('arrow')}</button></div></article>`;
  }).join('');
  grid.querySelectorAll('.hotel-card').forEach((card) => card.onclick = () => openHotel(hotels.find((hotel) => String(hotel.id) === card.dataset.hotel)));
}

async function openHotel(hotel) {
  if (!hotel) return;
  state.selectedHotel = hotel;
  state.selectedRoom = null;
  showModal(`<div class="modal-head"><div><div class="eyebrow muted">YOUR NEXT STAY</div><h2>${escapeHtml(hotel.name)}</h2></div><button class="icon-button" data-close>${icon('close')}</button></div><div class="hotel-detail-banner"><div class="detail-sun"></div><div class="detail-line"></div><span>${escapeHtml((hotel.tags || 'STAYORA SELECT').replaceAll(',', ' · '))}</span></div><div class="detail-date-row"><span>${icon('calendar')} ${state.checkIn} — ${state.checkOut} · ${nights()} 晚</span><button class="change-date" id="change-date">修改日期</button></div><div class="room-list" id="room-list"><div class="loading-inline"><div class="spinner"></div>正在查找可选房型</div></div>`);
  document.querySelector('#change-date').onclick = () => {
    const row = document.querySelector('.detail-date-row');
    row.innerHTML = `<label>入住 <input type="date" id="modal-checkin" value="${state.checkIn}" min="${dateString(1)}" /></label><label>退房 <input type="date" id="modal-checkout" value="${state.checkOut}" min="${state.checkIn}" /></label><button class="change-date" id="apply-date">更新</button>`;
    document.querySelector('#apply-date').onclick = () => {
      state.checkIn = document.querySelector('#modal-checkin').value; state.checkOut = document.querySelector('#modal-checkout').value;
      if (state.checkOut <= state.checkIn) return toast('退房日期需晚于入住日期');
      openHotel(hotel);
    };
  };
  try {
    state.roomTypes = await api(`/hotels/${hotel.id}/room-types`);
    const roomList = document.querySelector('#room-list');
    if (!state.roomTypes.length) { roomList.innerHTML = '<div class="empty-room">这家住宿暂时没有开放房型。</div>'; return; }
    const availability = await Promise.all(state.roomTypes.map(async (room) => {
      try { return await api(`/room-types/${room.id}/availability?checkInDate=${state.checkIn}&checkOutDate=${state.checkOut}`); }
      catch { return null; }
    }));
    roomList.innerHTML = state.roomTypes.map((room, index) => {
      const current = availability[index]; const count = current?.availableCount;
      return `<button class="room-option ${count === 0 ? 'unavailable' : ''}" data-room="${room.id}" ${count === 0 ? 'disabled' : ''}><span class="room-icon">${icon('bed')}</span><span class="room-desc"><b>${escapeHtml(room.name)}</b><small>${count == null ? '房态暂不可用' : count > 0 ? `连续入住可订 · 剩余 ${count} 间` : '所选日期暂无空房'}</small></span><span class="room-price"><b>${money(room.priceMinor)}</b><small> / 晚</small></span><span class="room-select">${count === 0 ? '售罄' : '选择'}</span></button>`;
    }).join('');
    roomList.querySelectorAll('.room-option:not(:disabled)').forEach((button) => button.onclick = () => chooseRoom(state.roomTypes.find((room) => String(room.id) === button.dataset.room)));
  } catch (error) { document.querySelector('#room-list').innerHTML = `<div class="empty-room">房型加载失败：${escapeHtml(error.message)}</div>`; }
}

function chooseRoom(room) {
  state.selectedRoom = room;
  if (!state.token) return showLogin(() => chooseRoom(room));
  showModal(`<div class="modal-head"><div><div class="eyebrow muted">CONFIRM YOUR STAY</div><h2>确认预订</h2></div><button class="icon-button" data-close>${icon('close')}</button></div><div class="confirm-hotel"><span class="confirm-mark">S</span><div><b>${escapeHtml(state.selectedHotel.name)}</b><small>${escapeHtml(room.name)} · ${state.checkIn} 至 ${state.checkOut}</small></div></div><div class="price-lines"><span>房费 · ${nights()} 晚</span><b>${money(room.priceMinor * nights())}</b><span>优惠券（选填）</span><input id="coupon-code" class="coupon-input" placeholder="输入优惠券代码" /><div class="price-total"><span>订单金额</span><b>${money(room.priceMinor * nights())}</b></div></div><p class="small-note">预订成功后，你可以在“我的行程”中查看订单状态。</p><button class="primary-button full" id="confirm-booking">确认并预订 ${icon('arrow')}</button>`);
  document.querySelector('#confirm-booking').onclick = createBooking;
}

async function createBooking() {
  const button = document.querySelector('#confirm-booking');
  button.disabled = true; button.innerHTML = '<span class="spinner light"></span> 正在确认房态…';
  const idempotencyKey = `web-${crypto.randomUUID()}`;
  try {
    const order = await api('/reservations', { method: 'POST', headers: { 'Idempotency-Key': idempotencyKey }, body: JSON.stringify({
      hotelId: state.selectedHotel.id, roomTypeId: state.selectedRoom.id, checkInDate: state.checkIn, checkOutDate: state.checkOut,
      ...(document.querySelector('#coupon-code').value.trim() ? { couponCode: document.querySelector('#coupon-code').value.trim() } : {})
    }) });
    if (order?.orderNo) rememberOrder(order.orderNo);
    closeModal(); toast('预订请求已提交');
    if (order?.orderNo) openOrder(order.orderNo);
  } catch (error) {
    button.disabled = false; button.innerHTML = `确认并预订 ${icon('arrow')}`;
    toast(error.message === 'NO_AVAILABILITY' ? '刚刚房态有变化，请重新选择日期' : error.message);
  }
}

function rememberOrder(orderNo) {
  if (!state.orders.includes(orderNo)) state.orders.unshift(orderNo);
  state.orders = state.orders.slice(0, 12);
  localStorage.setItem('stayora-orders', JSON.stringify(state.orders));
}

function showModal(content) {
  const root = document.querySelector('#modal-root');
  root.innerHTML = `<div class="modal-backdrop"><section class="modal-card">${content}</section></div>`;
  root.querySelector('.modal-backdrop').addEventListener('click', (event) => { if (event.target.classList.contains('modal-backdrop') || event.target.closest('[data-close]')) closeModal(); });
  document.addEventListener('keydown', escapeModal, { once: true });
}

function escapeModal(event) { if (event.key === 'Escape') closeModal(); }
function closeModal() { document.querySelector('#modal-root').innerHTML = ''; }

function showLogin(afterLogin) {
  showModal(`<div class="modal-head"><div><div class="eyebrow muted">WELCOME TO STAYORA</div><h2>登录，继续发现</h2></div><button class="icon-button" data-close>${icon('close')}</button></div><p class="login-intro">登录你的账号，保存喜欢的住宿并管理行程。</p><form id="login-form" class="login-form"><label>用户名<input name="username" autocomplete="username" placeholder="例如 demo-user-a" required /></label><label>密码<input name="password" type="password" autocomplete="current-password" placeholder="输入演示账号密码" required /></label><p class="form-error" id="login-error"></p><button class="primary-button full" type="submit">登录 Stayora ${icon('arrow')}</button></form><p class="demo-hint">演示账号：<code>demo-user-a</code> · 密码取自项目 .env 中的 STAYORA_DEMO_PASSWORD</p>`);
  document.querySelector('#login-form').onsubmit = async (event) => {
    event.preventDefault();
    const form = new FormData(event.target); const button = event.target.querySelector('button'); button.disabled = true;
    try {
      const result = await api('/auth/login', { method: 'POST', body: JSON.stringify({ username: form.get('username'), password: form.get('password') }) });
      state.token = result.accessToken; state.username = form.get('username');
      sessionStorage.setItem('stayora-token', state.token); sessionStorage.setItem('stayora-user', state.username);
      closeModal(); render(); toast('欢迎回来'); if (afterLogin) afterLogin(); else loadHotels(state.query);
    } catch { document.querySelector('#login-error').textContent = '账号或密码不正确，或服务暂不可用。'; button.disabled = false; }
  };
}

function showAccount() {
  showModal(`<div class="modal-head"><div><div class="eyebrow muted">YOUR ACCOUNT</div><h2>你好，${escapeHtml(state.username)}</h2></div><button class="icon-button" data-close>${icon('close')}</button></div><div class="account-menu"><button id="account-orders">${icon('bag')} 查看我的行程 ${icon('arrow')}</button><button id="logout-button">退出登录 ${icon('arrow')}</button></div>`);
  document.querySelector('#account-orders').onclick = showOrders;
  document.querySelector('#logout-button').onclick = () => { state.token = ''; state.username = ''; sessionStorage.removeItem('stayora-token'); sessionStorage.removeItem('stayora-user'); closeModal(); render(); toast('已退出登录'); };
}

async function showOrders() {
  if (!state.token) return showLogin(showOrders);
  showModal(`<div class="modal-head"><div><div class="eyebrow muted">YOUR JOURNEY</div><h2>我的行程</h2></div><button class="icon-button" data-close>${icon('close')}</button></div><div class="orders-list" id="orders-list"><div class="loading-inline"><div class="spinner"></div>正在整理你的行程</div></div>`);
  const list = document.querySelector('#orders-list');
  if (!state.orders.length) { list.innerHTML = '<div class="empty-orders">你的旅程从这里开始。<br/>去发现一处喜欢的住宿吧。</div>'; return; }
  const orders = await Promise.all(state.orders.map(async (no) => { try { return await api(`/orders/${encodeURIComponent(no)}`); } catch { return { orderNo: no, unavailable: true }; } }));
  list.innerHTML = orders.map((order) => order.unavailable ? `<article class="order-item"><div><b>订单 ${escapeHtml(order.orderNo)}</b><small>暂时无法读取订单详情</small></div><button class="outline-button small" data-retry="${escapeHtml(order.orderNo)}">重试</button></article>` : `<article class="order-item"><div class="order-head"><div><b>${escapeHtml(state.hotels.find((hotel) => String(hotel.id) === String(order.hotelId))?.name || `Stayora 酒店 ${order.hotelId}`)}</b><small>${escapeHtml(order.checkInDate)} — ${escapeHtml(order.checkOutDate)} · ${escapeHtml(order.orderNo)}</small></div><span class="status-pill ${order.status.toLowerCase()}">${statusLabel(order.status)}</span></div><div class="order-bottom"><span>${money(order.amountMinor)} <small>· ${escapeHtml(order.paymentStatus || '待支付')}</small></span><div>${order.status === 'PENDING_PAYMENT' ? `<button class="outline-button small" data-pay="${escapeHtml(order.orderNo)}">创建支付单</button>` : ''}${['PENDING_PAYMENT', 'PAID'].includes(order.status) ? `<button class="quiet-button" data-cancel="${escapeHtml(order.orderNo)}">取消订单</button>` : ''}</div></div></article>`).join('');
  list.querySelectorAll('[data-retry]').forEach((button) => button.onclick = showOrders);
  list.querySelectorAll('[data-pay]').forEach((button) => button.onclick = () => createPayment(button.dataset.pay));
  list.querySelectorAll('[data-cancel]').forEach((button) => button.onclick = () => cancelOrder(button.dataset.cancel));
}

function statusLabel(status) { return ({ PENDING_PAYMENT: '待支付', PAID: '已支付', COMPLETED: '已完成', CANCELLED: '已取消', CLOSED_TIMEOUT: '已关闭' })[status] || status; }

async function openOrder(no) {
  showModal(`<div class="modal-head"><div><div class="eyebrow muted">BOOKING RECEIVED</div><h2>预订已提交</h2></div><button class="icon-button" data-close>${icon('close')}</button></div><div class="success-mark">${icon('check')}</div><p class="success-copy">订单正在生成，请稍候查看最新状态。</p><div class="order-number">订单号 <b>${escapeHtml(no)}</b></div><button id="view-order" class="primary-button full">查看我的行程 ${icon('arrow')}</button>`);
  document.querySelector('#view-order').onclick = showOrders;
}

async function createPayment(no) {
  try { await api(`/orders/${encodeURIComponent(no)}/payment`, { method: 'POST' }); toast('支付单已创建；当前项目使用模拟支付，请由运营演示接口完成扣款。'); await showOrders(); }
  catch (error) { toast(error.message); }
}

async function cancelOrder(no) {
  if (!confirm('确定取消这笔订单吗？')) return;
  try { await api(`/orders/${encodeURIComponent(no)}/cancel`, { method: 'POST' }); toast('订单已取消'); await showOrders(); }
  catch (error) { toast(error.message); }
}

function toast(message) {
  const element = document.querySelector('#toast');
  if (!element) return;
  element.textContent = message; element.classList.add('show');
  clearTimeout(toast.timer); toast.timer = setTimeout(() => element.classList.remove('show'), 3200);
}

render();
loadHotels();
