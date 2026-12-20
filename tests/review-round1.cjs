'use strict'
// Renderer scheduling regressions from mutual-review round 1:
// lane no-progress stall, writeBlocked timed recheck, no busy-wait,
// durable scoped-queue replay trigger on startup. Fake timers + fake IPC,
// real renderer/account.js.
const assert = require('node:assert/strict')
const fs = require('node:fs'), path = require('node:path'), vm = require('node:vm')
const APP = process.env.LEAN_WINDOWS_APP || path.join(__dirname, '..', 'windows')
let failures = 0
async function check(name, fn) {
  try { await fn(); console.log('PASS', name) }
  catch (e) { failures++; console.log('FAIL', name, '-', e.message) }
}
const flush = async () => { for (let i = 0; i < 8; i++) await new Promise(r => setImmediate(r)) }

function mount({session: extra = {}, preview, modal = false} = {}) {
  const els = new Map()
  const el = name => {
    if (!els.has(name)) els.set(name, {hidden: false, textContent: '', value: '',
      disabled: false, dataset: {}, style: {}, children: [],
      classList: {toggle() {}, add() {}, remove() {}, contains: () => false},
      setAttribute() {}, replaceChildren() {}, append() {}, click() { this.onclick?.() }})
    return els.get(name)
  }
  el('syncDevicePanel').hidden = true
  el('syncBadge').textContent = '同步状态'
  const session = {ok: true, mode: 'online', loggedIn: true, push: true, epoch: 1,
    revision: 0, pushState: 'live', writeBlocked: false, recordPending: 0, label: 'a', ...extra}
  const calls = []
  let signalHandler = null
  const api = {
    status: async () => ({...session}),
    preview: async arg => { calls.push(['preview', arg]); return {...session, ...(await preview(arg, session))} },
    cancel: async () => ({...session}),
    sessions: async () => ({...session, devices: []}),
    probe: async () => ({...session}),
    onSignal: fn => { signalHandler = fn }
  }
  let nowMs = 0, timerSeq = 0
  const timers = [], intervals = []
  const documentStub = {hidden: false, activeElement: null,
    getElementById: el,
    querySelector: sel => sel === '.app' ? el('app') : modal && sel.includes('.modal') ? {} : null,
    querySelectorAll: () => [], addEventListener() {}, createElement: () => el('x' + Math.random())}
  const windowStub = {lean: {sync: api}, LeanAccountUI: {attachPanel() {}},
    LeanConflictUI: {mount: () => ({render() {}, forget() {}, stale() {}, note() {},
      dirty: () => false, canReceive: () => true})},
    addEventListener() {}, dispatchEvent() {}}
  const sandbox = {window: windowStub, document: documentStub, console,
    performance: {now: () => nowMs}, queueMicrotask,
    setTimeout: (fn, delay) => { const id = ++timerSeq; timers.push({id, fn, delay}); return id },
    clearTimeout: id => { const i = timers.findIndex(t => t.id === id); if (i >= 0) timers.splice(i, 1) },
    setInterval: (fn, ms) => { intervals.push({fn, ms}); return intervals.length },
    clearInterval() {}, MutationObserver: class { observe() {} },
    sessionStorage: {getItem: () => null, setItem() {}, removeItem() {}},
    Event: class {}}
  sandbox.globalThis = sandbox
  vm.createContext(sandbox)
  vm.runInContext(fs.readFileSync(path.join(APP, 'renderer/account.js'), 'utf8'), sandbox)
  windowStub.LeanAccount.init({isSaved: () => true, writing: () => false,
    flush: async () => true, refresh: async () => {}, reload() {}, enter() {}})
  return {account: windowStub.LeanAccount, calls, timers, intervals, session,
    signal: v => signalHandler?.(v),
    advance: ms => { nowMs += ms },
    async runTimers(limit = 60) {
      for (let i = 0; i < limit && timers.length; i++) {
        const t = timers.shift(); t.fn(); await flush()
      }
      await flush()
    }}
}
const blocked = {summary: {blocked: true, conflicts: 0, revision: 0, notice: 'x'}, items: []}

;(async () => {
  await check('lane with no progress stalls instead of polling forever, stimulus revives', async () => {
    let inbound = 0
    const m = mount({preview: arg => {
      if (arg === 'inbound-records') { inbound++; return {moreRecords: true, receivedRecords: 0, sentRecords: 0} }
      return blocked
    }})
    await flush()
    m.account.routeChanged(true) // conflict gate -> lane eligible
    await flush(); await m.runTimers()
    m.signal({epoch: 1, revision: 1, refresh: true})
    await flush(); await m.runTimers(80)
    // Lane backoff is clock-based: advance past each retry delay until
    // the no-progress stall actually engages.
    for (let i = 0; i < 10; i++) {
      const before = inbound
      m.advance(31000); await m.runTimers(80)
      if (inbound === before) break
    }
    const stalledAt = inbound
    assert.ok(stalledAt > 0 && stalledAt <= 7, 'inbound passes bounded, got ' + stalledAt)
    await m.runTimers(80)
    assert.equal(inbound, stalledAt, 'no further lane polls while stalled')
    m.signal({epoch: 1, revision: 2, refresh: true})
    await flush(); await m.runTimers(80)
    assert.ok(inbound > stalledAt, 'new SSE stimulus revives lane')
  })

  await check('writeBlocked rechecks on timed backoff without any stimulus', async () => {
    let previews = 0
    const m = mount({session: {writeBlocked: true, reviewMessage: 'held'},
      preview: arg => { if (arg === 'inbound-records') previews++; return blocked }})
    await flush(); await m.runTimers()
    assert.equal(previews, 1, 'initial held recheck')
    await m.runTimers()
    assert.equal(previews, 1, 'no immediate repeat')
    m.advance(31000)
    await m.runTimers()
    assert.equal(previews, 2, 'timed recheck after backoff, no edit/SSE/manual')
    m.advance(31000)
    await m.runTimers()
    assert.equal(previews, 2, 'backoff doubled, not yet due')
    m.advance(31000)
    await m.runTimers()
    assert.equal(previews, 3, 'second timed recheck after doubled backoff')
  })

  await check('modal-blocked sync does not busy-wait poll', async () => {
    const m = mount({modal: true, preview: () => blocked})
    await flush()
    m.account.edited(); m.account.saved()
    await flush()
    const delays = []
    for (let i = 0; i < 5 && m.timers.length; i++) {
      const t = m.timers.shift(); delays.push(t.delay); t.fn(); await flush()
    }
    assert.ok(delays.length && delays.every(d => d === 0 || d >= 5000),
      'no sub-5s polling delays, got ' + delays.join(','))
  })

  await check('durable scoped queue triggers replay on startup', async () => {
    const seen = []
    const m = mount({session: {recordPending: 1}, preview: (arg, session) => {
      seen.push(arg)
      if (arg === 'inbound-records') { session.recordPending = 0
        return {checkedRevision: 0, receivedRecords: 0, sentRecords: 1, localChanged: true} }
      if (arg === 'manual') return {summary: {blocked: false, revision: 0}, items: []}
      return {summary: {blocked: true, recordLane: true, revision: 0, notice: 'q'}, items: []}
    }})
    await flush(); await m.runTimers()
    assert.ok(seen.includes('inbound-records'),
      'queue replay dispatched without edit/SSE/manual, saw ' + seen.join(','))
  })

  console.log(failures ? `RESULT ${failures} FAIL` : 'RESULT ALL PASS')
  process.exitCode = failures ? 1 : 0
})().catch(e => { console.error(e); process.exitCode = 1 })
