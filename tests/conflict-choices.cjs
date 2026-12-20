'use strict'
// Per-row conflict choices against a mock record-mutation cloud.
// Covers missing-local (restore / delete cloud) and missing-remote
// (remove local / re-upload), plus both-edit local choice. No loop:
// after applying, a fresh manual preview must not re-present the row.
const assert = require('node:assert/strict')
const fs = require('node:fs'), os = require('node:os'), path = require('node:path')
const {createHash, randomUUID} = require('node:crypto')
const APP = process.env.LEAN_WINDOWS_APP || path.join(__dirname, '..', 'windows')
const {ledger, session} = require(path.join(APP, 'main/sync-session.js'))
const intentBook = require(path.join(APP, 'main/sync-intent-book.js'))
const core = require(path.join(APP, 'renderer/lean-sync-core.js'))
const DATE = '2026-12-18'
const id = n => '50505050-5050-4050-8050-' + String(n).padStart(12, '0')
const meal = (n, kcal = 100) => ({id: id(n), name: 'meal ' + n, date: DATE, kcal, meal: 'lunch'})
const baseData = () => ({version: 3, meals: [meal(3)], exercises: [],
  weights: [{id: id(2), date: DATE, kg: 70}], customFoods: [],
  customExercises: [], feed: [], favorites: []})
const clone = x => structuredClone(x)
const owner = 'own_00000000000000000000000000000001'
let failures = 0
async function check(name, fn) {
  try { await fn(); console.log('PASS', name) }
  catch (e) { failures++; console.log('FAIL', name, '-', e.message) }
}
function seeded({local = baseData(), remote = baseData(), rev: startRev = 7, mutateFailures = 0} = {}) {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'lean-cc-'))
  const store = ledger(path.join(home, 'state'))
  const file = path.join(home, 'data.json')
  let gen = 0, archive = 0, rev = startRev, snap = clone(remote), markers = []
  const write = d => { const t = file + '.' + randomUUID()
    fs.writeFileSync(t, JSON.stringify(d), {flag: 'wx'}); fs.renameSync(t, file); gen++ }
  write(local)
  const book = {read() { return this.readJournal().data },
    readJournal() { return intentBook.split(JSON.parse(fs.readFileSync(file))) },
    generation: () => gen,
    backup(d) { fs.writeFileSync(path.join(home, 'b' + (++archive)), JSON.stringify(d), {flag: 'wx'}) },
    apply(d, intents = []) { write(intentBook.sealed(d, intents)) },
    reopen() { return this.readJournal().data }}
  const api = {type: 'online', stableOwnership: true, capabilities: () => ({}),
    login: async () => ({accountId: owner, label: 'person_a', token: 'synthetic-token-123456', expiresAt: Date.now() + 1e6}),
    revoke: async () => ({ok: true}),
    subscribe: (t, o) => new Promise(done => o.signal.addEventListener('abort', done, {once: true})),
    get: async () => ({accountId: owner, revision: rev, data: clone(snap),
      markers: clone(markers), hasMarkers: markers.length > 0,
      recordMutation: true, wireHash: core.hash(snap)}),
    put: async (_, body) => { if (rev !== body.base_revision)
        throw Object.assign(Error('stale'), {status: 409, kind: 'stale_write', revision: rev})
      snap = clone(body.data); rev++; return {ok: true, revision: rev} },
    mutateRecord: async (_, body) => {
      if (mutateFailures > 0) { mutateFailures--; throw Object.assign(Error('lost ack'), {kind: 'network', network: true}) }
      const rows = snap[body.entity]
      const at = rows.findIndex(r => String(r.id).toLowerCase() === body.id)
      const current = at >= 0 ? rows[at] : null
      assert.deepEqual(current, body.expected, 'expected mismatch')
      if (body.op === 'delete') { rows.splice(at, 1); markers.push({entity: body.entity, id: body.id}) }
      else if (at >= 0) rows[at] = clone(body.row)
      else rows.push(clone(body.row))
      rev++
      return {ok: true, op_id: body.op_id, entity: body.entity, id: body.id, revision: rev, changed: true}
    },
    deleteMeal: async () => { throw Error('unexpected deleteMeal') }}
  const cli = session({core, store, book, api})
  const key = createHash('sha256').update('lean-sync/stable-owner-v1/' + owner).digest('hex')
  store.write({owner: key, restoreEpoch: 'cc-epoch', base: baseData(), revision: 7})
  return {cli, book, write, store, key, cloud: () => clone(snap), markers: () => clone(markers),
    remove: () => { cli.reset(); fs.rmSync(home, {recursive: true, force: true}) }}
}
async function resolveScoped(t, side) {
  const p = await t.cli.invoke('preview', 'manual')
  assert.equal(p.summary.blocked, true, JSON.stringify(p))
  const item = p.items.find(i => i.canChoose && i.scoped)
  assert.ok(item, 'no scoped choice: ' + JSON.stringify(p.items))
  assert.ok(item.allowed.includes(side), side + ' not allowed: ' + JSON.stringify(item))
  const r = await t.cli.invoke('resolve', {id: p.id, choices: {[item.key]: side}})
  assert.ok(r.scopedRecord, JSON.stringify(r))
  const after = await t.cli.invoke('preview', 'manual')
  assert.ok(!after.items?.some(i => i.canChoose && i.scoped),
    'conflict looped: ' + JSON.stringify(after))
  return after
}
;(async () => {
  await check('missing-local remote choice restores row, no loop', async () => {
    const local = baseData(); local.meals = []
    const t = seeded({local})
    try { await t.cli.invoke('login', {}); await resolveScoped(t, 'remote')
      assert.ok(t.book.read().meals.some(m => m.id === id(3)))
    } finally { t.remove() }
  })
  await check('missing-local local choice deletes cloud row, no loop', async () => {
    const local = baseData(); local.meals = []
    const t = seeded({local})
    try { await t.cli.invoke('login', {}); await resolveScoped(t, 'local')
      assert.ok(!t.cloud().meals.some(m => m.id === id(3)), 'cloud row deleted')
      assert.ok(t.markers().some(m => m.entity === 'meals' && m.id === id(3)))
      assert.ok(!t.book.read().meals.some(m => m.id === id(3)))
    } finally { t.remove() }
  })
  // Locally diverged missing-remote is a genuine conflict with a choice;
  // unchanged missing-remote also requires evidence or consent (see matrix.cjs).
  await check('missing-remote diverged remote choice removes local row, no loop', async () => {
    const remote = baseData(); remote.meals = []
    const local = baseData(); local.meals[0].kcal = 101
    const t = seeded({local, remote, rev: 8})
    try { await t.cli.invoke('login', {}); await resolveScoped(t, 'remote')
      assert.ok(!t.book.read().meals.some(m => m.id === id(3)))
    } finally { t.remove() }
  })
  await check('missing-remote diverged local choice re-uploads row, no loop', async () => {
    const remote = baseData(); remote.meals = []
    const local = baseData(); local.meals[0].kcal = 101
    const t = seeded({local, remote, rev: 8})
    try { await t.cli.invoke('login', {}); await resolveScoped(t, 'local')
      assert.ok(t.cloud().meals.some(m => m.id === id(3)), 'cloud row restored')
      assert.ok(t.book.read().meals.some(m => m.id === id(3)))
    } finally { t.remove() }
  })
  await check('both-edit weight local choice uploads, no loop', async () => {
    const local = baseData(); local.weights[0].kg = 71
    const remote = baseData(); remote.weights[0].kg = 72
    const t = seeded({local, remote, rev: 8})
    try { await t.cli.invoke('login', {}); await resolveScoped(t, 'local')
      assert.equal(t.cloud().weights[0].kg, 71)
    } finally { t.remove() }
  })
  await check('both-edit weight remote choice aligns, no loop', async () => {
    const local = baseData(); local.weights[0].kg = 71
    const remote = baseData(); remote.weights[0].kg = 72
    const t = seeded({local, remote, rev: 8})
    try { await t.cli.invoke('login', {}); await resolveScoped(t, 'remote')
      assert.equal(t.book.read().weights[0].kg, 72)
      assert.equal(t.cloud().weights[0].kg, 72)
    } finally { t.remove() }
  })
  const slot = (t, i) => ({body: {base_revision: 7, entity: 'weights', id: id(1000 + i), op_id: id(2000 + i),
      op: 'upsert', expected: null, row: {id: id(1000 + i), date: (2000 + i) + '-01-01', kg: 60}},
    key: (2000 + i) + '-01-01', owner: t.key, epoch: 'cc-epoch', evidence: 'ev' + i})
  await check('scoped queue survives lost ack, status exposes it, lane replay drains', async () => {
    const local = baseData(); local.weights[0].kg = 71
    const remote = baseData(); remote.weights[0].kg = 72
    const t = seeded({local, remote, rev: 8, mutateFailures: 1})
    try {
      await t.cli.invoke('login', {})
      const p = await t.cli.invoke('preview', 'manual')
      const item = p.items.find(i => i.canChoose && i.scoped)
      await assert.rejects(t.cli.invoke('resolve', {id: p.id, choices: {[item.key]: 'local'}}))
      assert.equal(t.cli.status().recordPending, 1, 'queue visible to renderer for replay trigger')
      assert.equal(t.cloud().weights[0].kg, 72, 'not yet applied')
      const lane = await t.cli.invoke('preview', 'inbound-records')
      assert.equal(lane.sentRecords, 1, JSON.stringify(lane))
      assert.equal(t.cli.status().recordPending, 0)
      assert.equal(t.cloud().weights[0].kg, 71, 'replayed exactly once')
      const after = await t.cli.invoke('preview', 'manual')
      assert.ok(!after.items?.some(i => i.canChoose && i.scoped), 'no loop after replay')
    } finally { t.remove() }
  })
  await check('legacy 101-slot queue is readable and drains instead of wedging', async () => {
    const t = seeded({})
    try {
      t.store.write({...t.store.read(), recordPending: Array.from({length: 101}, (_, i) => slot(t, i))})
      await t.cli.invoke('login', {})
      assert.equal(t.cli.status().recordPending, 101)
      const lane = await t.cli.invoke('preview', 'inbound-records')
      assert.ok(lane.sentRecords > 0, JSON.stringify(lane))
      assert.ok(t.cli.status().recordPending < 101,
        'queue drains, now ' + t.cli.status().recordPending)
    } finally { t.remove() }
  })
  await check('durableSlot refuses slot 101 before sending', async () => {
    const local = baseData(); local.weights[0].kg = 71
    const remote = baseData(); remote.weights[0].kg = 72
    const t = seeded({local, remote, rev: 8})
    try {
      t.store.write({...t.store.read(), recordPending: Array.from({length: 100}, (_, i) => slot(t, i))})
      await t.cli.invoke('login', {})
      const p = await t.cli.invoke('preview', 'manual')
      const item = p.items.find(i => i.canChoose && i.scoped)
      assert.ok(item, 'choice still presented: ' + JSON.stringify(p.items))
      await assert.rejects(t.cli.invoke('resolve', {id: p.id, choices: {[item.key]: 'local'}}))
      assert.equal(t.cli.status().recordPending, 100, 'queue did not grow past cap')
      assert.equal(t.cloud().weights[0].kg, 72, 'nothing sent for refused slot')
    } finally { t.remove() }
  })
  console.log(failures ? `RESULT ${failures} FAIL` : 'RESULT ALL PASS')
  process.exitCode = failures ? 1 : 0
})().catch(e => { console.error(e); process.exitCode = 1 })
