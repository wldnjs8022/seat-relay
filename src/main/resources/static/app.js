// 화면은 규칙을 모른다. 1초마다 현황을 읽어 그리고, 버튼은 API를 부르기만 한다.
// 자동 시연도 여기 있는 봇이 같은 API를 부르는 것이다. 서버는 봇과 사람을 가르지 않는다.

const POLL_MS = 1000;
const SILENT_AFTER_MS = 5000;
const OFFERS_SHOWN = 5;
const LINE_SHOWN = 10;
const AHEAD_COUNTED = 1000; // 서버는 앞사람을 여기까지만 센다(BoardReader).
const MARGIN_MS = 1000; // 내 차례의 남은 시간은 이만큼 짧게 보여 준다. 누른 것이 서버에 닿고 차례를 기다릴 시간이다.
const DEMO_SHOW = { title: '겨울 콘서트', rows: 6, seatsPerRow: 12, closesInMinutes: 60 };
const NAMES = ['minji', 'seojun', 'haeun', 'doyun', 'jiwoo', 'yejun', 'sua', 'siwoo', 'ara', 'juwon', 'nari', 'taeo',
  'bora', 'eunho', 'dahye', 'gunwoo', 'yuna', 'hyunsu', 'sol', 'inha'];

const $ = id => document.getElementById(id);

const state = {
  showId: null,
  board: null,
  skew: 0, // DB 시각에서 브라우저 시각을 뺀 것. 남은 시간은 DB 시각으로 센다.
  seat: null, // 거쳐 간 사람들을 보고 있는 좌석
  me: null, // { userId, waitingId }
  place: null,
  servers: new Map(), // 서버 이름 → 마지막으로 답한 때
  auto: false,
  plans: new Map(), // 봇이 받은 제안 → 언제 무엇이라 답할지
};

// ---- API

async function api(method, path, { as, key, body } = {}) {
  const headers = {};
  if (as) headers['X-User-Id'] = as;
  if (key) headers['Idempotency-Key'] = key;
  if (body) headers['Content-Type'] = 'application/json';
  const response = await fetch(path, {
    method, headers, body: body && JSON.stringify(body), signal: AbortSignal.timeout(8000),
  });
  const server = response.headers.get('X-Served-By');
  if (server) state.servers.set(server, performance.now());
  const answer = await response.json().catch(() => ({}));
  if (!response.ok) {
    throw Object.assign(new Error(answer.detail ?? '서버가 답하지 못했습니다.'), { code: answer.code });
  }
  return answer;
}

const answerOffer = (assignmentId, userId, answer) =>
  api('POST', `/api/assignments/${assignmentId}/${answer}`, { as: userId });
const cancelTicket = (assignmentId, userId) => api('POST', `/api/assignments/${assignmentId}/cancel`, { as: userId });
const joinLine = (userId, key = crypto.randomUUID()) =>
  api('POST', `/api/shows/${state.showId}/waitings`, { as: userId, key });

// ---- 읽기

let polling = null;

async function poll() {
  clearTimeout(polling);
  const showId = state.showId;
  try {
    if (showId && !document.hidden) {
      const [board, place, holders] = await Promise.all([
        api('GET', `/api/shows/${showId}`),
        myPlace(state.me),
        state.seat ? api('GET', `/api/shows/${showId}/seats/${state.seat.id}/holders`) : null,
      ]);
      if (showId === state.showId) {
        state.board = board;
        state.place = place;
        state.skew = Date.parse(board.now) - Date.now();
        render(holders);
        if (state.auto) await botsAct(board);
      }
    }
  } catch {
    // 서버 하나가 죽었을 수 있다. 다음 차례에 다시 읽는다. 답한 서버 표시가 꺼지는 것으로 드러난다.
  }
  renderServers();
  clearTimeout(polling);
  polling = setTimeout(poll, POLL_MS);
}

async function myPlace(me) {
  if (!me?.waitingId) return null;
  try {
    return await api('GET', `/api/waitings/${me.waitingId}`, { as: me.userId });
  } catch (error) {
    if (error.code !== 'NOT_FOUND') throw error;
    // DB를 새로 만들면 브라우저가 기억하던 대기가 없다. 줄을 서지 않은 것으로 본다.
    me.waitingId = null;
    return null;
  }
}

const now = () => Date.now() + state.skew;

// ---- 그리기

function el(tag, props = {}, ...children) {
  const node = Object.assign(document.createElement(tag), props);
  node.append(...children);
  return node;
}

/** 바뀐 것만 고친다. 다시 그리면 누르고 있던 버튼이 사라져 클릭이 먹지 않는다. */
function renderList(list, items, keyOf, create, update = () => {}) {
  const old = new Map([...list.children].map(node => [node.dataset.key, node]));
  const next = items.map(item => {
    const key = String(keyOf(item));
    const node = old.get(key) ?? create(item);
    node.dataset.key = key;
    update(node, item);
    return node;
  });
  const kept = new Set(next);
  for (const node of [...list.children]) if (!kept.has(node)) node.remove();
  next.forEach((node, i) => {
    if (list.children[i] !== node) list.insertBefore(node, list.children[i] ?? null);
  });
}

const nothing = text => ({ nothing: text });
const isNothing = item => item.nothing !== undefined;

const lookOf = seat => seat.state === 'OFFERED' ? 'offered' : seat.state === 'EMPTY' ? 'empty' : seat.waitingId ? 'won' : 'sold';
const LOOK_NAMES = { sold: '처음 예매', offered: '제안 중', won: '이어받음', empty: '빈 좌석' };

function render(holders) {
  const { board } = state;
  $('start').hidden = true;
  $('board').hidden = false;
  renderSeats(board.seats);
  renderOffers(board.seats.filter(seat => seat.state === 'OFFERED'));
  renderPeople(board);
  renderMoves(board.moves);
  renderMe();
  if (holders) renderHolders(holders);
  tick();
}

function renderSeats(seats) {
  const grid = $('seats');
  const perRow = seats.filter(seat => seat.label[0] === seats[0].label[0]).length;
  const left = Math.ceil(perRow / 2);
  grid.style.gridTemplateColumns = `repeat(${left}, minmax(0, 1fr)) 10px repeat(${perRow - left}, minmax(0, 1fr))`;
  const counts = { sold: 0, offered: 0, won: 0, empty: 0 };
  renderList(grid, seats, seat => seat.id,
    seat => {
      const column = Number(seat.label.slice(1));
      const button = el('button', { type: 'button', onclick: () => pickSeat(seat) }, el('span', { textContent: seat.label }));
      button.style.gridColumn = column <= left ? column : column + 1;
      return button;
    },
    (button, seat) => {
      const look = lookOf(seat);
      counts[look]++;
      const caught = look === 'won' && button.dataset.look === 'offered';
      button.dataset.look = look;
      button.className = `seat ${look}${caught ? ' just-won' : ''}${state.seat?.id === seat.id ? ' selected' : ''}`;
      button.setAttribute('aria-label', `${seat.label}, ${LOOK_NAMES[look]}${seat.userId ? `, ${seat.userId}` : ''}`);
    });
  for (const [look, count] of Object.entries(counts)) $(`n-${look}`).textContent = count;
}

function renderOffers(offered) {
  const soonest = [...offered].sort((a, b) => Date.parse(a.expiresAt) - Date.parse(b.expiresAt));
  const items = soonest.slice(0, OFFERS_SHOWN);
  if (soonest.length > OFFERS_SHOWN) items.push(nothing(`그 밖에 ${soonest.length - OFFERS_SHOWN}건`));
  if (!soonest.length) items.push(nothing('취소표가 나오면 줄 맨 앞 사람에게 제안이 갑니다.'));
  renderList($('offers'), items, item => isNothing(item) ? item.nothing : item.assignmentId, item => {
    if (isNothing(item)) return el('li', { className: 'nothing', textContent: item.nothing });
    const answer = (text, word) => el('button', {
      type: 'button', textContent: text, onclick: () => act(() => answerOffer(item.assignmentId, item.userId, word)),
    });
    const row = el('li', {}, el('b', { textContent: item.label }), el('span', { className: 'who', textContent: item.userId }),
      el('time', { className: 'num' }), answer('수락', 'accept'), answer('거절', 'decline'));
    row.dataset.offeredAt = item.offeredAt;
    return row;
  }, (row, item) => {
    // 서버가 모두 멈췄다 살아나면 같은 제안의 마감이 미뤄진다.
    if (!isNothing(item)) row.dataset.expiresAt = item.expiresAt;
  });
}

function renderPeople({ line, waitingCount }) {
  $('n-waiting').textContent = `${waitingCount}명`;
  const items = line.slice(0, LINE_SHOWN);
  if (waitingCount > items.length) items.push(nothing(`그 뒤로 ${waitingCount - items.length}명`));
  if (!waitingCount) items.push(nothing('기다리는 사람이 없습니다.'));
  const mine = item => item.waitingId === state.me?.waitingId;
  renderList($('line'), items, item => isNothing(item) ? item.nothing : [item.waitingId, mine(item)].join(),
    item => isNothing(item) ? el('li', { className: 'nothing', textContent: item.nothing })
      : el('li', {}, el('b', { className: 'num' }), item.userId,
        ...(mine(item) ? [el('em', { textContent: '나' })] : [])),
    (row, item) => {
      if (!isNothing(item)) row.firstChild.textContent = `${items.indexOf(item) + 1}번째`;
    });
}

const MOVES = {
  OFFERED: move => [`${move.userId}에게 `, move.seat, ' 제안'],
  CONFIRMED: move => [`${move.userId}, `, move.seat, ' 수락'],
  DECLINED: move => [`${move.userId}, `, move.seat, ' 거절'],
  EXPIRED: move => [`${move.userId}, `, move.seat, ' 시간 초과'],
  CANCELLED: move => [`${move.userId}, `, move.seat, ' 취소'],
};
const clock = new Intl.DateTimeFormat('ko-KR', { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' });

function renderMoves(moves) {
  const items = moves.length ? moves : [nothing('아직 취소된 좌석이 없습니다.')];
  renderList($('moves'), items, item => item.nothing ?? `${item.at} ${item.seat} ${item.kind} ${item.userId}`, item => {
    if (isNothing(item)) return el('li', { className: 'nothing', textContent: item.nothing });
    const [before, seat, after] = MOVES[item.kind](item);
    return el('li', {}, el('time', { className: 'num', textContent: clock.format(new Date(item.at)) }),
      el('span', {}, before, el('b', { textContent: seat }), el('span', { className: item.kind, textContent: after })));
  });
}

const HOLDER_STATES = { OFFERED: '제안 중', CONFIRMED: '지금 주인', DECLINED: '거절', EXPIRED: '시간 초과', CANCELLED: '취소' };

function renderHolders(holders) {
  $('relay-title').replaceChildren(el('b', { textContent: state.seat.label }), ` 좌석을 거쳐 간 사람 ${holders.length}명`);
  renderList($('relay'), holders, holder => holder.assignmentId,
    holder => el('li', {}, holder.userId, el('small')),
    (row, holder) => {
      row.className = holder.status;
      row.lastChild.textContent = HOLDER_STATES[holder.status];
    });
}

function renderServers() {
  renderList($('servers'), [...state.servers.keys()].sort(), name => name, name => el('li', { textContent: name }),
    (row, name) => {
      const silent = performance.now() - state.servers.get(name) > SILENT_AFTER_MS;
      row.className = silent ? 'silent' : '';
      row.title = silent ? '답이 없습니다' : '답하고 있습니다';
    });
}

/** 내 자리. 상태가 바뀔 때만 다시 그린다. */
function renderMe() {
  const box = $('me');
  const { me, place, board } = state;
  const ticket = place?.status === 'SEATED' && board.seats.find(seat => seat.waitingId === place.waitingId && seat.state === 'TAKEN');
  const status = place?.status === 'SEATED' && !ticket ? 'LEFT' : place?.status ?? 'NONE';
  const key = [board.show.id, status, place?.ahead, place?.offer?.assignmentId, place?.offer?.expiresAt, ticket?.id].join();
  if (box.dataset.key === key) return;
  box.dataset.key = key;
  box.classList.toggle('my-turn', status === 'OFFERED');

  const say = (...parts) => el('p', {}, ...parts);
  const strong = text => el('b', { textContent: text });
  const button = (text, work, primary) =>
    el('button', { type: 'button', textContent: text, className: primary ? 'primary' : '', onclick: () => act(work) });
  const rejoin = () => join(me.userId);

  if (status === 'WAITING') {
    const ahead = place.ahead < AHEAD_COUNTED ? `${place.ahead}명` : `${AHEAD_COUNTED.toLocaleString()}명 이상`;
    box.replaceChildren(say(strong(me.userId), ' 님 앞에 ', strong(ahead), '이 있습니다.'),
      button('그만 기다리기', () => api('DELETE', `/api/waitings/${me.waitingId}`, { as: me.userId })));
  } else if (status === 'OFFERED') {
    const left = strong('');
    left.className = 'num';
    left.dataset.expiresAt = place.offer.expiresAt;
    const { seat, last } = place.offer;
    box.replaceChildren(
      say(strong(seat), ' 좌석이 왔습니다. ', left, ' 안에 답해 주세요.', last ? ' 이번에 거절하면 줄에서 빠집니다.' : ''),
      button(last ? '거절하고 나가기' : '거절', () => answerOffer(place.offer.assignmentId, me.userId, 'decline')),
      button('수락', () => answerOffer(place.offer.assignmentId, me.userId, 'accept'), true));
  } else if (status === 'SEATED') {
    box.replaceChildren(say(strong(ticket.label), ' 좌석을 이어받았습니다.'),
      button('좌석 취소', () => cancelTicket(ticket.assignmentId, me.userId)));
  } else if (status === 'LAPSED') {
    box.replaceChildren(say('시간 안에 답하지 않아 좌석이 다음 사람에게 넘어갔습니다.'), button('다시 줄 서기', rejoin, true));
  } else {
    const name = el('input', {
      name: 'user', value: me?.userId ?? 'me', maxLength: 20, required: true, pattern: '[A-Za-z0-9_\\-]+',
      title: '영문, 숫자, -, _', autocomplete: 'off', spellcheck: false,
    });
    name.setAttribute('aria-label', '내 이름');
    const form = el('form', { onsubmit: event => { event.preventDefault(); act(() => join(name.value)); } },
      name, el('button', { className: 'primary', textContent: '줄 서기' }));
    box.replaceChildren(say('직접 줄을 서 보세요. 차례가 오면 여기에 뜹니다.'), form);
  }
}

let joinKey = null;

async function join(userId) {
  // 답을 듣기 전에 다시 누르면 같은 요청이다. 처음 것을 받고 멈췄던 서버가 나중에 깨어나도 줄에 두 번 서지 않는다.
  joinKey ??= crypto.randomUUID();
  const place = await joinLine(userId, joinKey);
  joinKey = null;
  state.me = { userId, waitingId: place.waitingId };
  localStorage.setItem(`me-${state.showId}`, JSON.stringify(state.me));
}

// ---- 시간. 읽는 사이에도 흘러야 하므로 따로 그린다.

function remaining(ms) {
  if (ms <= 0) return '0:00';
  const seconds = Math.ceil(ms / 1000);
  if (seconds >= 3600) return `${Math.floor(seconds / 3600)}시간 ${Math.floor(seconds % 3600 / 60)}분`;
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}

function tick() {
  if (!state.board) return;
  const at = now();
  const share = (from, until) => Math.max(0, Math.min(1, (Date.parse(until) - at) / (Date.parse(until) - Date.parse(from))));
  state.board.seats.forEach((seat, i) => {
    if (seat.state === 'OFFERED') $('seats').children[i].style.setProperty('--left', share(seat.offeredAt, seat.expiresAt));
  });
  for (const row of $('offers').children) {
    if (!row.dataset.expiresAt) continue;
    row.style.setProperty('--left', share(row.dataset.offeredAt, row.dataset.expiresAt));
    const left = Date.parse(row.dataset.expiresAt) - at;
    row.querySelector('time').textContent = remaining(left);
  }
  for (const node of $('me').querySelectorAll('[data-expires-at]')) {
    node.textContent = remaining(Date.parse(node.dataset.expiresAt) - at - MARGIN_MS);
  }
  const close = Date.parse(state.board.show.offersCloseAt) - at;
  $('close-in').textContent = close > 0 ? remaining(close) : '지났습니다';
}
setInterval(tick, 200);

// ---- 누르기

let toastTimer;
function toast(text) {
  $('toast').textContent = text;
  $('toast').classList.add('shown');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => $('toast').classList.remove('shown'), 3200);
}

/** @param repeatable 답을 못 듣고 다시 눌러도 한 번만 처리되는 일인가 */
async function act(work, repeatable = true) {
  try {
    await work();
  } catch (error) {
    toast(error.name !== 'TimeoutError' ? error.message : repeatable
      ? '서버가 답하지 않습니다. 다시 눌러도 두 번 처리되지 않습니다.'
      : '서버가 답하지 않습니다. 현황을 보고 다시 눌러 주세요.');
  }
  poll();
}

function pickSeat(seat) {
  state.seat = { id: seat.id, label: seat.label };
  poll();
}

const pick = list => list[Math.floor(Math.random() * list.length)];
const someone = () => `${pick(NAMES)}-${Math.floor(Math.random() * 900) + 100}`;
const isMine = seat => seat.userId === state.me?.userId;

async function cancelSomeone(seats) {
  const taken = seats.filter(seat => seat.state === 'TAKEN' && !isMine(seat));
  if (!taken.length) return;
  const seat = pick(taken);
  await cancelTicket(seat.assignmentId, seat.userId);
}

$('cancel-one').onclick = () => act(() => cancelSomeone(state.board.seats), false);
$('join-ten').onclick = () => act(() => Promise.all(Array.from({ length: 10 }, () => joinLine(someone()))), false);
$('auto').onclick = () => {
  state.auto = !state.auto;
  $('auto').setAttribute('aria-pressed', state.auto);
  $('auto').textContent = state.auto ? '자동 시연 멈추기' : '자동 시연 시작';
  $('auto').classList.toggle('primary', !state.auto);
  poll();
};

// ---- 자동 시연. 봇도 화면이 부르는 것과 같은 API만 부른다.

/** 제안을 받은 봇은 한 번만 마음을 정한다. 넷 중 하나는 알림을 못 보고 시간을 넘긴다. */
function planFor(seat) {
  const dice = Math.random();
  const offeredAt = Date.parse(seat.offeredAt);
  return {
    answer: dice < 0.5 ? 'accept' : dice < 0.75 ? 'decline' : null,
    at: offeredAt + (0.2 + Math.random() * 0.6) * (Date.parse(seat.expiresAt) - offeredAt),
  };
}

async function botsAct({ seats, waitingCount }) {
  const work = [];
  const offered = seats.filter(seat => seat.state === 'OFFERED' && !isMine(seat));
  for (const seat of offered) {
    if (!state.plans.has(seat.assignmentId)) state.plans.set(seat.assignmentId, planFor(seat));
    const plan = state.plans.get(seat.assignmentId);
    if (plan.answer && plan.at <= now()) {
      work.push(answerOffer(seat.assignmentId, seat.userId, plan.answer));
      plan.answer = null;
    }
  }
  if (waitingCount < 8) work.push(...Array.from({ length: 4 }, () => joinLine(someone())));
  else if (waitingCount < 24 && Math.random() < 0.5) work.push(joinLine(someone()));
  if (offered.length < 7 && Math.random() < 0.6) work.push(cancelSomeone(seats));
  // 그 사이 시간이 지났거나 남이 먼저 눌렀으면 서버가 거절한다. 봇에게는 흔한 일이라 넘어간다.
  await Promise.allSettled(work);
}

// ---- 시작

async function openShow(showId) {
  Object.assign(state, { showId, board: null, place: null, seat: null });
  state.me = JSON.parse(localStorage.getItem(`me-${showId}`));
  history.replaceState(null, '', `#${showId}`);
  $('relay-title').textContent = '좌석을 누르면 거쳐 간 사람들이 보입니다';
  $('relay').replaceChildren();
  $('shows').value = showId;
  await poll();
}

async function loadShows(preferred) {
  const shows = await api('GET', '/api/shows');
  $('shows').replaceChildren(
    ...shows.map(show => el('option', { value: show.id, textContent: `${show.title} #${show.id}` })),
    el('option', { value: 'new', textContent: '새 시연 공연 만들기' }));
  if (!shows.length) {
    $('start').hidden = false;
    $('shows').parentElement.hidden = true;
    return;
  }
  $('shows').parentElement.hidden = false;
  await openShow(shows.find(show => show.id === preferred)?.id ?? shows[0].id);
}

async function createShow() {
  const show = await api('POST', '/api/shows', { body: DEMO_SHOW });
  await loadShows(show.id);
}

$('create').onclick = () => act(createShow, false);
$('shows').onchange = event => event.target.value === 'new' ? act(createShow, false) : openShow(Number(event.target.value));
document.addEventListener('visibilitychange', () => document.hidden || poll());

loadShows(Number(location.hash.slice(1))).catch(() => toast('서버에 닿지 않습니다. 켜져 있는지 확인해 주세요.'));
