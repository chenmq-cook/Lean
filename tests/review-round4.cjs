'use strict'
// Mutual-review round 2 residuals (Windows): settings reset fulfilled by
// a missing field, localSettings whole-slot cloud deletion + review
// counting, manual sync busy retry with nothing pending.
const assert = require('node:assert/strict')
const fs = require('node:fs'), path = require('node:path'), vm = require('node:vm')
const APP = process.env.LEAN_WINDOWS_APP || path.join(__dirname, '..', 'windows')
const settings = require(path.join(APP, 'main/settings-journal.js'))
const DATE = '2026-12-18', YDAY = '2026-12-17'
const goal = baseline => ({baseline, deficit: 500, exerciseCredit: 0.8, kcalFuzz: 100, kcalLow: 70})
const clone = x => structuredClone(x)
let failures = 0
async function check(name, fn) {
  try { await fn(); console.log('PASS', name) }
  catch (e) { failures++; console.log('FAIL', name, '-', e.stack.split('\n').slice(0, 3).join(' | ')) }
}
const flush = async () => { for (let i = 0; i < 8; i++) await new Promise(r => setImmediate(r)) }

;(async () => {
  await check('reset fulfilled/compatible when cloud deletes the field', () => {
    const op = {values: {targetWeight: null}, goal: null}
    const before = settings.observe({profile: {targetWeight: 60}}, op)
    for (const cloudProfile of [{}, {targetWeight: null}]) {
      const observed = settings.observe({profile: cloudProfile}, op)
      assert.equal(settings.fulfilled(observed, op), true, JSON.stringify(cloudProfile))
      assert.equal(settings.compatible(observed, {before, op}), true, JSON.stringify(cloudProfile))
    }
    const present = settings.observe({profile: {targetWeight: 65}}, op)
    assert.equal(settings.fulfilled(present, op), false)
    assert.equal(settings.compatible(present, {before, op}), false)
    // A non-reset edit is not fulfilled by a missing field.
    const edit = {values: {targetWeight: 65}, goal: null}
    const editBefore = settings.observe({profile: {targetWeight: 60}}, edit)
    const missing = settings.observe({profile: {}}, edit)
    assert.equal(settings.fulfilled(missing, edit), false)
    assert.equal(settings.compatible(missing, {before: editBefore, op: edit}), false)
    // Whole profile slot missing in cloud also fulfills a reset.
    assert.equal(settings.fulfilled(settings.observe({}, op), op), true)
  })

  await check('localSettings whole profile slot deletion follows / reviews', () => {
    const base = {profile: {height: 175, targetWeight: 60}, goalHistory: {[DATE]: goal(2100)}}
    const cloud = {goalHistory: {[DATE]: goal(2100)}} // profile slot gone
    const followed = settings.localSettings(clone(base), clone(base), clone(cloud), base, DATE)
    assert.ok(!('profile' in followed.data), 'slot deleted locally, no {} left')
    assert.equal(followed.review.profile, 0)
    const diverged = clone(base); diverged.profile.targetWeight = 65
    const kept = settings.localSettings(clone(diverged), clone(diverged), clone(cloud), base, DATE)
    assert.deepEqual(kept.data.profile, {targetWeight: 65}, 'diverged field kept, unchanged deleted')
    assert.equal(kept.review.profile, 1, 'diverged field counted for review')
    const fresh = clone(base); fresh.profile.carbTarget = 150
    const keptFresh = settings.localSettings(clone(fresh), clone(fresh), clone(cloud), base, DATE)
    assert.deepEqual(keptFresh.data.profile, {carbTarget: 150}, 'never-uploaded field kept')
    assert.equal(keptFresh.review.profile, 0)
    // Per-field cloud deletion with a diverged local value also reviews.
    const fieldCloud = {profile: {height: 175}, goalHistory: {[DATE]: goal(2100)}}
    const fieldKept = settings.localSettings(clone(diverged), clone(diverged), fieldCloud, base, DATE)
    assert.equal(fieldKept.data.profile.targetWeight, 65)
    assert.equal(fieldKept.review.profile, 1)
  })

  await check('localSettings whole goalHistory slot deletion follows / reviews', () => {
    const base = {profile: {height: 175}, goalHistory: {[YDAY]: goal(2000), [DATE]: goal(2100)}}
    const cloud = {profile: {height: 175}} // goalHistory slot gone
    const followed = settings.localSettings(clone(base), clone(base), clone(cloud), base, DATE)
    assert.ok(!('goalHistory' in followed.data), 'slot deleted locally, no {} left')
    assert.deepEqual(followed.review, {profile: 0, historical: 0, today: 0})
    const diverged = clone(base)
    diverged.goalHistory[DATE] = goal(2200); diverged.goalHistory[YDAY] = goal(1900)
    const kept = settings.localSettings(clone(diverged), clone(diverged), clone(cloud), base, DATE)
    assert.equal(kept.data.goalHistory[DATE].baseline, 2200)
    assert.equal(kept.data.goalHistory[YDAY].baseline, 1900)
    assert.equal(kept.review.today, 1)
    assert.equal(kept.review.historical, 1)
    const fresh = clone(base); fresh.goalHistory['2026-12-19'] = goal(2300)
    const keptFresh = settings.localSettings(clone(fresh), clone(fresh), clone(cloud), base, DATE)
    assert.deepEqual(Object.keys(keptFresh.data.goalHistory), ['2026-12-19'],
      'unchanged days follow deletion, never-uploaded day kept')
    assert.equal(keptFresh.review.today + keptFresh.review.historical, 0)
  })

  await check('manual sync busy collision retries with nothing pending', async () => {
    const els = new Map()
    const el = name => {
      if (!els.has(name)) els.set(name, {hidden: false, textContent: '', value: '',
        disabled: false, dataset: {}, style: {}, children: [],
        classList: {toggle() {}, add() {}, remove() {}, contains: () => false},
        setAttribute() {}, replaceChildren() {}, append() {}, click() { this.onclick?.() }})
      return els.get(name)
    }
    el('syncDevicePanel').hidden = true
    const sessionState = {ok: true, mode: 'online', loggedIn: true, push: true, epoch: 1,
      revision: 0, pushState: 'live', writeBlocked: false, recordPending: 0, label: 'a'}
    const calls = []
    let previews = 0
    const api = {status: async () => ({...sessionState}),
      preview: async arg => {
        calls.push(arg); previews++
        if (previews === 1) return {...sessionState, ok: false, message: '正在处理上次操作，请稍后再试。'}
        return {...sessionState, summary: {blocked: true, conflicts: 0, revision: 0, notice: 'x'}, items: []}
      },
      cancel: async () => ({...sessionState}), sessions: async () => ({...sessionState, devices: []}),
      probe: async () => ({...sessionState}), onSignal() {}}
    const timers = [], intervals = []
    const documentStub = {hidden: false, activeElement: null, getElementById: el,
      querySelector: sel => sel === '.app' ? el('app') : null, querySelectorAll: () => [],
      addEventListener() {}, createElement: () => el('x' + Math.random())}
    const windowStub = {lean: {sync: api}, LeanAccountUI: {attachPanel() {}},
      LeanConflictUI: {mount: () => ({render() {}, forget() {}, stale() {}, note() {},
        dirty: () => false, canReceive: () => true})},
      addEventListener() {}, dispatchEvent() {}}
    const sandbox = {window: windowStub, document: documentStub, console,
      performance: {now: () => 0}, queueMicrotask,
      setTimeout: (fn, delay) => { const t = {fn, delay}; timers.push(t); return timers.length },
      clearTimeout() {}, setInterval: (fn, ms) => { intervals.push({fn, ms}); return intervals.length },
      clearInterval() {}, MutationObserver: class { observe() {} },
      sessionStorage: {getItem: () => null, setItem() {}, removeItem() {}}, Event: class {}}
    sandbox.globalThis = sandbox
    vm.createContext(sandbox)
    vm.runInContext(fs.readFileSync(path.join(APP, 'renderer/account.js'), 'utf8'), sandbox)
    windowStub.LeanAccount.init({isSaved: () => true, writing: () => false,
      flush: async () => true, refresh: async () => {}, reload() {}, enter() {}})
    await flush()
    timers.length = 0
    el('syncCheck').click() // manual sync, nothing pending
    await flush()
    assert.equal(previews, 1)
    assert.equal(calls[0], 'manual')
    const retry = timers.find(t => t.delay >= 400 && t.delay <= 5000)
    assert.ok(retry, 'busy retry queued despite no pending, delays ' + timers.map(t => t.delay).join(','))
    retry.fn(); await flush()
    assert.ok(previews >= 2, 'manual sync retried without another click / 30s tick')
    assert.equal(calls[1], 'manual', 'retry stays manual')
  })

  console.log(failures ? `RESULT ${failures} FAIL` : 'RESULT ALL PASS')
  process.exitCode = failures ? 1 : 0
})().catch(e => { console.error(e); process.exitCode = 1 })
