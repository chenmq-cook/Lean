'use strict'
// Mutual-review round regressions (Windows): partial-item optional-field
// deletion, weight re-add after tombstone, settings queue head blocking /
// before=null healing / goalHistory cloud deletion / reset acknowledge,
// busy-mutex retry, customExercises/feed/favorites explicit deletion,
// extension-exempt cloud row deletion, lane backoff vs focus.
const assert = require('node:assert/strict')
const fs = require('node:fs'), os = require('node:os'), path = require('node:path'), vm = require('node:vm')
const {createHash, randomUUID} = require('node:crypto')
const APP = process.env.LEAN_WINDOWS_APP || path.join(__dirname, '..', 'windows')
const core = require(path.join(APP, 'renderer/lean-sync-core.js'))
const records = require(path.join(APP, 'main/sync-records.js'))
const settings = require(path.join(APP, 'main/settings-journal.js'))
const intentBook = require(path.join(APP, 'main/sync-intent-book.js'))
const {ledger, session} = require(path.join(APP, 'main/sync-session.js'))
const DATE = '2026-12-18', YDAY = '2026-12-17'
const id = n => '50505050-5050-4050-8050-' + String(n).padStart(12, '0')
const clone = x => structuredClone(x)
const owner = 'own_00000000000000000000000000000001'
const ownerKey = createHash('sha256').update('lean-sync/stable-owner-v1/' + owner).digest('hex')
const goal = baseline => ({baseline, deficit: 500, exerciseCredit: 0.8, kcalFuzz: 100, kcalLow: 70})
const baseData = () => ({version: 3,
  meals: [{id: id(3), name: 'rice', date: DATE, meal: 'lunch', grams: 100, kcal: 200, carbs: 40, fat: 2, protein: 4}],
  exercises: [], weights: [{id: id(2), date: DATE, kg: 70}],
  customFoods: [{id: id(4), n: 'template', k: 11, g: 100}],
  customExercises: [{id: id(5), n: 'custom run', kcalPerHour: 300}],
  feed: [{id: id(6), ts: 1, text: 'hi', kg: 70}], favorites: ['template'],
  profile: {sex: 'male', height: 175, targetWeight: 60, carbTarget: 150},
  goalHistory: {[YDAY]: goal(2000), [DATE]: goal(2100)}})
let failures = 0
async function check(name, fn) {
  try { await fn(); console.log('PASS', name) }
  catch (e) { failures++; console.log('FAIL', name, '-', e.stack.split('\n').slice(0, 3).join(' | ')) }
}
const flush = async () => { for (let i = 0; i < 8; i++) await new Promise(r => setImmediate(r)) }

// ---------- session device harness ----------
function makeDevice(cloud, {local = baseData(), base = baseData(), baseRev = 7, markers = []} = {}) {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'lean-r3-'))
  const store = ledger(path.join(home, 'state'))
  const settingsOutbox = settings.store(path.join(home, 'settings'))
  const file = path.join(home, 'data.json')
  let gen = 0, archive = 0
  const write = d => { const t = file + '.' + randomUUID()
    fs.writeFileSync(t, JSON.stringify(d), {flag: 'wx'}); fs.renameSync(t, file); gen++ }
  write(local)
  const book = {read() { return this.readJournal().data },
    readJournal() { return intentBook.split(JSON.parse(fs.readFileSync(file))) },
    generation: () => gen,
    backup(d) { fs.writeFileSync(path.join(home, 'b' + (++archive)), JSON.stringify(d), {flag: 'wx'}) },
    apply(d, intents = []) { write(intentBook.sealed(d, intents)) },
    applySettings(d, intents = []) { write(intentBook.sealed(d, intents)) },
    reopen() { return this.readJournal().data }}
  const api = {type: 'online', stableOwnership: true, capabilities: () => ({}),
    login: async () => ({accountId: owner, label: 'person_a',
      token: 'synthetic-token-123456', expiresAt: Date.now() + 1e6}),
    revoke: async () => ({ok: true}),
    subscribe: (t, o) => new Promise(done => o.signal.addEventListener('abort', done, {once: true})),
    get: async () => ({accountId: owner, revision: cloud.rev, data: clone(cloud.snap),
      markers: clone(cloud.markers), hasMarkers: cloud.markers.length > 0,
      recordMutation: true, wireHash: cloud.wireHash || core.hash(cloud.snap)}),
    put: async (_, body) => {
      if (cloud.rev !== body.base_revision)
        throw Object.assign(Error('stale'), {status: 409, kind: 'stale_write', revision: cloud.rev})
      cloud.snap = clone(body.data); cloud.rev++; return {ok: true, revision: cloud.rev} },
    mutateRecord: async (_, body) => {
      const rows = cloud.snap[body.entity]
      const at = rows.findIndex(r => String(r.id).toLowerCase() === body.id)
      assert.deepEqual(at >= 0 ? rows[at] : null, body.expected, 'expected mismatch')
      if (body.op === 'delete') { rows.splice(at, 1)
        if (!cloud.markers.some(m => m.entity === body.entity && m.id === body.id))
          cloud.markers.push({entity: body.entity, id: body.id}) }
      else if (at >= 0) rows[at] = clone(body.row)
      else rows.push(clone(body.row))
      cloud.rev++
      return {ok: true, op_id: body.op_id, entity: body.entity, id: body.id,
        revision: cloud.rev, changed: true} },
    patchSettings: async (_, op, baseRevision) => {
      if (dev.onPatch) { const f=dev.onPatch; dev.onPatch=null; await f() }
      if (baseRevision !== cloud.rev)
        throw Object.assign(Error('stale'), {status: 409, kind: 'stale_settings', revision: cloud.rev})
      cloud.snap.profile = {...(cloud.snap.profile || {}), ...clone(op.values)}
      if (op.goal) cloud.snap.goalHistory = {...(cloud.snap.goalHistory || {}),
        [op.goal.date]: clone(op.goal.value)}
      cloud.rev++; return {ok: true, revision: cloud.rev} },
    deleteMeal: async () => { throw Error('unexpected deleteMeal') }}
  const nowMs = Date.UTC(2026, 11, 18, 4) // ledger date 2026-12-18 (+08)
  const dev = {home, store, book, write, settingsOutbox, epoch: 'r3-epoch-123456'}
  dev.api = api
  dev.restart = () => { dev.cli?.reset(); dev.cli = session({core, store, book, api, settingsOutbox, now: () => nowMs}) }
  dev.restart()
  store.write({owner: ownerKey, restoreEpoch: dev.epoch, markers,
    ...(base ? {base: clone(base), revision: baseRev,
      settingsBase: settings.transferSettings({}, clone(base))} : {})})
  dev.scope = {owner: ownerKey, restoreEpoch: dev.epoch}
  dev.edit = (mutate, actions = []) => {
    const doc = book.read(); mutate(doc)
    write(dev.cli.prepareSave(book.readJournal(), doc, actions))
  }
  dev.remove = () => { dev.cli.reset(); fs.rmSync(home, {recursive: true, force: true}) }
  return dev
}
const makeCloud = (seed = baseData(), rev = 7) => ({snap: clone(seed), rev, markers: []})
async function settle(dev, ticket) {
  if (ticket.applyId) return dev.cli.invoke('apply', ticket.applyId)
  if (!ticket.id || ticket.summary?.blocked) return ticket
  const c = await dev.cli.invoke('confirm', ticket.id)
  return c.applyId ? dev.cli.invoke('apply', c.applyId) : c
}

;(async () => {
  await check('R1 first binding is stable, ignores guest drafts, and prevents a stale claim',async()=>{
    const cloud=makeCloud(),A=makeDevice(cloud)
    try{
      fs.unlinkSync(path.join(A.home,'state','state.json'))
      A.api.resume=()=>A.api.login()
      await A.cli.invoke('stageSettings',{values:{targetWeight:88}})
      assert.equal((await A.cli.invoke('login',{})).claimRequired,true)
      const stale=A.cli.status().claimId
      A.edit(d=>d.meals.push({...d.meals[0],id:id(77)}))
      await assert.rejects(A.cli.invoke('claim',stale),{code:'stale'})
      assert.equal(cloud.rev,7)
      await A.cli.invoke('logout');await A.cli.invoke('login',{})
      await A.cli.invoke('claim',A.cli.status().claimId)
      await settle(A,await A.cli.invoke('preview','manual'))
      assert.equal(cloud.snap.meals.length,2)
      await A.cli.invoke('syncSettings')
      assert.equal(cloud.snap.profile.targetWeight,60)
      assert.equal((await A.cli.invoke('settingsStatus')).settings.unassigned,true)
    }finally{A.remove()}
  })
  await check('R1 restore isolates draft, read ticket and queued mutations from earlier epoch',async()=>{
    const cloud=makeCloud(),A=makeDevice(cloud)
    try{
      await A.cli.invoke('login',{})
      await A.cli.invoke('stageSettings',{values:{carbTarget:88}})
      const t=await A.cli.invoke('preview','manual')
      A.cli.restored()
      assert.notEqual(A.store.read().restoreEpoch,A.epoch)
      assert.equal(A.cli.status().loggedIn,false)
      assert.equal((await A.cli.invoke('login',{})).claimRequired,true)
      A.api.resume=()=>A.api.login()
      await A.cli.invoke('claim',A.cli.status().claimId)
      await assert.rejects(A.cli.invoke('confirm',t.id),{code:'stale'})
      const r=await A.cli.invoke('syncSettings')
      assert.equal(r.settings.count,0)
      assert.equal(cloud.rev,7)
      assert.equal(A.settingsOutbox.list(A.scope).length,1)
    }finally{A.remove()}
  })
  await check('R1 bound offline settings resume for same owner only', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud)
    try {
      await A.cli.invoke('login', {})
      await A.cli.invoke('logout')
      await A.cli.invoke('stageSettings', {values: {targetWeight: 64}})
      assert.equal(cloud.rev, 7)
      assert.equal(A.settingsOutbox.list(A.scope).length, 1)
      await A.cli.invoke('login', {})
      await A.cli.invoke('syncSettings')
      assert.equal(cloud.snap.profile.targetWeight, 64)
    } finally { A.remove() }
  })
  for (const peer of [false,true]) await check('R1 edit while PATCH in flight across restart, third value=' + peer, async () => {
    const cloud = makeCloud(), A = makeDevice(cloud)
    try {
      await A.cli.invoke('login', {})
      const stage = v => A.cli.invoke('stageSettings', {values: {targetWeight:v},goal:{date:DATE,value:goal(2000+v)}})
      await stage(65)
      A.onPatch = () => stage(66)
      await A.cli.invoke('syncSettings')
      assert.equal(cloud.snap.profile.targetWeight, 65)
      if(peer){cloud.snap.profile.targetWeight=68;cloud.rev++}
      A.restart()
      await A.cli.invoke('login', {})
      await A.cli.invoke('syncSettings')
      assert.equal(cloud.snap.profile.targetWeight, peer?68:66)
      assert.equal(cloud.snap.goalHistory[DATE].baseline, peer?2065:2066)
      assert.equal(A.settingsOutbox.list(A.scope).length, peer?1:0)
    } finally { A.remove() }
  })
  await check('R1 expired goal does not overlay a later confirmed profile', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud)
    try {
      await A.cli.invoke('login', {})
      await A.cli.invoke('stageSettings',{values:{targetWeight:65},goal:{date:YDAY,value:goal(1900)}})
      await A.cli.invoke('syncSettings')
      await A.cli.invoke('stageSettings',{values:{targetWeight:67}})
      const r = await A.cli.invoke('syncSettings')
      assert.equal(A.book.read().profile.targetWeight,67)
      assert.equal(r.settings.values.targetWeight,undefined)
      assert.equal(r.settings.count,1)
    } finally { A.remove() }
  })
  await check('R1 scoped cloud nutrition update preserves local usage', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud)
    try {
      A.edit(d => {d.customFoods[0].uses=19})
      Object.assign(cloud.snap.customFoods[0],{k:99,uses:1});cloud.rev++
      await A.cli.invoke('login', {})
      await A.cli.invoke('preview','inbound-records')
      assert.equal(A.book.read().customFoods[0].k,99)
      assert.equal(A.book.read().customFoods[0].uses,19)
    } finally { A.remove() }
  })
  await check('R1 invalid same revision cannot poison following valid read', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud)
    try {
      await A.cli.invoke('login', {})
      cloud.snap.meals[0].kcal=999
      await assert.rejects(A.cli.invoke('preview','manual'),{code:'protocol'})
      cloud.snap=baseData()
      A.restart()
      await A.cli.invoke('login', {})
      await settle(A,await A.cli.invoke('preview','manual'))
      assert.equal(A.book.read().meals[0].kcal,200)
    } finally { A.remove() }
  })
  for (const route of ['manual','inbound-records','settings']) await check('R1 applied revision rejects changed wire on restart via '+route, async () => {
    const cloud = makeCloud(), A = makeDevice(cloud)
    try {
      await A.cli.invoke('login', {})
      await settle(A,await A.cli.invoke('preview','manual'))
      A.restart()
      await A.cli.invoke('login', {})
      cloud.wireHash=core.hash(['different hidden link'])
      if(route==='settings')await A.cli.invoke('stageSettings',{values:{targetWeight:62}})
      await assert.rejects(route==='settings'?A.cli.invoke('syncSettings'):A.cli.invoke('preview',route),{code:'protocol'})
      assert.equal(cloud.rev,7)
    } finally { A.remove() }
  })
  await check('R1 revoked session stops reads and different owner cannot open journal', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud)
    try {
      await A.cli.invoke('login', {})
      A.api.get = async () => {throw Object.assign(Error(),{kind:'auth',status:401})}
      await assert.rejects(A.cli.invoke('preview','manual'),{code:'expired'})
      assert.ok((await A.cli.invoke('status')).authExpired)
      const login=A.api.login
      A.api.login=async()=>({...await login(),accountId:'own_00000000000000000000000000000002'})
      await assert.rejects(A.cli.invoke('login',{}),{code:'other'})
      assert.deepEqual(A.book.read(),baseData())
    } finally { A.remove() }
  })
  // 1. partial-item: optional field deletion is an edit, not a conflict
  await check('1 cloud grams->servings applies, no partial-item', () => {
    const base = baseData(), remote = baseData()
    delete remote.meals[0].grams; remote.meals[0].servings = 2
    const p = core.plan({base, local: clone(base), remote})
    assert.ok(p.ok, JSON.stringify(p.conflicts))
    assert.ok(p.needsApply && !p.needsPut)
    assert.equal(p.local.meals[0].servings, 2)
    assert.ok(!('grams' in p.local.meals[0]))
    const local = baseData(); delete local.meals[0].grams; local.meals[0].servings = 3
    const up = core.plan({base, local, remote: clone(base)})
    assert.ok(up.ok && up.needsPut && up.remote.meals[0].servings === 3 &&
      !('grams' in up.remote.meals[0]), 'local optional deletion uploads')
    const stripped = baseData(); stripped.meals[0].name = ''
    const bad = core.plan({base, local: clone(base), remote: stripped})
    assert.ok(!bad.ok && bad.conflicts.some(c => c.reason === 'partial-item'),
      'essential-stripped row still partial')
    const foodRemote = baseData(); delete foodRemote.customFoods[0].k; delete foodRemote.customFoods[0].g
    assert.ok(core.plan({base, local: clone(base), remote: foodRemote}).ok,
      'customFood optional deletion applies')
  })
  await check('1 collect/wireRow carry optional-field deletion', () => {
    const base = baseData(), remote = baseData()
    delete remote.meals[0].grams; remote.meals[0].servings = 2
    const meta = {owner: ownerKey, restoreEpoch: 'r3-epoch-123456', revision: 7, base}
    const work = records.collect(core, meta, clone(base), [],
      {data: remote, markers: [], revision: 8, recordMutation: true}, base)
    assert.equal(work.incoming.length, 1)
    assert.equal(work.incoming[0].row.servings, 2)
    assert.ok(!('grams' in work.incoming[0].row))
    const localRow = {...base.meals[0], servings: 3}; delete localRow.grams
    const wire = records.wireRow(core, 'meals', localRow, {...base.meals[0], note: 'keep'})
    assert.ok(wire && wire.servings === 3 && !('grams' in wire) && wire.note === 'keep')
    assert.equal(records.wireRow(core, 'meals', {...localRow, name: ''}, base.meals[0]), null,
      'essential-stripped row not sendable')
  })
  await check('1 selectable remote choice offered despite dropped field/extension', async () => {
    const cloud = makeCloud()
    cloud.snap.meals[0] = {...cloud.snap.meals[0], servings: 2}; delete cloud.snap.meals[0].grams
    cloud.rev = 8
    const base = baseData(); base.meals[0].note = 'old-extension'
    const local = clone(base); local.meals[0].kcal = 999
    const A = makeDevice(cloud, {local, base})
    try {
      await A.cli.invoke('login', {})
      const p = await A.cli.invoke('preview', 'manual')
      assert.ok(p.summary.blocked)
      const item = p.items.find(i => i.canChoose && i.scoped)
      assert.ok(item && item.allowed.includes('remote'), JSON.stringify(p.items))
      await A.cli.invoke('resolve', {id: p.id, choices: {[item.key]: 'remote'}})
      assert.equal(A.book.read().meals[0].servings, 2)
      assert.ok(!('grams' in A.book.read().meals[0]))
    } finally { A.remove() }
  })

  // 9. cloud row deletion vs local unknown extension
  await check('9 absence without a marker protects the meal and its private attachment', () => {
    const base = baseData(), local = baseData(), remote = baseData()
    local.meals[0].note = 'mine'; local.meals[0].photo = 'x.png'
    remote.meals = []
    const p = core.plan({base, local, remote})
    assert.ok(!p.ok && !p.needsApply && !p.needsPut)
    assert.ok(p.conflicts.some(c=>c.reason==='missing-remote'&&c.table==='meals'))
    assert.equal(local.meals[0].photo,'x.png')
    assert.equal(local.meals[0].note,'mine')
  })

  // 5. goalHistory cloud deletion
  await check('5 cloud goalHistory day deletion follows locally', () => {
    const base = baseData(), remote = baseData()
    delete remote.goalHistory[DATE]
    const p = core.plan({base, local: clone(base), remote})
    assert.ok(p.ok, JSON.stringify(p.conflicts))
    assert.deepEqual(Object.keys(p.local.goalHistory), [YDAY])
    const diverged = clone(base); diverged.goalHistory[DATE] = goal(2200)
    assert.ok(!core.plan({base, local: diverged, remote: clone(remote)}).ok,
      'locally diverged marker still conflicts')
    const both = clone(base); delete both.goalHistory[DATE]
    assert.ok(core.plan({base, local: both, remote: clone(remote)}).ok, 'both deleted settles')
    const repaired = settings.localSettings(clone(base), clone(base), remote, base, DATE)
    assert.deepEqual(Object.keys(repaired.data.goalHistory), [YDAY])
    assert.equal(repaired.review.historical + repaired.review.today, 0)
    const kept = settings.localSettings(clone(diverged), clone(diverged), remote, base, DATE)
    assert.ok(kept.data.goalHistory[DATE] && kept.review.today === 1, 'diverged kept + reviewed')
    const fresh = clone(base); fresh.goalHistory['2026-12-19'] = goal(2300)
    const keptFresh = settings.localSettings(clone(fresh), clone(fresh), clone(base), base, DATE)
    assert.ok(keptFresh.data.goalHistory['2026-12-19'], 'never-uploaded day kept')
  })

  // 8. reset acknowledge clears the field
  await check('8 acknowledgeLocal clears reset/cloud-deleted profile field', () => {
    const local = baseData()
    for (const cloudProfile of [{height: 175, targetWeight: null}, {height: 175}]) {
      const out = settings.acknowledgeLocal(clone(local),
        {profile: cloudProfile, goalHistory: {}}, {values: {targetWeight: null}, goal: null})
      assert.ok(!('targetWeight' in out.profile), JSON.stringify(out.profile))
      assert.equal(out.profile.height, 175)
    }
  })

  // 7. explicit deletion of snapshot-only tables uploads
  await check('7 hidden customExercises/feed/favorites deletion drops merged remote', () => {
    for (const [t, key] of [['customExercises', id(5)], ['feed', id(6)], ['favorites', 'template']]) {
      const base = baseData(), local = baseData()
      local[t] = []
      const p = core.plan({base, local, remote: clone(base), hidden: [{table: t, id: key}]})
      assert.ok(p.ok, t + ' ' + JSON.stringify(p.conflicts))
      assert.ok(p.needsPut && p.remote[t].length === 0, t + ' deletion uploads via snapshot')
    }
    const base = baseData(), local = baseData(), remote = baseData()
    local.customExercises = []; remote.customExercises[0].kcalPerHour = 999
    const p = core.plan({base, local, remote, hidden: [{table: 'customExercises', id: id(5)}]})
    assert.ok(!p.ok && !p.needsPut, 'remote-changed row not silently deleted')
  })
  await check('7 customExercises explicit delete reaches cloud and settles', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud)
    try {
      await A.cli.invoke('login', {})
      A.edit(d => { d.customExercises = [] }, [{table: 'customExercises', id: id(5)}])
      const r = await settle(A, await A.cli.invoke('preview'))
      assert.ok(!r.summary?.blocked, JSON.stringify(r))
      assert.deepEqual(cloud.snap.customExercises, [], 'cloud row deleted')
      assert.deepEqual(A.book.read().customExercises, [])
      await settle(A, await A.cli.invoke('preview'))
      assert.deepEqual(A.book.readJournal().intents, [], 'intent settled, no resurrection')
      assert.deepEqual(cloud.snap.customExercises, [])
    } finally { A.remove() }
  })

  // 2. weight re-add after tombstone
  await check('2 re-added weight re-keyed off tombstoned UUID, stale copy not', async () => {
    const cloud = makeCloud(); cloud.snap.weights = []
    cloud.markers = [{entity: 'weights', id: id(2)}]; cloud.rev = 8
    const base = baseData(); base.weights = []
    const local = baseData(); local.weights = []
    const A = makeDevice(cloud, {local, base, baseRev: 8, markers: cloud.markers})
    try {
      await A.cli.invoke('login', {})
      A.edit(d => { d.weights = [{id: id(2), date: DATE, kg: 71}] }) // renderer reuse
      const saved = A.book.read().weights[0]
      assert.notEqual(saved.id, id(2), 'new UUID minted')
      assert.ok(records.uuid(saved.id))
      A.edit(d => { d.weights = [{id: id(2), date: DATE, kg: 71.5}] }) // renderer still holds old id
      assert.equal(A.book.read().weights[0].id, saved.id, 're-key stable across saves')
      await settle(A, await A.cli.invoke('preview'))
      assert.equal(cloud.snap.weights.length, 1, 're-added weight uploaded, not swallowed')
      assert.equal(cloud.snap.weights[0].kg, 71.5)
      // A stale copy present before the save keeps its tombstoned id.
      const stale = A.cli.prepareSave({data: {...baseData()}, intents: []},
        {...baseData(), weights: [{id: id(2), date: DATE, kg: 70}]}, [])
      assert.equal(intentBook.split(stale).data.weights[0].id, id(2))
    } finally { A.remove() }
  })

  // 3+4. settings queue
  await check('3 cross-midnight head uploads profile, later draft still sends', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud)
    try {
      await A.cli.invoke('login', {})
      await A.cli.invoke('stageSettings', {values: {targetWeight: 67},
        goal: {date: YDAY, value: goal(1900)}})
      await A.cli.invoke('stageSettings', {values: {carbTarget: 160},
        goal: {date: DATE, value: goal(2050)}})
      assert.equal(A.settingsOutbox.list(A.scope).length, 2)
      const r = await A.cli.invoke('syncSettings')
      assert.equal(cloud.snap.profile.targetWeight, 67, 'head profile part uploaded')
      assert.equal(cloud.snap.profile.carbTarget, 160, 'later draft uploaded')
      assert.equal(cloud.snap.goalHistory[DATE].baseline, 2050)
      assert.equal(cloud.snap.goalHistory[YDAY].baseline, 2000, 'stale goal not written')
      const queue = A.settingsOutbox.list(A.scope)
      assert.equal(queue.length, 1)
      assert.equal(queue[0].state, 'date')
      assert.equal(queue[0].profileApplied, true)
      assert.equal(r.settings.actionable, false, 'nothing left actionable')
    } finally { A.remove() }
  })
  await check('3 review head skipped, later draft sends, head preserved', async () => {
    const cloud = makeCloud(); cloud.snap.profile.targetWeight = 65; cloud.rev = 8
    const A = makeDevice(cloud)
    try {
      await A.cli.invoke('login', {})
      await A.cli.invoke('stageSettings', {values: {targetWeight: 67}})
      const head = A.settingsOutbox.list(A.scope)[0]
      A.settingsOutbox.update(A.scope, head.id, {state: 'review'})
      await A.cli.invoke('stageSettings', {values: {carbTarget: 160}})
      const status = await A.cli.invoke('settingsStatus')
      assert.equal(status.settings.actionable, true, 'pump sees later actionable draft')
      await A.cli.invoke('syncSettings')
      assert.equal(cloud.snap.profile.carbTarget, 160, 'later draft uploaded past review head')
      assert.equal(cloud.snap.profile.targetWeight, 65, 'concurrent cloud value untouched')
      const queue = A.settingsOutbox.list(A.scope)
      assert.equal(queue.length, 1)
      assert.equal(queue[0].state, 'review')
    } finally { A.remove() }
  })
  await check('4 before=null draft heals and uploads (incl. stuck review)', async () => {
    for (const stuck of [false, true]) {
      const cloud = makeCloud(), A = makeDevice(cloud, {base: null})
      try {
        await A.cli.invoke('login', {})
        await A.cli.invoke('stageSettings', {values: {targetWeight: 67}})
        let queue = A.settingsOutbox.list(A.scope)
        assert.equal(queue[0].before, null)
        if (stuck) A.settingsOutbox.update(A.scope, queue[0].id, {state: 'review'})
        const r = await A.cli.invoke('syncSettings')
        assert.equal(r.settingsOutcome, 'observed')
        assert.equal(cloud.snap.profile.targetWeight, 67)
        assert.equal(A.settingsOutbox.list(A.scope).length, 0)
      } finally { A.remove() }
    }
    // Sequential edits across the before=null boundary merge into one draft.
    const home = fs.mkdtempSync(path.join(os.tmpdir(), 'lean-r3-store-'))
    try {
      const store = settings.store(home), scope = {owner: ownerKey, restoreEpoch: 'r3-epoch-123456'}
      store.stage(scope, {values: {targetWeight: 67}, goal: null}, null)
      store.stage(scope, {values: {targetWeight: 68}, goal: null}, baseData())
      const queue = store.list(scope)
      assert.equal(queue.length, 1)
      assert.equal(queue[0].op.values.targetWeight, 68)
      assert.equal(queue[0].before, null)
    } finally { fs.rmSync(home, {recursive: true, force: true}) }
  })

  // 6+10. renderer account: busy retry + lane backoff vs focus
  function mountAccount(preview) {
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
    const sessionState = {ok: true, mode: 'online', loggedIn: true, push: true, epoch: 1,
      revision: 0, pushState: 'live', writeBlocked: false, recordPending: 0, label: 'a'}
    const calls = [], listeners = {}
    let signalHandler = null
    const api = {status: async () => ({...sessionState}),
      preview: async arg => { calls.push(arg); return {...sessionState, ...(await preview(arg))} },
      cancel: async () => ({...sessionState}), sessions: async () => ({...sessionState, devices: []}),
      probe: async () => ({...sessionState}), onSignal: fn => { signalHandler = fn }}
    let nowMs = 0, timerSeq = 0
    const timers = [], intervals = []
    const documentStub = {hidden: false, activeElement: null, getElementById: el,
      querySelector: sel => sel === '.app' ? el('app') : null, querySelectorAll: () => [],
      addEventListener() {}, createElement: () => el('x' + Math.random())}
    const windowStub = {lean: {sync: api}, LeanAccountUI: {attachPanel() {}},
      LeanConflictUI: {mount: () => ({render() {}, forget() {}, stale() {}, note() {},
        dirty: () => false, canReceive: () => true})},
      addEventListener: (n, fn) => { (listeners[n] ||= []).push(fn) }, dispatchEvent() {}}
    const sandbox = {window: windowStub, document: documentStub, console,
      performance: {now: () => nowMs}, queueMicrotask,
      setTimeout: (fn, delay) => { const t = {id: ++timerSeq, fn, delay}; timers.push(t); return t.id },
      clearTimeout: idv => { const i = timers.findIndex(t => t.id === idv); if (i >= 0) timers.splice(i, 1) },
      setInterval: (fn, ms) => { intervals.push({fn, ms}); return intervals.length },
      clearInterval() {}, MutationObserver: class { observe() {} },
      sessionStorage: {getItem: () => null, setItem() {}, removeItem() {}}, Event: class {}}
    sandbox.globalThis = sandbox
    vm.createContext(sandbox)
    vm.runInContext(fs.readFileSync(path.join(APP, 'renderer/account.js'), 'utf8'), sandbox)
    windowStub.LeanAccount.init({isSaved: () => true, writing: () => false,
      flush: async () => true, refresh: async () => {}, reload() {}, enter() {}})
    return {account: windowStub.LeanAccount, calls, timers, intervals,
      signal: v => signalHandler?.(v), fire: n => (listeners[n] || []).forEach(fn => fn()),
      advance: ms => { nowMs += ms },
      async runTimers(limit = 80) {
        for (let i = 0; i < limit && timers.length; i++) { timers.shift().fn(); await flush() }
        await flush()
      }}
  }
  const blocked = {summary: {blocked: true, conflicts: 0, revision: 0, notice: 'x'}, items: []}
  await check('6 busy mutex collision retries promptly, not on 30s tick', async () => {
    let previews = 0
    const m = mountAccount(() => {
      previews++
      if (previews === 1) return {ok: false, message: '正在处理上次操作，请稍后再试。'}
      return blocked
    })
    await flush(); await m.runTimers()
    m.account.edited(); m.account.saved()
    await flush()
    assert.equal(previews, 1)
    assert.ok(m.timers.some(t => t.delay >= 400 && t.delay <= 5000),
      'prompt busy retry queued, delays ' + m.timers.map(t => t.delay).join(','))
    await m.runTimers()
    assert.ok(previews >= 2, 'diet sync retried without safety tick')
  })
  await check('10 focus does not bypass lane stall/backoff', async () => {
    let inbound = 0
    const m = mountAccount(arg => {
      if (arg === 'inbound-records') { inbound++; return {moreRecords: true, receivedRecords: 0, sentRecords: 0} }
      return blocked
    })
    await flush()
    m.account.routeChanged(true)
    await flush(); await m.runTimers()
    m.signal({epoch: 1, revision: 1, refresh: true})
    await flush(); await m.runTimers()
    const stalledAt = inbound
    assert.ok(stalledAt > 0 && stalledAt <= 7, 'lane backed off, got ' + stalledAt)
    m.advance(1000) // inside the no-progress backoff window
    m.fire('focus'); m.fire('visibilitychange')
    await flush(); await m.runTimers()
    assert.equal(inbound, stalledAt, 'focus/visibility must not bypass lane backoff')
    m.advance(1500) // backoff elapsed: the scheduled wake may retry
    await m.runTimers()
    assert.ok(inbound > stalledAt, 'lane retries after backoff, not only on stimulus')
    const beforeStimulus = inbound
    m.signal({epoch: 1, revision: 2, refresh: true})
    await flush(); await m.runTimers()
    assert.ok(inbound > beforeStimulus, 'revision stimulus revives lane')
  })

  // 6. settings pump: actionable past blocked head + busy retry
  await check('6 settings pump sends past blocked head and retries busy', async () => {
    const els = new Map()
    const el = name => {
      if (!els.has(name)) els.set(name, {hidden: false, textContent: '', dataset: {},
        setAttribute() {}, replaceChildren() {}, focus() {}})
      return els.get(name)
    }
    let syncCalls = 0, statusView = {count: 2, values: {}, state: 'review', head: 'h1',
      actionable: true, deferred: false, localOnly: false, review: null, unassigned: false}
    const api = {settingsStatus: async () => ({ok: true, epoch: 1, loggedIn: true, settings: statusView}),
      syncSettings: async () => {
        syncCalls++
        if (syncCalls === 1) return {ok: false, epoch: 1, loggedIn: true,
          message: '正在处理上次操作，请稍后再试。', settings: statusView}
        statusView = {...statusView, count: 1, actionable: false}
        return {ok: true, epoch: 1, loggedIn: true, settings: statusView}
      },
      onSignal() {}}
    const timers = []
    const windowStub = {lean: {sync: api}, addEventListener() {}}
    const sandbox = {window: windowStub, document: {hidden: false, getElementById: el},
      console, setTimeout: (fn, delay) => { timers.push({fn, delay}); return timers.length },
      clearTimeout() {}, setInterval: () => 1}
    sandbox.globalThis = sandbox
    vm.createContext(sandbox)
    vm.runInContext(fs.readFileSync(path.join(APP, 'renderer/settings-ui-dev.js'), 'utf8'), sandbox)
    const drafts = windowStub.LeanSettingsDrafts.create({ready: () => true, redraw() {},
      goal: () => goal(2000), preview() {}, present() {}, toast() {}})
    drafts.bind()
    await flush()
    assert.equal(syncCalls, 1, 'pump attempted despite review head (later actionable)')
    const retry = timers.find(t => t.delay >= 400 && t.delay <= 5000)
    assert.ok(retry, 'busy retry queued, delays ' + timers.map(t => t.delay).join(','))
    retry.fn(); await flush()
    assert.equal(syncCalls, 2, 'settings retry dispatched without 5s interval')
  })

  console.log(failures ? `RESULT ${failures} FAIL` : 'RESULT ALL PASS')
  process.exitCode = failures ? 1 : 0
})().catch(e => { console.error(e); process.exitCode = 1 })
