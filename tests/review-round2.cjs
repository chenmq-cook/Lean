'use strict'
// Renderer scheduling regressions from mutual-review round 2:
// saved() must dispatch pending inbound work at once (not after the 30s
// refresh tick); a pushState-only signal or window focus must not clear a
// lane stall — only a revision/refresh stimulus revives it.
// Fake timers + fake IPC, real renderer/account.js (harness after round 1).
const assert = require('node:assert/strict')
const fs = require('node:fs'), path = require('node:path'), vm = require('node:vm')
const APP = process.env.LEAN_WINDOWS_APP || path.join(__dirname, '..', 'windows')
let failures = 0
async function check(name, fn) {
  try { await fn(); console.log('PASS', name) }
  catch (e) { failures++; console.log('FAIL', name, '-', e.message) }
}
const flush = async () => { for (let i = 0; i < 8; i++) await new Promise(r => setImmediate(r)) }

function mount({session: extra = {}, preview} = {}) {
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
  let signalHandler = null, saved = true
  const listeners = {}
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
    querySelector: sel => sel === '.app' ? el('app') : null,
    querySelectorAll: () => [], addEventListener() {}, createElement: () => el('x' + Math.random())}
  const windowStub = {lean: {sync: api}, LeanAccountUI: {attachPanel() {}},
    LeanConflictUI: {mount: () => ({render() {}, forget() {}, stale() {}, note() {},
      dirty: () => false, canReceive: () => true})},
    addEventListener: (name, fn) => { (listeners[name] ||= []).push(fn) },
    dispatchEvent() {}}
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
  windowStub.LeanAccount.init({isSaved: () => saved, writing: () => false,
    flush: async () => true, refresh: async () => {}, reload() {}, enter() {}})
  return {account: windowStub.LeanAccount, calls, timers, intervals, session,
    signal: v => signalHandler?.(v),
    fire: name => (listeners[name] || []).forEach(fn => fn()),
    setSaved: v => { saved = v },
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
  await check('saved() dispatches pending inbound at once, no 30s wait', async () => {
    // Ungated: receiveReady() never dispatches, inbound moves via ordinary
    // sync from notifyReady(). A revision landing mid-write must dispatch
    // on the durable ack, not wait for the 30s refresh tick.
    const m = mount({preview: arg => {
      if (arg === 'inbound-records')
        return {checkedRevision: 1, receivedRecords: 1, sentRecords: 0, localChanged: true}
      return blocked
    }})
    await flush(); await m.runTimers()
    m.setSaved(false) // local write in flight when the revision lands
    m.signal({epoch: 1, revision: 1, refresh: true})
    await flush(); await m.runTimers()
    assert.equal(m.calls.length, 0, 'inbound held while unsaved')
    m.setSaved(true)
    m.account.saved() // durable ack: must dispatch now, timers untouched
    await flush()
    assert.ok(m.calls.some(([name, arg]) => name === 'preview' && arg === 'wake'),
      'saved() dispatched inbound sync immediately, saw ' + JSON.stringify(m.calls))
  })

  await check('pushState-only signal and focus do not clear lane stall; revision does', async () => {
    let inbound = 0
    const m = mount({preview: arg => {
      if (arg === 'inbound-records') { inbound++; return {moreRecords: true, receivedRecords: 0, sentRecords: 0} }
      return blocked
    }})
    await flush()
    m.account.routeChanged(true)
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
    assert.ok(stalledAt > 0 && stalledAt <= 7, 'lane stalled, got ' + stalledAt)
    m.advance(4000) // past the 3.5s attempt throttle, far from 5min expiry
    m.signal({epoch: 1, pushState: 'degraded'})
    await flush(); await m.runTimers(80)
    assert.equal(inbound, stalledAt, 'pushState-only signal must not revive the lane')
    m.signal({epoch: 1, pushState: 'connecting'})
    await flush(); await m.runTimers(80)
    assert.equal(inbound, stalledAt, 'connecting flap must not revive the lane')
    m.fire('focus')
    await flush(); await m.runTimers(80)
    assert.equal(inbound, stalledAt, 'window focus must not revive the lane')
    m.signal({epoch: 1, revision: 2, refresh: true})
    await flush(); await m.runTimers(80)
    assert.ok(inbound > stalledAt, 'revision/refresh stimulus revives the lane')
  })

  await check('12s fallback pulls under a clean conflict route even without hints', async () => {
    const m = mount({preview: arg => arg === 'inbound-records' ? {checkedRevision: 0} : blocked})
    await flush()
    m.account.routeChanged(true)
    await flush()
    const tick = m.intervals.find(x => x.ms === 4000).fn
    const poll = () => {tick();tick();tick()}
    for (let n = 1; n <= 2; n++) {
      m.advance(12000)
      poll()
      await flush()
      assert.equal(m.calls.filter(([,arg]) => arg === 'inbound-records').length, n)
    }
    m.setSaved(false)
    m.advance(12000); poll(); await flush()
    assert.equal(m.calls.filter(([,arg]) => arg === 'inbound-records').length, 2)
    m.setSaved(true); m.account.saved(); await flush()
    assert.equal(m.calls.filter(([,arg]) => arg === 'inbound-records').length, 3)
  })
  await check('degraded stream checks the ledger within one 4s tick',async()=>{
    const m=mount({session:{pushState:'degraded'},preview:()=>blocked})
    await flush()
    m.advance(4000);m.intervals.find(x=>x.ms===4000).fn();await flush()
    assert.ok(m.calls.some(([name])=>name==='preview'))
  })
  await check('online wakes an idle degraded stream without waiting for a revision', async () => {
    const m = mount({session: {pushState: 'degraded'}, preview: () => blocked})
    await flush()
    m.fire('online'); await flush()
    assert.ok(m.calls.some(([,arg]) => arg === 'wake'))
  })

  console.log(failures ? `RESULT ${failures} FAIL` : 'RESULT ALL PASS')
  process.exitCode = failures ? 1 : 0
})().catch(e => { console.error(e); process.exitCode = 1 })
