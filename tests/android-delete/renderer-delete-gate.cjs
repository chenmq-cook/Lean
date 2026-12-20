'use strict'
// Renderer gate: a meal with a pending delete intent must vanish from the
// list and every total immediately (same name, different id stays), and no
// "需核对" delete state may be rendered for it. Round-1 review regressions:
// uppercase status keys, same-name re-add merging into the hidden row,
// recent chips offering the deleted row, and optimistic tap feedback with
// rollback when native never confirms.
const fs = require('node:fs'), vm = require('node:vm'), assert = require('node:assert/strict')
const path = require('node:path')
const source = fs.readFileSync(path.join(__dirname, '../../android/assets/renderer/app.js'), 'utf8')
const A = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const B = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const C = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc'
const DAY = '2026-12-18'
let status = {}
let toasts = [], renders = 0, uidSeq = 0
const chipsBox = { children: [], set innerHTML(v) { if (v === '') this.children = [] },
  appendChild(el) { this.children.push(el) } }
const scope = vm.createContext({
  state: { meals: [] },
  viewDate: DAY,
  window: { lean: { sync: { mealDeletionStatus: () => status } } },
  setTimeout: (fn, ms) => { const t = setTimeout(fn, ms); t.unref(); return t },
  clearTimeout,
  toast: msg => toasts.push(msg),
  save: () => {},
  uid: () => '44444444-4444-4444-8444-' + String(++uidSeq).padStart(12, '0'),
  $: () => chipsBox,
  document: { createElement: () => ({ className: '', textContent: '', title: '' }) },
  bindQuick: () => {},
  renderToday: () => { renders++; run('refreshMealDeletions()') },
  renderStats: () => { renders++ },
})
function extract(name) {
  const oneLine = source.match(new RegExp('^function ' + name + '\\([^)]*\\) \\{[^\\n]*\\}$', 'm'))
  if (oneLine) return oneLine[0]
  const m = source.match(new RegExp('^function ' + name + '\\([^)]*\\) \\{[^]*?^\\}', 'm'))
  assert.ok(m, 'missing ' + name + ' in app.js')
  return m[0]
}
const helpers = ['refreshMealDeletions', 'beginOptimisticMealDeletion',
  'rollbackOptimisticMealDeletion', 'leanMealDeletionFailed',
  'mealDeletionPending', 'visibleMeals', 'mealsOf', 'totalsOf',
  'recordedIntake', 'round1', 'round2', 'amountLabel', 'foodRatio',
  'gramsOf', 'validAmount', 'addFoodEntry', 'renderChips']
  .map(extract).join('\n')
vm.runInContext(
  'let mealDeletionCache = {}\nconst optimisticMealDeletions = new Map()\n' + helpers,
  scope)
const run = code => vm.runInContext(code, scope)
const meal = (id, name = '剑盾面包', kcal = 144) =>
  ({ id, date: DAY, name, meal: 'breakfast', kcal, carbs: 21.7, fat: 1.2, protein: 9, servings: 1, grams: 0 })
const reset = meals => { scope.state.meals = meals; status = {}; run('refreshMealDeletions()') }

// Before any delete: both rows count.
reset([meal(A), meal(B)])
assert.equal(run(`mealsOf("${DAY}").length`), 2)
assert.equal(run(`totalsOf(mealsOf("${DAY}")).kcal`), 288)
// One tap on A: native registers the pending intent; renderer refreshes.
status = { [A]: 'pending' }; run('refreshMealDeletions()')
assert.deepEqual(run(`mealsOf("${DAY}").map(m => m.id)`), [B], 'deleted row leaves the list at once')
assert.equal(run(`totalsOf(mealsOf("${DAY}")).kcal`), 144, 'deleted kcal leaves the total at once')
assert.equal(run(`recordedIntake("${DAY}")`), 144, 'stats intake excludes the deleted row')
// A legacy stuck "review" intent is also hidden, never shown as 需核对.
status = { [A]: 'review' }; run('refreshMealDeletions()')
assert.deepEqual(run(`mealsOf("${DAY}").map(m => m.id)`), [B])
// No delete-review affordance remains in the meal list renderer.
assert.ok(!source.includes("del.textContent='需核对'"), 'meal delete button must not render 需核对')
assert.ok(!source.includes('重新核对这条饮食'), 'no re-review delete dialog text')
console.log('PASS renderer: pending delete vanishes from list+totals, same-name row stays, no 需核对 delete state')

// 中3: native status keyed by the row's uppercase id spelling still hides it.
reset([meal(A.toUpperCase()), meal(B)])
status = { [A.toUpperCase()]: 'pending' }; run('refreshMealDeletions()')
assert.deepEqual(run(`mealsOf("${DAY}").map(m => m.id)`), [B],
  'uppercase status key hides the row')
assert.equal(run(`totalsOf(mealsOf("${DAY}")).kcal`), 144)
console.log('PASS renderer 中3: uppercase id delete disappears from list+totals')

// 高1: re-adding the same food must not merge into the hidden pending row.
const food = `{ n: '剑盾面包', k: 144, c: 21.7, f: 1.2, p: 9, per: true, u: '份' }`
reset([meal(A), meal(C, '牛肉面', 700)])
status = { [A]: 'pending' }; run('refreshMealDeletions()')
assert.equal(run(`addFoodEntry(${food}, 1, 'breakfast')`), true)
assert.equal(scope.state.meals.length, 3, 're-add creates a fresh row, not a merge into the hidden one')
assert.equal(scope.state.meals[0].kcal, 144, 'hidden row untouched')
assert.equal(run(`totalsOf(mealsOf("${DAY}")).kcal`), 844, 'new serving counted, deleted one not')
// With a visible same-name row present, merging targets that row only.
reset([meal(A), meal(B)])
status = { [A]: 'pending' }; run('refreshMealDeletions()')
assert.equal(run(`addFoodEntry(${food}, 1, 'breakfast')`), true)
assert.equal(scope.state.meals.length, 2)
assert.equal(scope.state.meals[0].kcal, 144, 'hidden row still untouched')
assert.equal(scope.state.meals[1].kcal, 288, 'visible same-name row absorbed the serving')
console.log('PASS renderer 高1: same-name re-add never merges into the pending-delete row')

// 低6: recent chips must not offer the deleted row.
reset([meal(C, '牛肉面', 700), meal(A)])
status = { [A]: 'pending' }; run('refreshMealDeletions()')
run('renderChips()')
assert.deepEqual(chipsBox.children.map(el => el.textContent), ['牛肉面 ×1份'],
  'deleted row absent from recent chips')
console.log('PASS renderer 低6: recent chips exclude the deleted row')

// 低7: tap hides at once (before native confirms), survives a refresh that
// does not know the intent yet, and rolls back on native failure.
reset([meal(A), meal(B)]); toasts = []; renders = 0
run(`beginOptimisticMealDeletion(state.meals[0])`)
assert.deepEqual(run(`mealsOf("${DAY}").map(m => m.id)`), [B], 'row hides at tap time')
assert.ok(renders > 0 && toasts.length === 0, 'tap redraws immediately without a success toast')
status = {}; run('refreshMealDeletions()')
assert.deepEqual(run(`mealsOf("${DAY}").map(m => m.id)`), [B],
  'refresh before native confirms keeps the row hidden')
run(`leanMealDeletionFailed("${A}")`)
assert.deepEqual(run(`mealsOf("${DAY}").map(m => m.id)`), [A, B],
  'native failure rolls the row back')
// Confirmed by native status: a later failure signal cannot resurrect it.
run(`beginOptimisticMealDeletion(state.meals[0])`)
status = { [A.toUpperCase()]: 'pending' }; run('refreshMealDeletions()')
run(`leanMealDeletionFailed("${A}")`)
assert.deepEqual(run(`mealsOf("${DAY}").map(m => m.id)`), [B],
  'native-confirmed delete stays deleted')
console.log('PASS renderer 低7: optimistic hide at tap, rollback on failure, confirmed stays')

// Round-2 低2: if jobs.execute rejects the delete job in MainActivity,
// confirm never runs, so the rejected branch itself must send
// leanMealDeletionFailed to roll back the optimistic hide (MainActivity is
// excluded from the JVM gate, so this is a source-level assertion).
const mainActivity = fs.readFileSync(
  path.join(__dirname, '../../android/java/cn/lean/journal/MainActivity.java'), 'utf8')
const deleteDialog = mainActivity.slice(mainActivity.indexOf('private void nativeDeleteDialog'),
  mainActivity.indexOf('private void queueShortcutSync'))
const confirmAt=deleteDialog.indexOf('flow.deletes.confirm(c,same)')
const rollbackAt=deleteDialog.indexOf('leanMealDeletionFailed')
const sendAt=deleteDialog.indexOf('jobs.execute(')
const rejectedAt=deleteDialog.indexOf('catch(RejectedExecutionException')
assert.ok(confirmAt>=0 && rollbackAt>confirmAt && sendAt>rollbackAt && rejectedAt>sendAt)
assert.ok(!deleteDialog.slice(rejectedAt).includes('leanMealDeletionFailed'))
assert.ok(mainActivity.includes('localActions.forRequest(op,jobs)'))
console.log('PASS Android local failure rolls back, rejected network dispatch preserves committed deletion')
