'use strict'
// Targeted matrix for android lean-sync-core plan(): cloud-missing rows,
// photo rows, old==null rows, same-name/different-id, cross add/edit/delete.
// No network, no production ledger.
const assert = require('node:assert/strict')
const path = require('node:path')
const core = require(path.join(__dirname, '..', '..', 'android', 'assets', 'renderer', 'lean-sync-core.js'))

const DAY = '2026-12-18'
const A = '11111111-1111-4111-8111-111111111111'
const B = '22222222-2222-4222-8222-222222222222' // same name+kcal as A
const C = '33333333-3333-4333-8333-333333333333'
const D = '44444444-4444-4444-8444-444444444444'
const meal = (id, kcal = 144, name = '剑盾面包') => ({id, name, date: DAY, meal: 'breakfast',
  kcal, carbs: 21.7, fat: 1.2, protein: 9, servings: 1, grams: 0, ts: 1766000000000})
const doc = (meals = [], extra = {}) => ({version: 3, meals, exercises: [], weights: [],
  customFoods: [], ...extra})
const ids = rows => rows.map(r => r.id)
let failures = 0
function check(name, fn) {
  try { fn(); console.log('PASS', name) }
  catch (e) { failures++; console.log('FAIL', name, '-', e.message) }
}

check('missing meal protected alongside same-name neighbor', () => {
  const r = core.plan({base: doc([meal(A), meal(B)]), local: doc([meal(A), meal(B)]), remote: doc([meal(B)])})
  assert.equal(r.ok,false)
  assert.equal(r.local,null)
  assert.equal(r.needsApply,false)
  assert.equal(r.needsPut,false)
  assert.deepEqual(r.conflicts.map(c=>c.reason),Array(1).fill('missing-remote'))
})

check('missing meal on repeated read remains local', () => {
  const remote = doc([meal(B)])
  const local = doc([meal(A), meal(B)])
  const base = doc([meal(A), meal(B)])
  assert.equal(core.plan({base,local,remote}).ok,false)
  const r = core.plan({base,local,remote})
  assert.deepEqual(ids(local.meals),[A,B])
  assert.equal(r.ok,false)
  assert.equal(r.local,null)
  assert.equal(r.needsApply,false)
  assert.equal(r.needsPut,false)
  assert.deepEqual(r.conflicts.map(c=>c.reason),Array(1).fill('missing-remote'))
})

check('missing-remote locally edited: genuine conflict, not silent delete', () => {
  const r = core.plan({base: doc([meal(A), meal(B)]), local: doc([meal(A, 200), meal(B)]), remote: doc([meal(B)])})
  assert.equal(r.ok, false)
  assert.deepEqual(r.conflicts.map(c => c.reason), ['missing-remote'])
})

check('photo row protected when cloud copy missing', () => {
  const withPhoto = {...meal(A), photo: 'meal-a.jpg'}
  const r = core.plan({base: doc([meal(A), meal(B)]), local: doc([withPhoto, meal(B)]), remote: doc([meal(B)])})
  assert.equal(r.ok,false)
  assert.equal(r.local,null)
  assert.equal(r.needsApply,false)
  assert.equal(r.needsPut,false)
  assert.deepEqual(r.conflicts.map(c=>c.reason),Array(1).fill('missing-remote'))
})

check('missing-remote photo row locally edited kcal: conflict', () => {
  const edited = {...meal(A, 200), photo: 'meal-a.jpg'}
  const r = core.plan({base: doc([meal(A)]), local: doc([edited]), remote: doc([])})
  assert.equal(r.ok, false)
  assert.deepEqual(r.conflicts.map(c => c.reason), ['missing-remote'])
})

check('both sides deleted the row: ok no-op, no missing-local conflict', () => {
  const r = core.plan({base: doc([meal(A), meal(B)]), local: doc([meal(B)]), remote: doc([meal(B)])})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.deepEqual(ids(r.local.meals), [B])
  assert.equal(r.needsApply, false)
  assert.equal(r.needsPut, false)
})

check('local delete only (remote unchanged): missing-local conflict, never silent', () => {
  const r = core.plan({base: doc([meal(A), meal(B)]), local: doc([meal(B)]), remote: doc([meal(A), meal(B)])})
  assert.equal(r.ok, false)
  assert.deepEqual(r.conflicts.map(c => c.reason), ['missing-local'])
})

check('local delete vs cloud edit: conflict', () => {
  const r = core.plan({base: doc([meal(A)]), local: doc([]), remote: doc([meal(A, 200)])})
  assert.equal(r.ok, false)
  assert.equal(r.conflicts.length, 1)
})

check('old==null cloud add: adopted locally', () => {
  const r = core.plan({base: doc([]), local: doc([]), remote: doc([meal(A)])})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.deepEqual(ids(r.local.meals), [A])
  assert.equal(r.needsApply, true)
})

check('old==null local add: pushed to remote', () => {
  const r = core.plan({base: doc([]), local: doc([meal(A)]), remote: doc([])})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.deepEqual(ids(r.remote.meals), [A])
  assert.equal(r.needsPut, true)
})

check('old==null both add same id same content: ok single row', () => {
  const r = core.plan({base: doc([]), local: doc([meal(A)]), remote: doc([meal(A)])})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.deepEqual(ids(r.local.meals), [A])
})

check('old==null both add same id different content: conflict', () => {
  const r = core.plan({base: doc([]), local: doc([meal(A, 200)]), remote: doc([meal(A, 300)])})
  assert.equal(r.ok, false)
  assert.deepEqual(r.conflicts.map(c => c.reason), ['concurrent-edit'])
})

check('same-name different-id: local add beside cloud row, both kept and pushed', () => {
  const r = core.plan({base: doc([meal(A)]), local: doc([meal(A), meal(B)]), remote: doc([meal(A)])})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.deepEqual(ids(r.local.meals).sort(), [A, B].sort())
  assert.deepEqual(ids(r.remote.meals).sort(), [A, B].sort())
})

check('same-name different-id both devices add independently: both kept', () => {
  const r = core.plan({base: doc([]), local: doc([meal(A)]), remote: doc([meal(B)])})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.deepEqual(ids(r.local.meals).sort(), [A, B].sort())
  assert.deepEqual(ids(r.remote.meals).sort(), [A, B].sort())
})

check('customFoods missing local use counter on peer does not block a nutrient edit', () => {
  const food = {id: A, n: '面包', k: 144, c: 21.7, f: 1.2, p: 9, g: 60}
  const base = doc([], {customFoods: [{...food, uses: 2}]})
  const r = core.plan({base, local: base, remote: doc([], {customFoods: [{...food, k: 160}]})})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.equal(r.local.customFoods[0].k, 160)
  assert.equal(r.local.customFoods[0].uses, 2)
})

check('customFoods same-name different-id independent adds, same content: one row', () => {
  const food = id => ({id, n: '剑盾面包', k: 144, c: 21.7, f: 1.2, p: 9, g: 60})
  const r = core.plan({base: doc([]), local: doc([], {customFoods: [food(A)]}),
    remote: doc([], {customFoods: [food(B)]})})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.equal(r.local.customFoods.length, 1)
  assert.equal(r.remote.customFoods.length, 1)
})

check('customFoods same-name different-id, different content: same-name conflict', () => {
  const food = (id, k) => ({id, n: '剑盾面包', k, c: 21.7, f: 1.2, p: 9, g: 60})
  const r = core.plan({base: doc([]), local: doc([], {customFoods: [food(A, 144)]}),
    remote: doc([], {customFoods: [food(B, 200)]})})
  assert.equal(r.ok, false)
  assert.deepEqual(r.conflicts.map(c => c.reason), ['same-name'])
})

check('weight protected when cloud copy missing', () => {
  const w = {id: A, date: DAY, kg: 64.3}
  const r = core.plan({base: doc([], {weights: [w]}), local: doc([], {weights: [w]}), remote: doc([])})
  assert.equal(r.ok,false)
  assert.equal(r.local,null)
  assert.equal(r.needsApply,false)
  assert.equal(r.needsPut,false)
  assert.deepEqual(r.conflicts.map(c=>c.reason),Array(1).fill('missing-remote'))
})

check('exercise and custom food protected together', () => {
  const ex = {id: A, name: '跑步', date: DAY, minutes: 30, qty: 0, unit: '', kcal: 300, ts: 1766000000000}
  const food = {id: B, n: '剑盾面包', k: 144, c: 21.7, f: 1.2, p: 9, g: 60}
  const r = core.plan({base: doc([], {exercises: [ex], customFoods: [food]}),
    local: doc([], {exercises: [ex], customFoods: [food]}), remote: doc([])})
  assert.equal(r.ok,false)
  assert.equal(r.local,null)
  assert.equal(r.needsApply,false)
  assert.equal(r.needsPut,false)
  assert.deepEqual(r.conflicts.map(c=>c.reason),Array(2).fill('missing-remote'))
})

check('favorites missing-remote unchanged: removed locally', () => {
  const r = core.plan({base: doc([], {favorites: ['剑盾面包', '牛肉面']}),
    local: doc([], {favorites: ['剑盾面包', '牛肉面']}), remote: doc([], {favorites: ['牛肉面']})})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.deepEqual(r.local.favorites, ['牛肉面'])
})

check('cross add/edit after explicit deletion filtered from base and local', () => {
  // The native marker consumer filtered B before merging.
  const r = core.plan({
    base: doc([meal(A), meal(D, 100, '牛肉面')]),
    local: doc([meal(A), meal(D, 120, '牛肉面'), meal(C, 50, '红提')]),
    remote: doc([meal(A, 200), meal(D, 100, '牛肉面')])})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  const byId = Object.fromEntries(r.local.meals.map(m => [m.id, m.kcal]))
  assert.deepEqual(byId, {[A]: 200, [C]: 50, [D]: 120})
  assert.deepEqual(ids(r.remote.meals).sort(), [A, C, D].sort())
  assert.equal(r.needsApply, true)
  assert.equal(r.needsPut, true)
})

check('cross with one genuine conflict: whole plan closed, nothing half-applied', () => {
  const r = core.plan({
    base: doc([meal(A), meal(B)]),
    local: doc([meal(A, 200), meal(B), meal(C, 50, '红提')]),
    remote: doc([meal(A, 300)])}) // A both-edit + B cloud-deleted
  assert.equal(r.ok, false)
  assert.equal(r.local, null)
  assert.equal(r.remote, null)
})

check('both-edit conflict resolved by choice, re-plan clean', () => {
  const base = doc([meal(A)]), local = doc([meal(A, 200)]), remote = doc([meal(A, 300)])
  const first = core.plan({base, local, remote})
  assert.equal(first.ok, false)
  const key = first.conflicts[0].key
  assert.ok(key, 'conflict carries a choice key')
  const r = core.plan({base, local, remote, choices: {[key]: 'local'}})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.equal(r.local.meals[0].kcal, 200)
  assert.equal(r.remote.meals[0].kcal, 200)
  const again = core.plan({base: r.remote, local: r.local, remote: r.remote})
  assert.equal(again.ok, true)
  assert.equal(again.needsApply, false)
  assert.equal(again.needsPut, false)
})

check('two missing meals protected together', () => {
  const r = core.plan({base: doc([meal(A), meal(B), meal(C, 50, '红提')]),
    local: doc([meal(A), meal(B), meal(C, 50, '红提')]), remote: doc([meal(C, 50, '红提')])})
  assert.equal(r.ok,false)
  assert.equal(r.local,null)
  assert.equal(r.needsApply,false)
  assert.equal(r.needsPut,false)
  assert.deepEqual(r.conflicts.map(c=>c.reason),Array(2).fill('missing-remote'))
})

check('profile field missing-remote unchanged: removed locally, no resurrect', () => {
  const prof = {sex: 'male', age: 25, height: 175, activity: 1.375, deficit: 500}
  const r = core.plan({base: doc([], {profile: prof}), local: doc([], {profile: {...prof}}),
    remote: doc([], {profile: {sex: 'male', age: 25, height: 175, activity: 1.375}})})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.equal('deficit' in r.local.profile, false)
  assert.equal(r.needsApply, true)
})


check('partial-item: optional field deletion is an ordinary cloud edit', () => {
  const slim = meal(A); delete slim.grams; delete slim.carbs; delete slim.fat
  const r = core.plan({base: doc([meal(A)]), local: doc([meal(A)]), remote: doc([slim])})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.equal('grams' in r.local.meals[0], false)
  assert.equal(r.local.meals[0].kcal, 144)
  const ex = {id: B, name: '跑步', date: DAY, qty: 5, unit: 'km', kcal: 300, ts: 1766000000000}
  const exMinutes = {id: B, name: '跑步', date: DAY, minutes: 30, kcal: 300, ts: 1766000000000}
  const r2 = core.plan({base: doc([], {exercises: [ex]}), local: doc([], {exercises: [ex]}),
    remote: doc([], {exercises: [exMinutes]})})
  assert.equal(r2.ok, true, JSON.stringify(r2.conflicts))
  assert.equal(r2.local.exercises[0].minutes, 30)
  assert.equal('qty' in r2.local.exercises[0], false)
})

check('partial-item: essential field stripped still blocks', () => {
  const blank = {...meal(A), name: ''}
  const r = core.plan({base: doc([meal(A)]), local: doc([meal(A)]), remote: doc([blank])})
  assert.equal(r.ok, false)
  assert.deepEqual(r.conflicts.map(c => c.reason), ['partial-item'])
  const noKg = {id: B, date: DAY}
  const w = {id: B, date: DAY, kg: 64.3}
  const r2 = core.plan({base: doc([], {weights: [w]}), local: doc([], {weights: [w]}),
    remote: doc([], {weights: [noKg]})})
  assert.equal(r2.ok, false)
})

check('goalHistory cloud-deleted marker: local follows, no resurrect', () => {
  const g1 = {baseline: 2400, deficit: 500, exerciseCredit: 0, kcalFuzz: 100, kcalLow: 70}
  const g2 = {...g1, deficit: 300}
  const base = doc([], {goalHistory: {'2026-12-17': g1, [DAY]: g2}})
  const local = doc([], {goalHistory: {'2026-12-17': {...g1}, [DAY]: {...g2}}})
  const remote = doc([], {goalHistory: {'2026-12-17': {...g1}}})
  const r = core.plan({base, local, remote})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.deepEqual(Object.keys(r.local.goalHistory), ['2026-12-17'])
  assert.equal(r.needsApply, true)
  assert.equal(r.needsPut, false)
  const again = core.plan({base: remote, local: r.local, remote: r.remote})
  assert.equal(again.ok, true, JSON.stringify(again.conflicts))
  assert.equal(again.needsPut, false)
})

check('goalHistory locally diverged marker vs cloud deletion: conflict', () => {
  const g1 = {baseline: 2400, deficit: 500, exerciseCredit: 0, kcalFuzz: 100, kcalLow: 70}
  const g2 = {...g1, deficit: 300}
  const r = core.plan({
    base: doc([], {goalHistory: {[DAY]: g1}}),
    local: doc([], {goalHistory: {[DAY]: g2}}),
    remote: doc([], {goalHistory: {}})})
  assert.equal(r.ok, false)
  assert.deepEqual(r.conflicts.map(c => c.reason), ['missing-marker'])
})

check('hidden customExercises/feed/favorites delete uploads via snapshot', () => {
  const ce = {id: A, n: '跑步', kcalPerHour: 600}
  const feedRow = {id: B, ts: 1766000000000, text: '打卡'}
  const base = doc([], {customExercises: [ce], feed: [feedRow], favorites: ['梨', '苹果']})
  const local = doc([], {customExercises: [], feed: [], favorites: ['苹果']})
  const remote = doc([], {customExercises: [{...ce}], feed: [{...feedRow}], favorites: ['梨', '苹果']})
  const r = core.plan({base, local, remote, hidden: [
    {table: 'customExercises', id: A}, {table: 'feed', id: B}, {table: 'favorites', id: '梨'}]})
  assert.equal(r.ok, true, JSON.stringify(r.conflicts))
  assert.deepEqual(r.remote.customExercises, [])
  assert.deepEqual(r.remote.feed, [])
  assert.deepEqual(r.remote.favorites, ['苹果'])
  assert.equal(r.needsPut, true)
})

check('hidden delete vs cloud edit: hidden-divergence, never silent upload', () => {
  const ce = {id: A, n: '跑步', kcalPerHour: 600}
  const r = core.plan({
    base: doc([], {customExercises: [ce]}),
    local: doc([], {customExercises: []}),
    remote: doc([], {customExercises: [{...ce, kcalPerHour: 650}]}),
    hidden: [{table: 'customExercises', id: A}]})
  assert.equal(r.ok, false)
  assert.deepEqual(r.conflicts.map(c => c.reason), ['hidden-divergence'])
})

check('local extensions protected', () => {
  const food = {id: A, n: '剑盾面包', k: 144, c: 21.7, f: 1.2, p: 9, g: 60}
  const r = core.plan({
    base: doc([], {customFoods: [{...food, uses: 2}]}),
    local: doc([], {customFoods: [{...food, uses: 9, photo: 'food.jpg', note: '本地备注'}]}),
    remote: doc([])})
  assert.equal(r.ok,false)
  assert.equal(r.local,null)
  assert.equal(r.needsApply,false)
  assert.equal(r.needsPut,false)
  assert.deepEqual(r.conflicts.map(c=>c.reason),Array(1).fill('missing-remote'))
})

if (failures) { console.log(failures + ' FAIL'); process.exit(1) }
console.log('ALL PASS')
