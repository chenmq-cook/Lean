'use strict'
// Multi-angle matrix: tombstone direct-delete (diverged / photo / base-less),
// missing-remote (keep local until explicitly resolved), polling under an open
// conflict, offline edit recovery, and two-device cross add/edit/delete.
// Spec: online op uploads at once, peer updates at once, cloud wins.
// Mock record-mutation cloud shared by two real sync-session devices.
const assert = require('node:assert/strict')
const fs = require('node:fs'), os = require('node:os'), path = require('node:path')
const {createHash, randomUUID} = require('node:crypto')
const APP = process.env.LEAN_WINDOWS_APP || path.join(__dirname, '..', 'windows')
const {ledger, session} = require(path.join(APP, 'main/sync-session.js'))
const intentBook = require(path.join(APP, 'main/sync-intent-book.js'))
const core = require(path.join(APP, 'renderer/lean-sync-core.js'))
const deletions = require(path.join(APP, 'main/sync-deletions.js'))
const DATE = '2026-12-18'
const id = n => '50505050-5050-4050-8050-' + String(n).padStart(12, '0')
const meal = (n, kcal = 100) => ({id: id(n), name: 'meal ' + n, date: DATE, kcal, meal: 'lunch'})
const exercise = (n, kcal = 50) => ({id: id(n), name: 'run ' + n, date: DATE, kcal, minutes: 10})
const food = (n, k = 11) => ({id: id(n), n: 'template ' + n, k})
const baseData = () => ({version: 3, meals: [meal(3)], exercises: [exercise(1)],
  weights: [{id: id(2), date: DATE, kg: 70}], customFoods: [food(4)],
  customExercises: [], feed: [], favorites: []})
const clone = x => structuredClone(x)
const owner = 'own_00000000000000000000000000000001'
const ownerKey = createHash('sha256').update('lean-sync/stable-owner-v1/' + owner).digest('hex')
let failures = 0
async function check(name, fn) {
  try { await fn(); console.log('PASS', name) }
  catch (e) { failures++; console.log('FAIL', name, '-', e.message) }
}

// ---------- unit: tombstone partition ----------
function tombstonePlan({base, local, remote, markers, kept = {}}) {
  const part = deletions.partition(core, base, local, markers, kept, remote)
  const plan = core.plan({base: part.base, local: part.local, remote})
  return {part, plan, finished: part.finish(plan, {})}
}
const marker = (entity, n) => ({entity, id: id(n)})

async function unit() {
  await check('U1 tombstone deletes locally-diverged meal, no choice', () => {
    const base = baseData(), local = baseData(); local.meals[0].kcal = 999
    const remote = baseData(); remote.meals = []
    const {part, finished} = tombstonePlan({base, local, remote, markers: [marker('meals', 3)]})
    assert.equal(part.items.length, 0)
    assert.ok(finished.ok && finished.needsApply)
    assert.equal(finished.local.meals.length, 0)
  })
  await check('U2 tombstone deletes meal carrying a photo, no choice', () => {
    const base = baseData(), local = baseData()
    local.meals[0].photo = 'data:image/png;base64,AAAA'
    const remote = baseData(); remote.meals = []
    const {part, finished} = tombstonePlan({base, local, remote, markers: [marker('meals', 3)]})
    assert.equal(part.items.length, 0)
    assert.ok(finished.ok && finished.local.meals.length === 0)
  })
  await check('U3 tombstone deletes row absent from base (unseen copy)', () => {
    const base = baseData(); base.meals = []
    const local = baseData() // meal 3 only ever existed here
    const remote = baseData(); remote.meals = []
    const {part, finished} = tombstonePlan({base, local, remote, markers: [marker('meals', 3)]})
    assert.equal(part.items.length, 0)
    assert.ok(finished.ok && finished.local.meals.length === 0 && !finished.needsPut)
  })
  await check('U4 tombstoned weight replaced on the same day without a choice', () => {
    const base = baseData(), local = baseData()
    const remote = baseData(); remote.weights = [{id: id(9), date: DATE, kg: 71}]
    const part = deletions.partition(core, base, local, [marker('weights', 2)], {}, remote)
    assert.equal(part.items.length, 0)
    const plan = core.plan({base: part.base, local: part.local, remote})
    const takeRemote = deletions.preserveWeights(part.finish(plan), {local: part.local, remote})
    assert.ok(takeRemote.ok)
    assert.deepEqual(takeRemote.local.weights, [{id: id(9), date: DATE, kg: 71}])
  })
  await check('U5 tombstone clears legacy keep-hash without re-upload', () => {
    const base = baseData(), local = baseData()
    const remote = baseData(); remote.meals = []
    const kept = {['meals:' + id(3)]: core.hash(local.meals[0])}
    const {part, finished} = tombstonePlan({base, local, remote, markers: [marker('meals', 3)], kept})
    assert.equal(part.items.length, 0)
    assert.ok(finished.ok && finished.local.meals.length === 0 && !finished.needsPut)
  })
  await check('U6 missing-remote protected for all record tables', () => {
    const rows = {meals: meal(3), exercises: exercise(1),
      weights: {id: id(2), date: DATE, kg: 70}, customFoods: food(4),
      customExercises: {id: id(5), n: 'custom run', kcalPerHour: 300},
      feed: {id: id(6), ts: 1, text: 'hi'}, favorites: 'fav-a'}
    for (const [t, row] of Object.entries(rows)) {
      const base = baseData(); base[t] = [clone(row)]
      const remote = clone(base); remote[t] = []
      const p = core.plan({base, local: clone(base), remote})
      if(['meals','exercises','weights','customFoods'].includes(t)){
        assert.ok(!p.ok && !p.needsApply && !p.needsPut && p.conflicts.some(c=>c.reason==='missing-remote'&&c.table===t))
        continue
      }
      assert.ok(p.ok, t + ' conflicts ' + JSON.stringify(p.conflicts))
      assert.ok(p.needsApply && !p.needsPut, t + ' apply/put flags')
      assert.equal(p.local[t].length, 0, t + ' row removed from plan.local')
    }
  })
  await check('U7 missing-remote diverged is a conflict (meal/weight/food)', () => {
    const edits = {meals: d => { d.meals[0].kcal = 101 },
      weights: d => { d.weights[0].kg = 71 },
      customFoods: d => { d.customFoods[0].k = 12 }}
    for (const [t, edit] of Object.entries(edits)) {
      const base = baseData(), local = baseData(); edit(local)
      const remote = baseData(); remote[t] = []
      const p = core.plan({base, local, remote})
      assert.ok(!p.ok && p.conflicts.some(c => c.reason === 'missing-remote'),
        t + ' ' + JSON.stringify(p.conflicts))
    }
  })
  await check('U8 missing-remote protects photos, uses-only and id-less weight', () => {
    const base = baseData(), remote = baseData(); remote.meals = []
    const withPhoto = baseData(); withPhoto.meals[0].photo = 'data:image/png;base64,AAAA'
    assert.equal(core.plan({base,local:withPhoto,remote}).conflicts[0].reason,'missing-remote')
    const foodBase = baseData(), foodRemote = baseData(); foodRemote.customFoods = []
    const uses = baseData(); uses.customFoods[0].uses = 5
    const p1 = core.plan({base: foodBase, local: uses, remote: foodRemote})
    assert.equal(p1.conflicts[0].reason,'missing-remote')
    const wRemote = baseData(); wRemote.weights = []
    const idless = baseData(); idless.weights = [{date: DATE, kg: 70}]
    const p2 = core.plan({base, local: idless, remote: wRemote})
    assert.equal(p2.conflicts[0].reason,'missing-remote')
  })
  await check('U9 missing-remote does not authorize a full snapshot overwrite', () => {
    const base = baseData(), local = baseData(); local.meals.push(meal(10, 111))
    const remote = baseData(); remote.meals = []
    const p = core.plan({base, local, remote})
    assert.equal(p.conflicts[0].reason,'missing-remote')
    assert.ok(!p.needsApply && !p.needsPut)
    assert.deepEqual(local.meals.map(m=>m.id),[id(3),id(10)])
  })
  await check('U10 profile field missing-remote: unchanged deletes, diverged conflicts', () => {
    const base = baseData(); base.profile = {sex: 'male', height: 175}
    const remote = baseData(); remote.profile = {sex: 'male'}
    const p = core.plan({base, local: clone(base), remote})
    assert.ok(p.ok && p.needsApply && !('height' in p.local.profile))
    const local = clone(base); local.profile.height = 176
    assert.ok(!core.plan({base, local, remote}).ok)
  })
  await check('U11 both-edit conflicts; one-side edit and cross adds merge', () => {
    const base = baseData()
    const a = baseData(); a.meals[0].kcal = 111
    const b = baseData(); b.meals[0].kcal = 222
    assert.ok(!core.plan({base, local: a, remote: b}).ok, 'both-edit conflict')
    const p1 = core.plan({base, local: clone(base), remote: b})
    assert.ok(p1.ok && p1.local.meals[0].kcal === 222 && p1.needsApply && !p1.needsPut)
    const c = baseData(); c.meals.push(meal(10))
    const d = baseData(); d.exercises.push(exercise(11))
    const p2 = core.plan({base, local: c, remote: d})
    assert.ok(p2.ok && p2.local.meals.length === 2 && p2.local.exercises.length === 2)
    const e = baseData(); e.meals.push(meal(10, 111))
    const f = baseData(); f.meals.push(meal(10, 222))
    assert.ok(!core.plan({base, local: e, remote: f}).ok, 'same id divergent add conflicts')
    const g = baseData(); g.meals.push(meal(10, 111))
    assert.ok(core.plan({base, local: e, remote: g}).ok, 'same id identical add merges')
  })
  await check('U12 missing-local unchanged still conflicts (no auto cloud delete)', () => {
    const base = baseData(), local = baseData(); local.meals = []
    const p = core.plan({base, local, remote: baseData()})
    assert.ok(!p.ok && p.conflicts.some(c => c.reason === 'missing-local'))
  })
}

// ---------- session: two devices, shared mock cloud ----------
function makeCloud(seed = baseData(), rev = 7) {
  return {snap: clone(seed), rev, markers: []}
}
function makeDevice(cloud, epoch, local = baseData(), base = baseData(), baseRev = 7) {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'lean-mx-'))
  const store = ledger(path.join(home, 'state'))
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
    reopen() { return this.readJournal().data }}
  const dev = {home, store, book, write, backups: () => archive, offline: false}
  const gate = () => { if (dev.offline)
    throw Object.assign(Error('offline'), {kind: 'network', network: true}) }
  const api = {type: 'online', stableOwnership: true, capabilities: () => ({}),
    login: async () => ({accountId: owner, label: 'person_a',
      token: 'synthetic-token-123456', expiresAt: Date.now() + 1e6}),
    revoke: async () => ({ok: true}),
    subscribe: (t, o) => new Promise(done => o.signal.addEventListener('abort', done, {once: true})),
    get: async () => { gate(); return {accountId: owner, revision: cloud.rev,
      data: clone(cloud.snap), markers: clone(cloud.markers),
      hasMarkers: cloud.markers.length > 0, recordMutation: true,
      wireHash: core.hash(cloud.snap)} },
    put: async (_, body) => { gate()
      if (cloud.rev !== body.base_revision)
        throw Object.assign(Error('stale'), {status: 409, kind: 'stale_write', revision: cloud.rev})
      cloud.snap = clone(body.data); cloud.rev++
      if(dev.losePut){dev.losePut=false;throw Object.assign(Error('lost PUT ACK'),{network:true})}
      return {ok: true, revision: cloud.rev} },
    mutateRecord: async (_, body) => { gate()
      if(dev.beforeSend){dev.beforeSend=false;throw Object.assign(Error('offline'),{network:true})}
      if (dev.receipt?.op_id === body.op_id) return dev.receipt
      const rows = cloud.snap[body.entity]
      const at = rows.findIndex(r => String(r.id).toLowerCase() === body.id)
      const current = at >= 0 ? rows[at] : null
      assert.deepEqual(current, body.expected, 'expected mismatch')
      if (body.op === 'delete') { rows.splice(at, 1)
        if (!cloud.markers.some(m => m.entity === body.entity && m.id === body.id))
          cloud.markers.push({entity: body.entity, id: body.id}) }
      else if (at >= 0) rows[at] = clone(body.row)
      else rows.push(clone(body.row))
      cloud.rev++
      dev.receipt = {ok: true, op_id: body.op_id, entity: body.entity, id: body.id,
        revision: cloud.rev, changed: true}
      if (dev.loseNext) { dev.loseNext = false; throw Object.assign(Error('lost ACK'), {network: true}) }
      return dev.receipt },
    deleteMeal: async () => { throw Error('unexpected deleteMeal') }}
  dev.restart = () => { dev.cli?.reset(); dev.cli = session({core, store, book, api}) }
  dev.restart()
  store.write({owner: ownerKey, restoreEpoch: epoch, base: clone(base), revision: baseRev})
  dev.edit = (mutate, actions = []) => {
    const doc = book.read(); mutate(doc)
    write(dev.cli.prepareSave(book.readJournal(), doc, actions))
  }
  dev.remove = () => { dev.cli.reset(); fs.rmSync(home, {recursive: true, force: true}) }
  return dev
}
async function settle(dev, ticket) {
  if (ticket.applyId) return dev.cli.invoke('apply', ticket.applyId)
  if (!ticket.id || ticket.summary?.blocked) return ticket
  const c = await dev.cli.invoke('confirm', ticket.id)
  return c.applyId ? dev.cli.invoke('apply', c.applyId) : c
}
// One renderer-style sync round. The record lane runs on wake even while a
// conflict is open (account.js runRecordLane), then ordinary preview.
async function syncOnce(dev) {
  let r = await dev.cli.invoke('preview')
  if (r.summary?.recordLane || r.summary?.blocked) {
    if (r.id) await dev.cli.invoke('cancel')
    for (let i = 0; i < 4; i++) {
      const lane = await dev.cli.invoke('preview', 'inbound-records')
      if (!lane.moreRecords && !lane.nextPage) break
    }
    r = await dev.cli.invoke('preview')
  }
  return settle(dev, r)
}
async function syncAll(...devs) {
  for (let round = 0; round < 8; round++) {
    let moved = false
    for (const dev of devs) {
      const before = core.canonical(dev.book.read())
      const r = await syncOnce(dev)
      if (r.summary?.blocked) return r
      if (r.recordFollowup || core.canonical(dev.book.read()) !== before) moved = true
    }
    if (!moved) return null
  }
  throw Error('sync did not converge')
}
// Row order may legitimately differ per device; compare as sets.
const projected = d => { const p = core.project(d)
  for (const t of Object.keys(p)) if (Array.isArray(p[t]))
    p[t] = p[t].map(r => core.canonical(r)).sort()
  return core.canonical(p) }
async function pair(cloudSeed) {
  const cloud = makeCloud(cloudSeed)
  const A = makeDevice(cloud, 'a-epoch'), B = makeDevice(cloud, 'b-epoch')
  await A.cli.invoke('login', {}); await B.cli.invoke('login', {})
  return {cloud, A, B, done: () => { A.remove(); B.remove() }}
}

async function sessions() {
  for(const peerAdded of [false,true])await check('R3 preview before weight undo respects a same-day peer, peerAdded='+peerAdded,async()=>{
    const cloud=makeCloud(),A=makeDevice(cloud,'a-epoch'),row=baseData().weights[0]
    try{
      await A.cli.invoke('login',{})
      A.edit(d=>{d.customFoods[0].k=41})
      cloud.snap.customFoods[0].k=42;cloud.rev++
      A.edit(d=>{d.weights=[]},[{table:'weights',id:DATE}])
      A.loseNext=true
      await A.cli.invoke('preview','inbound-records')
      assert.deepEqual(cloud.snap.weights,[])
      const preview=await A.cli.invoke('preview')
      if(preview.id)await A.cli.invoke('cancel')
      assert.deepEqual(A.store.read().markers,[marker('weights',2)])
      A.edit(d=>d.weights.push(clone(row)),[{table:'weights',id:DATE,undo:true}])
      const replacement=A.book.read().weights[0]
      assert.notEqual(replacement.id,row.id)
      const peer={id:id(99),date:DATE,kg:68}
      if(peerAdded){cloud.snap.weights.push(peer);cloud.rev++}
      A.restart();await A.cli.invoke('login',{})
      for(let i=0;i<3;i++)await A.cli.invoke('preview','inbound-records')
      assert.deepEqual(cloud.snap.weights,[peerAdded?peer:replacement])
      assert.deepEqual(A.book.read().weights,[replacement])
      assert.equal(A.book.readJournal().intents.length,peerAdded?1:0)
      assert.deepEqual(A.store.read().recordPending,[])
      assert.equal(cloud.rev,10)
      assert.equal(cloud.snap.customFoods[0].k,42)
      assert.equal(A.book.read().customFoods[0].k,41)
    }finally{A.remove()}
  })
  for (const table of ['meals', 'exercises', 'customFoods', 'weights']) {
    const row = baseData()[table][0], key = table === 'weights' ? DATE : row.id
    const remove = A => A.edit(d => { d[table] = [] }, [{table, id: key}])
    const field=table==='weights'?'kg':table==='customFoods'?'k':'kcal'
    if(table!=='customFoods')await check('R3 '+table+' undo after lost delete receipt drains across a different conflict',async()=>{
      const cloud=makeCloud(), A=makeDevice(cloud,'a-epoch')
      try{
        await A.cli.invoke('login',{})
        A.edit(d=>{d.customFoods[0].k=41})
        cloud.snap.customFoods[0].k=42;cloud.rev++
        remove(A)
        A.loseNext=true
        await A.cli.invoke('preview','inbound-records')
        assert.deepEqual(cloud.snap[table],[])
        assert.equal(A.store.read().recordPending.length,1)
        A.edit(d=>d[table].push(clone(row)),[{table,id:key,undo:true}])
        A.restart();await A.cli.invoke('login',{})
        for(let i=0;i<3;i++)await A.cli.invoke('preview','inbound-records')
        assert.equal(cloud.snap[table].length,1)
        const fresh=cloud.snap[table][0]
        assert.notEqual(fresh.id,row.id)
        assert.deepEqual({...fresh,id:row.id},row)
        assert.deepEqual(A.book.read()[table],[fresh])
        assert.deepEqual(A.book.readJournal().intents,[])
        assert.deepEqual(A.store.read().recordPending,[])
        assert.equal(cloud.snap.customFoods[0].k,42)
        assert.equal(A.book.read().customFoods[0].k,41)
        assert.equal(cloud.rev,10)
      }finally{A.remove()}
    })
    if(table!=='customFoods')await check('R2 '+table+' undo releases the row for scoped receive during an unrelated conflict',async()=>{
      const cloud=makeCloud(), A=makeDevice(cloud,'a-epoch')
      try{
        await A.cli.invoke('login',{})
        A.edit(d=>{d.customFoods[0].k=41})
        cloud.snap.customFoods[0].k=42;cloud.rev++
        remove(A)
        A.beforeSend=true
        await A.cli.invoke('preview','inbound-records')
        assert.equal(A.store.read().recordPending.length,1)
        A.edit(d=>d[table].push(clone(row)),[{table,id:key,undo:true}])
        A.restart();await A.cli.invoke('login',{})
        cloud.snap[table][0][field]=83;cloud.rev++
        for(let i=0;i<2;i++)await A.cli.invoke('preview','inbound-records')
        assert.equal(A.book.read()[table][0][field],83)
        assert.deepEqual(A.book.readJournal().intents,[])
        assert.equal(cloud.snap.customFoods[0].k,42)
        assert.equal(A.book.read().customFoods[0].k,41)
        assert.equal(cloud.rev,9)
      }finally{A.remove()}
    })
    await check('R1 '+table+' edit ACK lost then explicit delete retires both operations',async()=>{
      const cloud=makeCloud(), A=makeDevice(cloud,'a-epoch')
      try{
        await A.cli.invoke('login',{})
        A.edit(d=>{d[table][0][field]=77})
        A.loseNext=true
        await A.cli.invoke('preview','inbound-records')
        assert.equal(cloud.snap[table][0][field],77)
        remove(A); A.restart();await A.cli.invoke('login',{})
        await syncAll(A)
        assert.deepEqual(cloud.snap[table],[])
        assert.deepEqual(A.book.readJournal().intents,[])
        assert.equal(cloud.rev,9)
      }finally{A.remove()}
    })
    await check('R1 '+table+' lost first full PUT receipt and subsequent deletion',async()=>{
      const base=baseData();base[table]=[]
      const cloud=makeCloud(base),A=makeDevice(cloud,'a-epoch',base,base)
      try{
        await A.cli.invoke('login',{})
        A.edit(d=>d[table].push(clone(row)))
        A.losePut=true
        const preview=await A.cli.invoke('preview')
        await assert.rejects(A.cli.invoke('confirm',preview.id),{code:'network'})
        assert.equal(cloud.rev,8)
        remove(A);A.restart();await A.cli.invoke('login',{})
        await syncAll(A)
        assert.deepEqual(cloud.snap[table],[])
        assert.deepEqual(A.book.readJournal().intents,[])
        assert.equal(cloud.rev,9)
      }finally{A.remove()}
    })
    await check('R1 '+table+' unknown insert deleted on peer before replay, no blocked guard',async()=>{
      const base=baseData();base[table]=[]
      const cloud=makeCloud(base),A=makeDevice(cloud,'a-epoch',base,base)
      try{
        await A.cli.invoke('login',{})
        A.edit(d=>d[table].push(clone(row)))
        A.loseNext=true
        await A.cli.invoke('preview','inbound-records')
        remove(A)
        cloud.snap[table]=[]; cloud.rev++; cloud.markers.push({entity:table,id:row.id})
        A.restart();await A.cli.invoke('login',{})
        await syncAll(A)
        assert.deepEqual(A.book.readJournal().intents,[])
        assert.deepEqual(cloud.snap[table],[])
        assert.equal(cloud.rev,9)
      }finally{A.remove()}
    })
    if(table!=='customFoods')await check('R1 '+table+' offline undo cancels a delete which never left the device',async()=>{
      const cloud=makeCloud(),A=makeDevice(cloud,'a-epoch')
      try{
        await A.cli.invoke('login',{})
        remove(A);A.beforeSend=true
        await A.cli.invoke('preview','inbound-records')
        assert.equal(A.store.read().recordPending.length,1)
        A.edit(d=>d[table].push(clone(row)),[{table,id:key,undo:true}])
        A.restart();await A.cli.invoke('login',{})
        await syncAll(A)
        assert.deepEqual(cloud.snap[table],[row])
        assert.deepEqual(A.book.readJournal().intents,[])
        assert.equal(cloud.rev,7)
      }finally{A.remove()}
    })
    await check('R1 ' + table + ' delete after lost insert ACK, restart, replay exactly once', async () => {
      const base = baseData(); base[table] = []
      const cloud = makeCloud(base), A = makeDevice(cloud, 'a-epoch', base, base)
      try {
        await A.cli.invoke('login', {})
        A.edit(d => d[table].push(clone(row)))
        A.loseNext = true
        await A.cli.invoke('preview', 'inbound-records')
        assert.equal(cloud.rev, 8)
        assert.equal(A.store.read().recordPending.length, 1)
        remove(A)
        A.restart()
        await A.cli.invoke('login', {})
        await syncAll(A)
        assert.deepEqual(cloud.snap[table], [])
        assert.deepEqual(A.book.read()[table], [])
        assert.deepEqual(A.book.readJournal().intents, [])
        assert.equal(cloud.rev, 9)
      } finally { A.remove() }
    })
    await check('R1 ' + table + ' bound offline delete survives logout and concurrent cloud edit', async () => {
      const cloud = makeCloud(), A = makeDevice(cloud, 'a-epoch')
      try {
        await A.cli.invoke('login', {})
        await A.cli.invoke('logout')
        remove(A)
        assert.equal(cloud.rev, 7)
        cloud.snap[table][0][table === 'weights' ? 'kg' : table === 'customFoods' ? 'k' : 'kcal'] = 88
        cloud.rev++
        await A.cli.invoke('login', {})
        const p = await A.cli.invoke('preview')
        assert.equal(p.summary.blocked, false)
        assert.equal(p.summary.recordLane, true)
        await syncAll(A)
        assert.deepEqual(cloud.snap[table], [])
        assert.deepEqual(A.book.readJournal().intents, [])
      } finally { A.remove() }
    })
    if (table !== 'customFoods') await check('R1 ' + table + ' explicit undo after lost delete ACK survives a scoped poll', async () => {
      const cloud = makeCloud(), A = makeDevice(cloud, 'a-epoch')
      try {
        await A.cli.invoke('login', {})
        remove(A)
        A.loseNext = true
        await A.cli.invoke('preview', 'inbound-records')
        assert.deepEqual(cloud.snap[table], [])
        A.edit(d => d[table].push(clone(row)), [{table, id: key, undo: true}])
        await A.cli.invoke('preview', 'inbound-records')
        await syncAll(A)
        assert.equal(cloud.snap[table].length, 1)
        assert.notEqual(cloud.snap[table][0].id, row.id)
        assert.deepEqual(A.book.read()[table], cloud.snap[table])
        assert.deepEqual(A.book.readJournal().intents, [])
      } finally { A.remove() }
    })
  }
  await check('R1 offline delete template and add same name with a fresh UUID',async()=>{
    const cloud=makeCloud(),A=makeDevice(cloud,'a-epoch')
    try{
      await A.cli.invoke('login',{})
      A.edit(d=>{d.customFoods=[]},[{table:'customFoods',id:id(4)}])
      const fresh={...food(4,88),id:id(84)}
      A.edit(d=>d.customFoods.push(fresh))
      A.restart();await A.cli.invoke('login',{})
      await syncAll(A)
      assert.deepEqual(cloud.snap.customFoods,[fresh])
      assert.deepEqual(A.book.read().customFoods,[fresh])
      assert.deepEqual(A.book.readJournal().intents,[])
    }finally{A.remove()}
  })
  for(const replacement of [false,true])await check('R3 new weight stays local without proof of a free day, replacement='+replacement,async()=>{
    const local=baseData(),cloud=makeCloud()
    local.weights=[{id:id(91),date:DATE,kg:68}]
    cloud.snap.weights=replacement?[{id:id(90),date:DATE,kg:69}]:[]
    if(replacement)cloud.markers=[marker('weights',2)]
    cloud.rev++
    const remote=clone(cloud.snap.weights),A=makeDevice(cloud,'a-epoch',local)
    try{
      await A.cli.invoke('login',{})
      await A.cli.invoke('preview','inbound-records')
      assert.deepEqual(A.book.read().weights,local.weights)
      assert.deepEqual(cloud.snap.weights,remote)
      assert.equal(cloud.rev,8)
    }finally{A.remove()}
  })
  await check('R1 delete pending on old weight cannot hide a replacement UUID on same date', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud, 'a-epoch')
    try {
      await A.cli.invoke('login', {})
      A.edit(d => { d.weights = [] }, [{table: 'weights', id: DATE}])
      cloud.snap.weights = [{id: id(90), date: DATE, kg: 69}]
      cloud.markers = [marker('weights', 2)]; cloud.rev++
      await A.cli.invoke('preview', 'inbound-records')
      assert.deepEqual(A.book.read().weights, cloud.snap.weights)
      assert.deepEqual(A.book.readJournal().intents, [])
      assert.equal(cloud.rev, 8)
    } finally { A.remove() }
  })

  await check('S1 missing-remote unchanged: keep, let unrelated records sync, explicit choice resolves', async () => {
    const cloud = makeCloud(); cloud.snap.meals = []; cloud.rev = 8
    const A = makeDevice(cloud, 'a-epoch')
    try {
      await A.cli.invoke('login', {})
      A.edit(d=>d.exercises.push(exercise(96)))
      await A.cli.invoke('preview','inbound-records')
      assert.equal(A.book.read().meals.length,1)
      assert.equal(cloud.snap.meals.length,0)
      assert.ok(cloud.snap.exercises.some(r=>r.id===id(96)))
      const p = await A.cli.invoke('preview','manual')
      const item = p.items.find(i=>i.canChoose&&i.scoped)
      assert.ok(item && p.id && p.summary.blocked)
      await A.cli.invoke('resolve',{id:p.id,choices:{[item.key]:'remote'}})
      assert.equal(A.book.read().meals.length,0)
      assert.ok(A.backups()>0)
      assert.equal((await A.cli.invoke('preview','manual')).summary.blocked,false)
    } finally { A.remove() }
  })
  await check('S1b legacy weight with no UUID: never erase silently or upload, explicit local removal works', async () => {
    const base=baseData(); delete base.weights[0].id
    const cloud=makeCloud(base); cloud.snap.weights=[]; cloud.rev=8
    const A=makeDevice(cloud,'a-epoch',clone(base),clone(base),7)
    try {
      await A.cli.invoke('login',{})
      await A.cli.invoke('preview','inbound-records')
      assert.deepEqual(A.book.read().weights,base.weights)
      const p=await A.cli.invoke('preview','manual')
      const choice=p.items.find(x=>x.scoped)
      assert.deepEqual(choice.allowed,['remote'])
      await A.cli.invoke('resolve',{id:p.id,choices:{[choice.key]:'remote'}})
      assert.ok(A.backups()>0)
      assert.deepEqual(A.book.read().weights,[])
      assert.equal(cloud.rev,8)
      assert.equal((await A.cli.invoke('preview','manual')).summary.blocked,false)
    } finally { A.remove() }
  })
  await check('S2 missing-remote with a real offline edit and photo: both choices work', async () => {
    for (const side of ['remote', 'local']) {
      const cloud = makeCloud(); cloud.snap.meals = []; cloud.rev = 8
      const local = baseData(); local.meals[0].photo = 'data:image/png;base64,AAAA'
      local.meals[0].kcal = 201
      const A = makeDevice(cloud, 'a-epoch', local)
      try {
        await A.cli.invoke('login', {})
        const p = await A.cli.invoke('preview', 'manual')
        assert.ok(p.summary.blocked, 'photo divergence presented, not silently deleted')
        const item = p.items.find(i => i.canChoose && i.scoped)
        assert.ok(item && item.allowed.includes(side), JSON.stringify(p.items))
        await A.cli.invoke('resolve', {id: p.id, choices: {[item.key]: side}})
        if (side === 'remote') {
          assert.equal(A.book.read().meals.length, 0)
          assert.ok(A.backups() > 0, 'photo row backed up before removal')
        } else {
          assert.ok(cloud.snap.meals.some(m => m.id === id(3)), 're-uploaded')
          assert.ok(A.book.read().meals[0].photo, 'photo kept locally')
        }
        const after = await A.cli.invoke('preview', 'manual')
        assert.ok(!after.items?.some(i => i.canChoose && i.scoped), 'no loop')
      } finally { A.remove() }
    }
  })
  await check('S3 tombstone vs local diverged edit: cloud wins, independent add still uploads', async () => {
    const {cloud, A, B, done} = await pair()
    try {
      A.edit(d => { d.meals[0].kcal = 999; d.meals.push(meal(10, 111)) }) // unsynced
      B.edit(d => { d.meals = [] }, [{table: 'meals', id: id(3)}])
      await syncAll(B)
      assert.ok(cloud.markers.some(m => m.entity === 'meals' && m.id === id(3)))
      const r = await syncOnce(A)
      assert.ok(!r.summary?.blocked, 'no conflict for tombstoned diverged row: ' + JSON.stringify(r))
      await syncAll(A, B)
      assert.ok(!A.book.read().meals.some(m => m.id === id(3)), 'diverged copy deleted')
      assert.ok(cloud.snap.meals.some(m => m.id === id(10)), 'independent add uploaded')
      assert.ok(B.book.read().meals.some(m => m.id === id(10)), 'peer received add')
      assert.equal(projected(A.book.read()), projected(cloud.snap))
    } finally { done() }
  })
  await check('S4 tombstone vs local photo: deleted directly, no conflict', async () => {
    const {cloud, A, B, done} = await pair()
    try {
      A.edit(d => { d.meals[0].photo = 'data:image/png;base64,AAAA' })
      B.edit(d => { d.meals = [] }, [{table: 'meals', id: id(3)}])
      await syncAll(B)
      const r = await syncOnce(A)
      assert.ok(!r.summary?.blocked, JSON.stringify(r))
      assert.equal(A.book.read().meals.length, 0)
      assert.ok(A.backups() > 0, 'backed up before tombstone apply')
    } finally { done() }
  })
  await check('S5 tombstone for base-less local row: suppressed, never uploaded', async () => {
    const cloud = makeCloud(); cloud.snap.meals = []; cloud.rev = 8
    cloud.markers = [marker('meals', 3)]
    const base = baseData(); base.meals = []
    const A = makeDevice(cloud, 'a-epoch', baseData(), base, 7)
    try {
      await A.cli.invoke('login', {})
      const r = await syncOnce(A)
      assert.ok(!r.summary?.blocked, JSON.stringify(r))
      await syncAll(A)
      assert.equal(A.book.read().meals.length, 0)
      assert.equal(cloud.snap.meals.length, 0)
    } finally { A.remove() }
  })
  await check('S5b scoped intake applies tombstones but protects unmarked losses despite another conflict', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud, 'a-epoch', baseData())
    try {
      await A.cli.invoke('login', {})
      A.edit(d => {
        d.customFoods[0].k = 99
        d.meals[0].kcal = 201
        d.meals.push(meal(90))
        d.exercises[0].photo = 'local.png'
      })
      cloud.snap.customFoods[0].k = 22
      cloud.snap.meals = []; cloud.snap.exercises = []
      cloud.snap.weights = [{id: id(91), date: DATE, kg: 68}]
      cloud.markers = [marker('meals', 3), marker('meals', 90), marker('weights', 2)]
      cloud.rev++
      assert.ok((await A.cli.invoke('preview', 'manual')).summary.blocked)
      const first = await A.cli.invoke('preview', 'inbound-records')
      assert.equal(first.receivedRecords, 3)
      assert.deepEqual(A.book.read().meals, [])
      assert.equal(A.book.read().exercises[0].photo,'local.png')
      assert.deepEqual(A.book.read().weights, cloud.snap.weights)
      assert.equal(A.book.read().customFoods[0].k, 99)
      assert.ok(A.backups())
      const again = await A.cli.invoke('preview', 'inbound-records')
      assert.equal(again.localChanged, false)
      assert.equal(again.sentRecords, 0)
    } finally { A.remove() }
  })
  await check('S5c both deleted without a marker settles the saved delete exactly once', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud, 'a-epoch', baseData())
    try {
      await A.cli.invoke('login', {})
      A.edit(d => { d.meals = [] }, [{table: 'meals', id: id(3)}])
      cloud.snap.meals = []; cloud.rev++
      await syncAll(A)
      assert.deepEqual(A.book.readJournal().intents, [])
      assert.deepEqual(A.book.read().meals, [])
      assert.equal(cloud.rev, 8)
    } finally { A.remove() }
  })
  await check('S5d cloud tombstone retires a lost-ACK upsert before replay', async () => {
    const cloud = makeCloud(), A = makeDevice(cloud, 'a-epoch')
    try {
      await A.cli.invoke('login', {})
      A.edit(d => { d.meals[0].kcal = 888 })
      const meta = A.store.read()
      A.store.write({...meta, recordPending: [{owner: meta.owner, epoch: meta.restoreEpoch,
        key: id(3), evidence: 'test', body: {op_id: randomUUID(), entity: 'meals',
          id: id(3), base_revision: 7, op: 'upsert', expected: meal(3), row: meal(3, 888)}}]})
      cloud.snap.meals = []; cloud.markers = [marker('meals', 3)]; cloud.rev++
      const result = await A.cli.invoke('preview', 'inbound-records')
      assert.equal(result.sentRecords, 0)
      assert.deepEqual(A.store.read().recordPending, [])
      assert.deepEqual(A.book.read().meals, [])
      assert.equal(cloud.rev, 8)
    } finally { A.remove() }
  })
  await check('S6 polling under open conflict: independent in/out moves, conflict untouched, then resolves', async () => {
    const {cloud, A, B, done} = await pair()
    try {
      A.edit(d => { d.customFoods[0].k = 99 }) // unsynced
      B.edit(d => { d.customFoods[0].k = 25 })
      await syncAll(B)
      const p = await A.cli.invoke('preview', 'manual')
      assert.ok(p.summary.blocked && p.items.some(i => i.canChoose && i.scoped),
        'conflict presented')
      // Peer keeps working; A polls repeatedly (auto preview + lane).
      B.edit(d => { d.meals.push(meal(12, 121)); d.exercises[0].kcal = 66 })
      await syncAll(B)
      A.edit(d => { d.meals.push(meal(13, 131)) }) // independent outbound
      for (let i = 0; i < 3; i++) await syncOnce(A)
      assert.ok(A.book.read().meals.some(m => m.id === id(12)), 'inbound applied under conflict')
      assert.equal(A.book.read().exercises[0].kcal, 66, 'inbound edit applied')
      assert.ok(cloud.snap.meals.some(m => m.id === id(13)), 'outbound uploaded under conflict')
      assert.equal(A.book.read().customFoods[0].k, 99, 'local conflict value preserved')
      assert.equal(cloud.snap.customFoods[0].k, 25, 'cloud conflict value preserved')
      const p2 = await A.cli.invoke('preview', 'manual')
      const item = p2.items.find(i => i.canChoose && i.scoped)
      assert.ok(item, 'conflict still presentable after polling')
      await A.cli.invoke('resolve', {id: p2.id, choices: {[item.key]: 'remote'}})
      await syncAll(A, B)
      assert.equal(A.book.read().customFoods[0].k, 25)
      assert.equal(projected(A.book.read()), projected(cloud.snap))
      assert.equal(projected(B.book.read()), projected(cloud.snap))
    } finally { done() }
  })
  await check('S7 offline add/edit/delete recover on reconnect and converge', async () => {
    const {cloud, A, B, done} = await pair()
    try {
      A.offline = true
      A.edit(d => { d.meals.push(meal(10, 111)); d.exercises[0].kcal = 77; d.weights = [] },
        [{table: 'weights', id: DATE}])
      await assert.rejects(A.cli.invoke('preview'), 'offline preview fails')
      assert.equal(A.book.read().meals.length, 2, 'offline edits intact locally')
      B.edit(d => { d.meals.push(meal(12, 121)); d.customFoods[0].k = 33 })
      await syncAll(B)
      A.offline = false
      await syncAll(A, B)
      assert.ok(cloud.snap.meals.some(m => m.id === id(10)), 'offline add uploaded')
      assert.equal(cloud.snap.exercises[0].kcal, 77, 'offline edit uploaded')
      assert.equal(cloud.snap.weights.length, 0, 'offline delete propagated')
      assert.ok(cloud.markers.some(m => m.entity === 'weights' && m.id === id(2)))
      assert.ok(A.book.read().meals.some(m => m.id === id(12)), 'peer add received')
      assert.equal(A.book.read().customFoods[0].k, 33)
      assert.equal(B.book.read().weights.length, 0, 'peer received delete')
      assert.equal(projected(A.book.read()), projected(cloud.snap))
      assert.equal(projected(B.book.read()), projected(cloud.snap))
    } finally { done() }
  })
  await check('S8 offline same-row edit vs peer edit: conflict on reconnect, independent row still flows', async () => {
    const {cloud, A, B, done} = await pair()
    try {
      A.offline = true
      A.edit(d => { d.meals[0].kcal = 111 })
      B.edit(d => { d.meals[0].kcal = 222; d.meals.push(meal(12, 121)) })
      await syncAll(B)
      A.offline = false
      await syncOnce(A) // lane round under conflict
      assert.ok(A.book.read().meals.some(m => m.id === id(12)), 'independent inbound applied')
      assert.equal(A.book.read().meals.find(m => m.id === id(3)).kcal, 111, 'local edit kept')
      assert.equal(cloud.snap.meals.find(m => m.id === id(3)).kcal, 222, 'cloud edit kept')
      const p = await A.cli.invoke('preview', 'manual')
      const item = p.items.find(i => i.canChoose && i.scoped)
      assert.ok(item, 'conflict presented: ' + JSON.stringify(p.items))
      await A.cli.invoke('resolve', {id: p.id, choices: {[item.key]: 'local'}})
      await syncAll(A, B)
      assert.equal(cloud.snap.meals.find(m => m.id === id(3)).kcal, 111)
      assert.equal(B.book.read().meals.find(m => m.id === id(3)).kcal, 111, 'peer updated')
    } finally { done() }
  })
  await check('S9 two-device cross add/edit/delete interleaved, converge each step', async () => {
    const {cloud, A, B, done} = await pair()
    try {
      const steps = [
        [A, d => d.meals.push(meal(10, 111)), []],
        [B, d => d.exercises.push(exercise(11, 66)), []],
        [A, d => { d.weights[0].kg = 71 }, []],
        [B, d => { d.customFoods[0].k = 44 }, []],
        [A, d => { d.meals = d.meals.filter(m => m.id !== id(3)) },
          [{table: 'meals', id: id(3)}]],
        [B, d => { d.exercises = d.exercises.filter(e => e.id !== id(1)) },
          [{table: 'exercises', id: id(1)}]],
        [A, d => d.customFoods.push(food(20, 55)), []],
        [B, d => d.meals.push(meal(21, 121)), []],
      ]
      for (const [dev, mutate, actions] of steps) {
        dev.edit(mutate, actions)
        await syncAll(A, B)
        assert.equal(projected(A.book.read()), projected(cloud.snap), 'A == cloud')
        assert.equal(projected(B.book.read()), projected(cloud.snap), 'B == cloud')
      }
      const ids = cloud.snap.meals.map(m => m.id)
      assert.equal(new Set(ids).size, ids.length, 'no duplicate meals')
      assert.ok(!ids.includes(id(3)) && ids.includes(id(10)) && ids.includes(id(21)))
    } finally { done() }
  })
  await check('S10 re-adding a tombstoned UUID is suppressed (no resurrection)', async () => {
    const {cloud, A, B, done} = await pair()
    try {
      B.edit(d => { d.meals = [] }, [{table: 'meals', id: id(3)}])
      await syncAll(A, B)
      assert.equal(A.book.read().meals.length, 0)
      A.edit(d => d.meals.push(meal(3, 555))) // same UUID re-created
      await syncAll(A, B)
      assert.ok(!cloud.snap.meals.some(m => m.id === id(3)), 'cloud stays deleted')
      assert.ok(!A.book.read().meals.some(m => m.id === id(3)), 'local copy suppressed')
    } finally { done() }
  })
  await check('S11 simultaneous cross adds both survive (no snapshot clobber)', async () => {
    const {cloud, A, B, done} = await pair()
    try {
      A.edit(d => d.meals.push(meal(10, 111)))
      B.edit(d => d.meals.push(meal(12, 121)))
      await syncAll(A, B)
      for (const doc of [A.book.read(), B.book.read(), cloud.snap]) {
        assert.ok(doc.meals.some(m => m.id === id(10)) && doc.meals.some(m => m.id === id(12)),
          'both adds present everywhere')
      }
    } finally { done() }
  })
}

;(async () => {
  if (process.argv[2] === '--android-roundtrip') {
    // Exchange actual JVM outbox output and Windows record mutations.
    const file = process.argv[3], input = JSON.parse(fs.readFileSync(file))
    const cloud = makeCloud(input.remote, input.revision)
    const pc = makeDevice(cloud, 'roundtrip-epoch-123', input.base, input.base, 7)
    try {
      await pc.cli.invoke('login', {})
      await syncAll(pc)
      assert.equal(pc.book.read().meals.find(x => x.id === input.added)?.kcal, 232)
      pc.edit(d => { d.meals = d.meals.filter(x => x.id !== input.added); d.meals.push(meal(42, 123)) },
        [{table: 'meals', id: input.added}])
      await syncAll(pc)
      assert.ok(cloud.markers.some(m => m.entity === 'meals' && m.id === input.added))
      fs.writeFileSync(file, JSON.stringify({revision: cloud.rev, remote: {...cloud.snap, _tombstones: cloud.markers}}))
    } finally { pc.remove() }
    return
  }
  await unit()
  await sessions()
  console.log(failures ? `RESULT ${failures} FAIL` : 'RESULT ALL PASS')
  process.exitCode = failures ? 1 : 0
})().catch(e => { console.error(e); process.exitCode = 1 })
