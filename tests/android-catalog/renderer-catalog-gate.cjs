'use strict'
// Renderer gate: in the cloud ledger, search-confirm and favorite one-tap
// must go through the native catalog lane (gesture token -> catalogMealTap)
// and must never fall back to a local push+save that strands the row.
// In the guest ledger the original local path still runs.
const fs = require('node:fs'), vm = require('node:vm'), assert = require('node:assert/strict')
const path = require('node:path')
const source = fs.readFileSync(path.join(__dirname, '../../android/assets/renderer/app.js'), 'utf8')
const androidJs = fs.readFileSync(path.join(__dirname, '../../android/assets/renderer/android.js'), 'utf8')
const mainActivity = fs.readFileSync(
  path.join(__dirname, '../../android/java/cn/lean/journal/MainActivity.java'), 'utf8')

let cloud = true, begins = [], taps = [], locals = [], toasts = []
const scope = vm.createContext({
  foods: [{ n: '米饭', k: 116 }, { n: '剑盾面包', k: 144, per: true }],
  viewDate: '2026-12-18',
  innerWidth: 400, innerHeight: 800,
  document: {
    hidden: false,
    elementFromPoint: () => ({ closest: () => scope.__button }),
    querySelector: () => ({ dataset: {}, textContent: '' }),
  },
  window: {
    lean: { sync: {
      mealShortcutBegin: (locator, rect) => { begins.push([locator, rect]); return 'tok-1' },
      catalogMealTap: token => { taps.push(token); return { code: 'localPending', id: 'x', receipt: 'r1' } },
    } },
    leanCanRedrawFromNative: () => true,
    leanNativeSaveResult: async () => true,
  },
  quickCloudArea: () => cloud,
  toast: msg => toasts.push(msg),
  setQuickNotice: () => {},
  $: () => ({ querySelector: () => ({ dataset: {} }) }),
})
function extract(name) {
  const m = source.match(new RegExp('^(?:async )?function ' + name + '\\([^)]*\\)\\s*\\{[^]*?^\\}', 'm'))
  assert.ok(m, 'missing ' + name + ' in app.js')
  return m[0]
}
vm.runInContext(
  'let activeQuickReceipt=null\nlet confirmedSaveGeneration=0\n' +
  'const fixtureUuid=/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i\n' +
  ['catalogLocator', 'showCatalogResult', 'bindCatalogAdd'].map(extract).join('\n'),
  scope)
const run = code => vm.runInContext(code, scope)

function makeButton() {
  const button = {
    isConnected: true,
    getBoundingClientRect: () => ({ x: 10, y: 20, width: 120, height: 44 }),
  }
  scope.__button = button
  return button
}
const down = { isTrusted: true, isPrimary: true, button: 0, clientX: 20, clientY: 30 }
const click = { isTrusted: true, stopPropagation() {} }

// Locator shapes: builtin index+name, custom id, custom name fallback.
assert.deepEqual(JSON.parse(run(`catalogLocator({n:'剑盾面包',per:true},1,'breakfast')`)),
  { op: 'catalogAdd', day: '2026-12-18', meal: 'breakfast', qty: 1,
    food: { kind: 'builtin', index: 1, name: '剑盾面包' } })
assert.deepEqual(JSON.parse(run(
  `catalogLocator({n:'自制鸡胸',custom:true,id:'33333333-3333-4333-8333-333333333333'},2,'dinner')`)).food,
  { kind: 'custom', id: '33333333-3333-4333-8333-333333333333' })
assert.equal(run(`catalogLocator({n:'不存在'},1,'lunch')`), null)
console.log('PASS renderer: catalog locator names food+qty only, no nutrient values')

// Cloud tap: pointerdown arms the gesture token, click consumes it natively.
cloud = true; begins = []; taps = []; locals = []
const btn = makeButton()
run(`bindCatalogAdd(__button,
  () => catalogLocator({n:'米饭'},200,'lunch'),
  () => ({n:'米饭'}),
  () => { throw new Error('local path must not run in cloud ledger') },
  () => {})`)
btn.onpointerdown(down)
assert.equal(begins.length, 1, 'gesture token armed on pointerdown')
btn.onclick(click)
assert.deepEqual(taps, ['tok-1'], 'click consumed the native token exactly once')
console.log('PASS renderer: cloud catalog add goes through native lane, never local save')

// A click without the armed gesture (synthetic/keyboard) saves nothing.
taps = []; toasts = []
const btn2 = makeButton()
run(`bindCatalogAdd(__button,
  () => catalogLocator({n:'米饭'},200,'lunch'),
  () => ({n:'米饭'}),
  () => { throw new Error('local path must not run in cloud ledger') },
  () => {})`)
btn2.onclick(click)
assert.deepEqual(taps, [], 'unarmed click never reaches native')
assert.ok(toasts.some(t => t.includes('再点一次')), 'unarmed click asks for a real tap')
console.log('PASS renderer: unarmed cloud click saves nothing')

// Guest ledger: original local path, no native calls.
cloud = false; begins = []; taps = []
const btn3 = makeButton()
scope.__local = () => locals.push('local')
run(`bindCatalogAdd(__button,
  () => catalogLocator({n:'米饭'},200,'lunch'),
  () => ({n:'米饭'}),
  __local,
  () => {})`)
btn3.onpointerdown(down)
btn3.onclick(click)
assert.deepEqual(locals, ['local'], 'guest add keeps the local path')
assert.deepEqual(taps, [], 'guest add never touches the native lane')
console.log('PASS renderer: guest catalog add keeps local path')

// Wiring: both entry points use bindCatalogAdd; bridge + native case exist;
// drain retry is armed from wake/foreground/immediate-push paths.
assert.ok(source.includes("bindCatalogAdd($('confirmAdd')"), 'confirmAdd wired to catalog lane')
assert.ok(source.includes('bindCatalogAdd(b,'), 'favorite chips wired to catalog lane')
assert.ok(androidJs.includes("catalogMealTap: token => call('catalogMealTap',token)"),
  'android.js exports catalogMealTap')
assert.ok(mainActivity.includes('case "catalogMealTap"'), 'MainActivity handles catalogMealTap')
assert.ok(mainActivity.includes('flow.addCatalogMeal(locator,open)'), 'tap reaches addCatalogMeal')
assert.ok(mainActivity.includes('queueShortcutSync(flow,life,screen,receipt,result.id)'),
  'catalog add pushes immediately via syncExactRecord lane')
assert.ok((mainActivity.match(/retryMealDrainIfNeeded\(/g) || []).length >= 4,
  'bounded meal drain retry armed from multiple triggers')
assert.ok(mainActivity.includes('flow.adoptStrandedMeals(same)'), 'reconnect sweeps stranded rows')
assert.ok(mainActivity.includes('sweepAndDrainMeals();'), 'foreground entry sweeps stranded rows')
console.log('PASS renderer: entry points, bridge and drain triggers wired')
