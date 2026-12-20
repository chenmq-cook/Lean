'use strict'
// Realtime-sync chain test: real local backend (loopback, isolated account)
// + real sync-online transport (injected loopback wire + SSE) + real
// sync-session + real preload.js trigger mapping + real renderer/account.js
// on a stub DOM. Peer device = second real session, same account.
// Stages logged: auto-upload / SSE signal / peer pull / UI apply.
const assert = require('node:assert/strict')
const fs = require('node:fs'), os = require('node:os'), path = require('node:path')
const http = require('node:http')
const {createHash, randomUUID} = require('node:crypto')
const {spawn} = require('node:child_process')
const Module = require('node:module')
const vm = require('node:vm')

const APP = process.env.LEAN_WINDOWS_APP || path.join(__dirname, '..', 'windows')
const BACKEND = process.env.LEAN_BACKEND ||
  path.join(__dirname, '..', '..', 'lean-handover', 'src',
    'Lean-1.5.29-final-source', 'backend-work', 'r1_meal_delete.py')
const {create: online} = require(path.join(APP, 'main/sync-online.js'))
const {ledger, session, SyncError} = require(path.join(APP, 'main/sync-session.js'))
const intentBook = require(path.join(APP, 'main/sync-intent-book.js'))
const core = require(path.join(APP, 'renderer/lean-sync-core.js'))
const events = require(path.join(APP, 'main/sync-events.js'))

const DATE = '2026-12-18'
const id = n => '50505050-5050-4050-8050-' + String(n).padStart(12, '0')
const meal = (n, kcal = 100) => ({id: id(n), name: 'meal ' + n, date: DATE, kcal, meal: 'lunch'})
const exercise = (n, kcal = 50) => ({id: id(n), name: 'run ' + n, date: DATE, kcal, minutes: 10})
const food = (n, k = 11) => ({id: id(n), n: 'template ' + n, k})
const baseData = () => ({version: 3, meals: [meal(3)], exercises: [exercise(1)],
  weights: [{id: id(2), date: DATE, kg: 70}], customFoods: [food(4)],
  customExercises: [], feed: [], favorites: []})
const clone = x => structuredClone(x)
const sleep = ms => new Promise(r => setTimeout(r, ms))
const log = (...a) => console.log('[stage]', ...a)
let failures = 0
async function check(name, fn) {
  try { await fn(); console.log('PASS', name) }
  catch (e) { failures++; console.log('FAIL', name, '-', e.message) }
}
async function waitFor(name, fn, timeout = 8000) {
  const t0 = Date.now()
  for (;;) {
    const v = fn()
    if (v) { log(name, 'after', Date.now() - t0, 'ms'); return v }
    if (Date.now() - t0 > timeout) throw Error('timeout waiting: ' + name)
    await sleep(50)
  }
}

const usePipe = !!process.env.LEAN_TEST_PIPE
let pipe
function wire(port) {
  const origin = 'http://127.0.0.1:' + port
  return async (method, p, token, data, signal) => {
    const r = usePipe ? await pipe.request(method, p, token, data, signal) : await fetch(origin + p, {method, signal, redirect: 'error',
      headers: {...(token ? {authorization: 'Bearer ' + token} : {}),
        ...(data ? {'content-type': 'application/json'} : {})},
      ...(data ? {body: JSON.stringify(data)} : {})})
    const text = await r.text()
    let j; try { j = JSON.parse(text) } catch { j = {} }
    if (!r.ok) {
      const e = Object.assign(Error(j.error || 'http ' + r.status), j,
        {status: r.status, kind: j.error || 'http'})
      if (j.error === 'stale base_revision') e.kind = 'stale_write'
      throw e
    }
    return j
  }
}
// SSE over loopback using the real sync-events parser.
function sseOpen(port) {
  if (usePipe) return ({token, since, signal, onReady, onOpen, onRevision}) => {
    let ready = false
    const consume = events.parser(onRevision, () => { if (!ready) { ready = true; onReady() } })
    onOpen?.()
    return pipe.request('GET', '/api/events?since_revision=' + since, token, null, signal, consume)
  }
  return ({token, since, signal, onReady, onOpen = () => {}, onRevision}) =>
    new Promise((resolve, reject) => {
      const req = http.get({host: '127.0.0.1', port,
        path: '/api/events?since_revision=' + since,
        headers: {Authorization: 'Bearer ' + token, Accept: 'text/event-stream'}}, res => {
        if (res.statusCode !== 200) { res.resume(); return reject(Object.assign(Error('sse'), {kind: 'network', status: res.statusCode})) }
        let ready = false
        const consume = events.parser(onRevision, () => { if (!ready) { ready = true; onReady() } })
        onOpen()
        res.on('data', b => { try { consume(b) } catch (e) { req.destroy(); reject(e) } })
        res.on('end', () => reject(Object.assign(Error('sse end'), {kind: 'network'})))
        res.on('error', () => reject(Object.assign(Error('sse err'), {kind: 'network'})))
      })
      req.on('error', () => reject(Object.assign(Error('sse req'), {kind: 'network'})))
      signal.addEventListener('abort', () => { req.destroy(); resolve() }, {once: true})
    })
}

function makeDevice(port, initial, meta) {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'lean-rt-'))
  const store = ledger(path.join(home, 'state'))
  const file = path.join(home, 'data.json')
  let gen = 0, archive = 0
  const write = data => {
    const tmp = file + '.' + randomUUID()
    fs.writeFileSync(tmp, JSON.stringify(data), {flag: 'wx'})
    fs.renameSync(tmp, file); gen++
  }
  write(initial)
  const book = {
    read() { return this.readJournal().data },
    readJournal() { return intentBook.split(JSON.parse(fs.readFileSync(file))) },
    generation() { return gen },
    backup(d) { fs.writeFileSync(path.join(home, 'backup-' + (++archive)), JSON.stringify(d), {flag: 'wx'}) },
    apply(d, intents = []) { write(intentBook.sealed(d, intents)) },
    applySettings(d, intents) { this.apply(d, intents) },
    reopen() { return this.readJournal().data }
  }
  if (meta) store.write(meta)
  const signals = []
  const request = wire(port)
  const api = online({request: async (...args) => {
    if (device.interruptSettings && args[0] === 'PATCH') device.disconnected = true
    if (device.disconnected) throw Object.assign(Error('connection lost'), {kind: 'network'})
    const response=await request(...args)
    if(['POST','PUT','PATCH'].includes(args[0])&&args[1].startsWith('/api/data'))
      device.ackAt=performance.now()
    return response
  }, eventsOpen: sseOpen(port)})
  const cli = session({core, store, book, api,
    settingsOutbox: require(path.join(APP, 'main/settings-journal.js')).store(path.join(home, 'settings')),
    drafts: require(path.join(APP, 'main/conflict-draft.js')).store(home),
    onSignal: v => { signals.push(v); device.onSignal?.(v) }})
  const device = {home, store, book, write, cli, signals, onSignal: null,
    remove: () => fs.rmSync(home, {recursive: true, force: true})}
  return device
}
async function settle(cli, ticket) {
  if (ticket.applyId) return cli.invoke('apply', ticket.applyId)
  if (!ticket.id || ticket.summary?.blocked) return ticket
  const c = await cli.invoke('confirm', ticket.id)
  return c.applyId ? cli.invoke('apply', c.applyId) : c
}
async function applyChoice(R, side) {
  for (let attempt = 0; attempt < 6; attempt++) {
    await waitFor('scoped choice presented', () =>
      R.conflict.view?.id && R.conflict.view.items.some(i => i.canChoose && i.scoped && i.allowed?.includes(side)))
    const view = R.conflict.view
    await sleep(350)
    if (R.conflict.view?.id !== view.id) continue
    const item = view.items.find(i => i.canChoose && i.scoped && i.allowed?.includes(side))
    try { return await R.conflict.args.onApply({id: view.id, choices: {[item.key]: side}}) }
    catch (e) { if (!/重新核对/.test(e.message)) throw e }
  }
  throw Error('choice never applied')
}
async function peerSync(peer) {
  // Mirror the renderer: record-lane work goes through inbound-records,
  // the remainder through ordinary preview/confirm/apply.
  let r = await peer.cli.invoke('preview')
  if (r.summary?.recordLane && !r.summary.blocked) {
    if (r.id) await peer.cli.invoke('cancel')
    await peer.cli.invoke('preview', 'inbound-records')
    r = await peer.cli.invoke('preview')
  }
  return settle(peer.cli, r)
}

// ---- stub DOM + real preload + real account.js ----
function stubEl() {
  const el = {hidden: false, textContent: '', value: '', disabled: false,
    dataset: {}, children: [], style: {},
    classList: {toggle() {}, add() {}, remove() {}, contains: () => false},
    setAttribute() {}, getAttribute: () => null,
    replaceChildren(...c) { el.children = c },
    append(...c) { el.children.push(...c) },
    querySelectorAll: () => [], querySelector: () => null,
    addEventListener() {}, focus() {}, click() { el.onclick?.() }}
  return el
}
function mountRenderer(device) {
  const els = new Map()
  const el = name => { if (!els.has(name)) els.set(name, stubEl()); return els.get(name) }
  el('syncDevicePanel').hidden = true
  el('syncBadge').textContent = '同步状态'
  const intervals = [], listeners = {}
  const documentStub = {
    hidden: false, activeElement: null,
    getElementById: name => el(name),
    querySelector: sel => sel === '.app' ? el('app') : null,
    querySelectorAll: () => [],
    addEventListener: (t, fn) => { (listeners[t] ||= []).push(fn) },
    createElement: () => stubEl()
  }
  // Real preload.js with a mocked electron bridge routing to the session,
  // mirroring sync-ipc's {ok, ...result, ...status} envelope.
  let exposed = null, signalHandler = null
  const ipcRenderer = {
    invoke: async (channel, arg) => {
      const name = channel.replace('lean-sync:', '')
      try {
        const result = await device.cli.invoke(name, arg)
        return {ok: true, ...result, ...device.cli.status()}
      } catch (e) {
        return {ok: false, ...device.cli.status(),
          message: e instanceof SyncError ? e.message : '同步已暂停，请重新预览。'}
      }
    },
    on: (channel, fn) => { if (channel === 'lean-sync:signal') signalHandler = fn },
    removeListener: () => { signalHandler = null }
  }
  const origLoad = Module._load
  Module._load = function (req, ...rest) {
    if (req === 'electron') return {contextBridge: {exposeInMainWorld: (k, v) => { exposed = v }}, ipcRenderer}
    return origLoad.call(this, req, ...rest)
  }
  try {
    delete require.cache[require.resolve(path.join(APP, 'preload.js'))]
    require(path.join(APP, 'preload.js'))
  } finally { Module._load = origLoad }
  device.onSignal = v => signalHandler?.(null, v)

  const conflictMounts = []
  const windowStub = {
    lean: exposed,
    LeanAccountUI: {attachPanel() {}},
    LeanConflictUI: {mount(args) {
      const m = {args, view: null,
        render(r) { m.view = r }, forget() { m.view = null },
        stale() {}, note() {}, dirty: () => false, canReceive: () => true}
      conflictMounts.push(m); return m
    }},
    addEventListener: (t, fn) => { (listeners[t] ||= []).push(fn) },
    dispatchEvent() {}
  }
  const sandbox = {window: windowStub, document: documentStub, console,
    performance, setTimeout, clearTimeout, queueMicrotask,
    setInterval: (fn, ms) => { intervals.push({fn, ms}); return intervals.length },
    clearInterval() {}, MutationObserver: class { observe() {} },
    sessionStorage: {getItem: () => null, setItem() {}, removeItem() {}},
    Event: class {}}
  sandbox.globalThis = sandbox
  vm.createContext(sandbox)
  vm.runInContext(fs.readFileSync(path.join(APP, 'renderer/account.js'), 'utf8'), sandbox)
  const ui = {data: null, refreshes: 0, reloads: 0}
  const life = {
    isSaved: () => true, writing: () => false, flush: async () => true,
    async refresh() { ui.refreshes++; ui.data = clone(device.book.read());ui.appliedAt=performance.now() },
    reload() { ui.reloads++ }, enter() {}, route() {}
  }
  windowStub.LeanAccount.init(life)
  return {els, el, intervals, listeners, document: documentStub,
    account: windowStub.LeanAccount, conflict: conflictMounts[0], ui, life}
}

async function main() {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'lean-rt-backend-'))
  const seedFile = path.join(tmp, 'seed.json')
  const creds = {username: 'person_a', password: 'synthetic-pass-1', device_name: 'win-a'}
  fs.writeFileSync(seedFile, JSON.stringify(
    {username: creds.username, password: creds.password, revision: 7, data: baseData()}))
  let backend, port
  async function start(seed) {
    const env = {...process.env, LEAN_STATE_DIR: path.join(tmp, 'state'),
      LEAN_BACKEND: BACKEND, LEAN_SSE_HEARTBEAT: '0.5', LEAN_PORT: String(port || 0)}
    if (usePipe) {
      pipe = backend = await require('./pipe-http.js')(seed, env)
      return
    }
    backend = spawn('python3', [path.join(__dirname, 'local-backend.py'), seed],
      {env, stdio: ['ignore', 'pipe', 'inherit']})
    port = await new Promise((resolve, reject) => {
      let buf = ''
      backend.stdout.on('data', d => { buf += d; const m = buf.match(/PORT (\d+)/); if (m) resolve(+m[1]) })
      backend.on('exit', c => reject(Error('backend exit ' + c)))
      setTimeout(() => reject(Error('backend start timeout')), 10000).unref()
    })
  }
  await start(seedFile)
  log('local backend', usePipe ? 'stdio' : port)
  const request = wire(port)
  // Discover owner id, seed both devices' sync meta at revision 7.
  const probeApi = online({request, eventsOpen: null})
  const who = await probeApi.login(creds)
  const ownerKey = createHash('sha256')
    .update('lean-sync/stable-owner-v1/' + who.accountId).digest('hex')
  await probeApi.revoke(who.token)
  const meta = () => ({owner: ownerKey, restoreEpoch: 'rt-epoch-123456789', base: baseData(), revision: 7})
  const A = makeDevice(port, baseData(), meta())
  const B = makeDevice(port, baseData(), meta())
  const R = mountRenderer(A)
  const probe = await request('POST', '/api/auth/login', null,
    {...creds, device_name: 'probe'})
  const cloud = async () => request('GET', '/api/data', probe.session_token)
  try {
    // Login through the real renderer form handler; login act auto-syncs.
    R.el('syncUsername').value = creds.username
    R.el('syncPassword').value = creds.password
    R.el('syncDevice').value = 'win-a'
    R.el('syncAuth').onsubmit({preventDefault() {}})
    await waitFor('A logged in + SSE live', () =>
      A.cli.status().loggedIn && A.cli.status().pushState === 'live')
    if(process.env.LEAN_AUTO_PAIR==='1'){
      const S=mountRenderer(B)
      S.el('syncUsername').value=creds.username
      S.el('syncPassword').value=creds.password
      S.el('syncDevice').value='win-b'
      S.el('syncAuth').onsubmit({preventDefault(){}})
      const until=async fn=>{
        const end=performance.now()+10000
        while(!fn()){if(performance.now()>end)throw Error('pair timeout');await sleep(10)}
      }
      await until(()=>B.cli.status().pushState==='live')
      for(const [sender,from,receiver,to,table,n] of [[A,R,B,S,'meals',56],[B,S,A,R,'exercises',57]]){
        for(const operation of ['add','edit','delete']){
          await until(()=>[sender,receiver].every(x=>!x.cli.status().busy)&&!from.el('app').inert&&!to.el('app').inert)
          await sleep(150)
          const doc=sender.book.read(),row=table==='meals'?meal(n,144):exercise(n,144)
          if(operation==='add')doc[table].push(row)
          if(operation==='edit')doc[table].find(x=>x.id===row.id).kcal=225
          if(operation==='delete')doc[table]=doc[table].filter(x=>x.id!==row.id)
          sender.ackAt=0
          from.account.edited()
          sender.write(sender.cli.prepareSave(sender.book.readJournal(),doc,operation==='delete'?[{table,id:row.id}]:[]))
          const start=performance.now()
          from.account.saved()
          const matches=data=>{
            const list=data?.[table];if(!list)return false
            const r=list.find(x=>x.id===row.id)
            return operation==='delete'?!r:r?.kcal===(operation==='edit'?225:144)
          }
          await until(()=>sender.ackAt>=start&&to.ui.appliedAt>=start&&matches(to.ui.data))
          assert.ok(matches((await cloud()).data)&&matches(receiver.book.read()))
          console.log('PASS automatic',table,operation,'save-to-ack-ms',Math.round(sender.ackAt-start),
            'ack-to-display-ms',Math.round(to.ui.appliedAt-sender.ackAt),'total-ms',Math.round(to.ui.appliedAt-start))
        }
      }
      return
    }
    await B.cli.invoke('login', {...creds, device_name: 'win-b'})
    await waitFor('B SSE live', () => B.cli.status().pushState === 'live')
    await sleep(300)

    await check('clean auto-upload: local add reaches cloud + peer, no manual sync', async () => {
      const doc = A.book.read(); doc.meals.push(meal(10, 111))
      A.write(A.cli.prepareSave(A.book.readJournal(), doc, []))
      R.account.edited(); R.account.saved()
      const t0 = Date.now()
      for (;;) {
        const c = await cloud()
        if (c.data.meals.some(m => m.id === id(10))) { log('auto-upload rev', c.revision, Date.now() - t0, 'ms'); break }
        if (Date.now() - t0 > 8000) throw Error('meal 10 never uploaded')
        await sleep(100)
      }
      await waitFor('B book has meal 10 via SSE pull', () =>
        B.signals.some(s => s.revision >= 8) && true)
      await peerSync(B)
      assert.ok(B.book.read().meals.some(m => m.id === id(10)), 'peer pull applied')
    })

    await check('clean inbound: peer add arrives on A via SSE -> UI refresh', async () => {
      const before = R.ui.refreshes
      const doc = B.book.read(); doc.exercises.push(exercise(11, 66))
      B.write(B.cli.prepareSave(B.book.readJournal(), doc, []))
      const r = await peerSync(B)
      assert.ok(!r.summary?.blocked, JSON.stringify(r))
      await waitFor('A book + UI has exercise 11', () =>
        A.book.read().exercises.some(e => e.id === id(11)) &&
        R.ui.data?.exercises.some(e => e.id === id(11)) && R.ui.refreshes > before)
    })

    await check('clean edit + delete auto-sync both ways', async () => {
      const doc = A.book.read()
      doc.meals.find(m => m.id === id(3)).kcal = 222
      A.write(A.cli.prepareSave(A.book.readJournal(), doc, []))
      R.account.edited(); R.account.saved()
      const t0 = Date.now()
      for (;;) {
        const c = await cloud()
        if (c.data.meals.find(m => m.id === id(3))?.kcal === 222) break
        if (Date.now() - t0 > 8000) throw Error('edit never uploaded')
        await sleep(100)
      }
      await peerSync(B)
      assert.equal(B.book.read().meals.find(m => m.id === id(3)).kcal, 222)
      // Peer deletes weight; A must receive deletion automatically.
      const bdoc = B.book.read(); bdoc.weights = []
      B.write(B.cli.prepareSave(B.book.readJournal(), bdoc, [{table: 'weights', id: DATE}]))
      await peerSync(B)
      await waitFor('A weight deleted via SSE', () => A.book.read().weights.length === 0)
    })

    // ---- old conflict must not block independent records ----
    // A edits template k=99 locally (not yet synced: write file only, no
    // edited()/saved() yet), B edits same template k=25 and syncs, B also
    // adds an independent meal. Then A wakes: conflict + independent inbound.
    // Hold the real renderer editing gate too. An already scheduled wake
    // can run without a new SSE callback while B is committing its changes.
    await waitFor('A prior apply finished', () => !A.cli.status().busy && !R.el('app').inert)
    R.document.activeElement = {matches: () => true}
    const adoc = A.book.read(); adoc.customFoods[0].k = 99
    // Hold delivery while A is editing. Only expose its unsent file after
    // B has committed, so an earlier weight refresh cannot upload it first.
    const deliver = A.onSignal, held = []
    A.onSignal = v => held.push(v)
    const bdoc2 = B.book.read(); bdoc2.customFoods[0].k = 25; bdoc2.meals.push(meal(12, 121))
    B.write(B.cli.prepareSave(B.book.readJournal(), bdoc2, []))
    await peerSync(B)
    assert.equal((await cloud()).data.customFoods[0].k, 25)
    assert.equal(A.book.read().customFoods[0].k, baseData().customFoods[0].k,
      'A must still be editing the original template')
    A.write(A.cli.prepareSave(A.book.readJournal(), adoc, []))
    R.document.activeElement = null
    A.onSignal = deliver
    for (const signal of held) deliver(signal)
    log('conflict seeded: A template k=99 vs cloud k=25, peer meal 12 in cloud')

    await check('old conflict does not block independent inbound (SSE lane)', async () => {
      await waitFor('A received meal 12 despite template conflict', () =>
        A.book.read().meals.some(m => m.id === id(12)) &&
        R.conflict.view?.summary?.blocked)
      assert.equal(A.book.read().customFoods[0].k, 99, 'conflicted row untouched')
      assert.ok(R.conflict.view?.summary?.blocked, 'conflict still presented')
      assert.ok(R.conflict.view.items.some(i => i.canChoose && i.scoped),
        'conflict row has executable scoped choice: ' + JSON.stringify(R.conflict.view.items))
    })

    await check('old conflict does not block independent outbound + delete', async () => {
      const doc = A.book.read(); doc.exercises.push(exercise(13, 77))
      doc.meals = doc.meals.filter(m => m.id !== id(10))
      A.write(A.cli.prepareSave(A.book.readJournal(), doc, [{table: 'meals', id: id(10)}]))
      R.account.edited(); R.account.saved()
      const t0 = Date.now()
      for (;;) {
        const c = await cloud()
        if (c.data.exercises.some(e => e.id === id(13)) &&
            !c.data.meals.some(m => m.id === id(10))) {
          log('independent outbound+delete at rev', c.revision); break
        }
        if (Date.now() - t0 > 8000)
          throw Error('independent records blocked by old conflict; cloud=' +
            JSON.stringify({ex: c.data.exercises.map(e => e.id), meals: c.data.meals.map(m => m.id)}))
        await sleep(100)
      }
      assert.equal((await cloud()).data.customFoods[0].k, 25, 'conflicted cloud row untouched')
    })

    await check('settings PATCH and a missed SSE both cross an open record conflict', async () => {
      await waitFor('previous record work settled before simulating a failed PATCH',
        ()=>!A.cli.status().busy&&!R.el('app').inert)
      const staged = await A.cli.invoke('stageSettings', {values: {targetWeight: 67}})
      assert.equal(staged.settings.deferred, false)
      A.interruptSettings = true
      try {
        await assert.rejects(A.cli.invoke('syncSettings'))
        assert.equal((await A.cli.invoke('settingsStatus')).settings.state, 'unknown')
      } finally { A.disconnected = A.interruptSettings = false }
      const sent = await A.cli.invoke('syncSettings')
      assert.equal(sent.settingsOutcome, 'observed')
      assert.equal((await cloud()).data.profile.targetWeight, 67)
      await sleep(500)
      const deliver = A.onSignal
      A.onSignal = null
      try {
        const before = await cloud()
        await request('PATCH', '/api/data/settings', probe.session_token,
          {base_revision: before.revision, profile: {targetWeight: 65}})
        await sleep(200)
        assert.notEqual(A.book.read().profile?.targetWeight, 65)
        const tick=R.intervals.find(x=>x.ms===4000).fn
        tick();tick();tick()
        await waitFor('A applied settings on safety poll', () => A.book.read().profile?.targetWeight === 65)
        assert.equal(A.book.read().customFoods[0].k, 99)
      } finally { A.onSignal = deliver }
    })

    await check('conflict resolve remote is executable and does not loop', async () => {
      // Fresh manual review to get a current ticket.
      R.account.routeChanged(true)
      const result = await applyChoice(R, 'remote')
      assert.ok(result, 'onApply returned')
      await waitFor('A template aligned to cloud k=25', () =>
        A.book.read().customFoods[0].k === 25)
      R.account.routeChanged(false)
      await sleep(600)
      const view = R.conflict.view
      assert.ok(!view?.items?.some(i => i.canChoose && i.label.includes('template')),
        'resolved conflict reappeared: ' + JSON.stringify(view))
    })

    await check('inbound while conflict page open (clean) still auto-applies', async () => {
      R.account.routeChanged(true)
      await sleep(500) // review runs, clean
      const doc = B.book.read(); doc.meals.push(meal(14, 141))
      B.write(B.cli.prepareSave(B.book.readJournal(), doc, []))
      await peerSync(B)
      try {
        await waitFor('A received meal 14 while on conflict page', () =>
          A.book.read().meals.some(m => m.id === id(14)), 6000)
      } finally { R.account.routeChanged(false) }
    })

    await check('conflict page remaining change applies on route close, not forgotten', async () => {
      R.account.routeChanged(true)
      await sleep(500)
      const doc = B.book.read(); doc.favorites = [...(doc.favorites || []), 'fav-remaining']
      B.write(B.cli.prepareSave(B.book.readJournal(), doc, []))
      await peerSync(B)
      await sleep(1500)
      assert.ok(!A.book.read().favorites?.includes('fav-remaining'),
        'whole-snapshot change applied while conflict page open')
      const t0 = Date.now()
      R.account.routeChanged(false)
      await waitFor('A favorites applied after route close', () =>
        A.book.read().favorites?.includes('fav-remaining'), 6000)
      log('remaining change applied', Date.now() - t0, 'ms after route close')
    })

    await check('R1 leaves unsupported favorite removal local without blocking other uploads', async () => {
      const doc = B.book.read()
      assert.ok(doc.favorites.includes('fav-remaining'))
      doc.favorites = doc.favorites.filter(x => x !== 'fav-remaining')
      B.write(B.cli.prepareSave(B.book.readJournal(), doc, [{table: 'favorites', id: 'fav-remaining'}]))
      const result = await peerSync(B)
      assert.ok(!result.summary?.blocked && !B.cli.status().writeBlocked)
      assert.ok((await cloud()).data.favorites.includes('fav-remaining'))
      assert.ok(!B.book.read().favorites.includes('fav-remaining'))
      assert.ok(B.book.readJournal().intents.some(i => i.table === 'favorites'))
    })

    await check('inbound while window hidden with stale focus still auto-applies', async () => {
      R.document.hidden = true
      R.document.activeElement = {matches: () => true}
      try {
        const doc = B.book.read(); doc.meals.push(meal(15, 151))
        B.write(B.cli.prepareSave(B.book.readJournal(), doc, []))
        await peerSync(B)
        await waitFor('A received meal 15 while hidden', () =>
          A.book.read().meals.some(m => m.id === id(15)), 6000)
      } finally { R.document.hidden = false; R.document.activeElement = null }
    })

    await check('inbound while device panel open still auto-applies', async () => {
      R.el('syncDevicePanel').hidden = false
      try {
        const doc = B.book.read(); doc.meals.push(meal(19, 191))
        B.write(B.cli.prepareSave(B.book.readJournal(), doc, []))
        await peerSync(B)
        await waitFor('A received meal 19 with device panel open', () =>
          A.book.read().meals.some(m => m.id === id(19)), 6000)
        assert.equal(R.el('syncDevicePanel').hidden, false, 'panel not closed by lane')
      } finally { R.el('syncDevicePanel').hidden = true }
    })

    await check('SSE inbound not delayed by really-opened device panel', async () => {
      R.el('syncDevices').onclick()
      await waitFor('device panel opened', () => R.el('syncDevicePanel').hidden === false, 6000)
      try {
        const doc = B.book.read(); doc.meals.push(meal(20, 201))
        B.write(B.cli.prepareSave(B.book.readJournal(), doc, []))
        await peerSync(B)
        await waitFor('A received meal 20 with panel really open', () =>
          A.book.read().meals.some(m => m.id === id(20)), 6000)
        assert.equal(R.el('syncDevicePanel').hidden, false, 'panel not closed by sync')
      } finally { R.el('syncDevicePanel').hidden = true }
    })

    await check('missing-local record conflict has executable remote choice, no loop', async () => {
      // Local row vanishes without a delete intent (old-data style), cloud
      // row unchanged. Independent record must still sync; conflict row
      // must offer 以云端为准.
      const doc = A.book.read()
      doc.meals = doc.meals.filter(m => m.id !== id(3))
      doc.exercises.push(exercise(16, 88))
      A.write(A.cli.prepareSave(A.book.readJournal(), doc, []))
      R.account.edited(); R.account.saved()
      const t0 = Date.now()
      for (;;) {
        const c = await cloud()
        if (c.data.exercises.some(e => e.id === id(16))) break
        if (Date.now() - t0 > 8000) throw Error('independent exercise 16 blocked by missing-local conflict')
        await sleep(100)
      }
      R.account.routeChanged(true)
      await applyChoice(R, 'remote')
      await waitFor('meal 3 restored from cloud', () =>
        A.book.read().meals.some(m => m.id === id(3)))
      R.account.routeChanged(false)
      await sleep(600)
      assert.ok(!R.conflict.view?.items?.some(i => i.canChoose),
        'missing-local conflict looped: ' + JSON.stringify(R.conflict.view))
    })
    await check('both-edit conflict local choice uploads, no loop', async () => {
      const adoc2 = A.book.read(); adoc2.customFoods[0].k = 33
      A.write(A.cli.prepareSave(A.book.readJournal(), adoc2, []))
      const bdoc3 = B.book.read(); bdoc3.customFoods[0].k = 44
      B.write(B.cli.prepareSave(B.book.readJournal(), bdoc3, []))
      await peerSync(B)
      R.account.edited(); R.account.saved()
      R.account.routeChanged(true)
      await applyChoice(R, 'local')
      const t0 = Date.now()
      for (;;) {
        const c = await cloud()
        if (c.data.customFoods[0].k === 33) break
        if (Date.now() - t0 > 8000) throw Error('local choice never uploaded, cloud k=' + c.data.customFoods[0].k)
        await sleep(100)
      }
      R.account.routeChanged(false)
      await sleep(600)
      assert.ok(!R.conflict.view?.items?.some(i => i.canChoose),
        'both-edit conflict looped: ' + JSON.stringify(R.conflict.view))
    })

    await check('offline edit uploads automatically after backend returns', async () => {
      backend.kill()
      await waitFor('A push degraded', () => A.cli.status().pushState === 'degraded', 15000)
      const doc = A.book.read(); doc.meals.push(meal(17, 171))
      A.write(A.cli.prepareSave(A.book.readJournal(), doc, []))
      R.account.edited(); R.account.saved()
      await sleep(1500)
      await start('resume')
      const t0 = Date.now()
      for (;;) {
        try {
          const c = await cloud()
          if (c.data.meals.some(m => m.id === id(17))) {
            log('offline edit uploaded after reconnect', Date.now() - t0, 'ms'); break
          }
        } catch {}
        if (Date.now() - t0 > 30000) throw Error('offline edit never uploaded after reconnect')
        await sleep(250)
      }
    })

    await check('held snapshot write (writeBlocked) does not block independent record', async () => {
      R.el('syncLogout').onclick()
      await waitFor('A logged out', () => !A.cli.status().loggedIn)
      const metaNow = A.store.read()
      A.store.write({...metaNow, writeHold: {reason: 'write_rejected', attempt: 'held-attempt'}})
      R.el('syncUsername').value = creds.username
      R.el('syncPassword').value = creds.password
      R.el('syncDevice').value = 'win-a'
      await sleep(800)
      R.el('syncAuth').onsubmit({preventDefault() {}})
      await waitFor('A re-logged in with write hold', () =>
        A.cli.status().loggedIn && A.cli.status().writeBlocked)
      const doc = A.book.read(); doc.exercises.push(exercise(18, 99))
      A.write(A.cli.prepareSave(A.book.readJournal(), doc, []))
      R.account.edited(); R.account.saved()
      const t0 = Date.now()
      for (;;) {
        const c = await cloud()
        if (c.data.exercises.some(e => e.id === id(18))) {
          log('independent record moved despite write hold, rev', c.revision); break
        }
        if (Date.now() - t0 > 10000) throw Error('write hold blocked independent record')
        await sleep(100)
      }
    })
  } finally {
    A.cli.reset(); B.cli.reset()
    backend.kill()
    A.remove(); B.remove()
    fs.rmSync(tmp, {recursive: true, force: true})
  }
  console.log(failures ? `RESULT ${failures} FAIL` : 'RESULT ALL PASS')
  process.exitCode = failures ? 1 : 0
}
main().catch(e => { console.error(e); process.exitCode = 1 })
