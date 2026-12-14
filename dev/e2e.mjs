/**
 * End-to-end tests for Lean.
 *
 * Launches the packaged app, drives the real UI through the DevTools
 * protocol, and checks both what is on screen and what landed on disk.
 *
 *   node dev/e2e.mjs
 */
import { spawn, execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const APP = path.resolve(HERE, '..')
const require = createRequire(import.meta.url)
const PACKAGED = process.env.LEAN_EXE || ''
const EXE = PACKAGED || require('electron')
const children = new Set()
process.on('exit', () => { for (const pid of children) killTree(pid) })
const RUN = fs.mkdtempSync(path.join(os.tmpdir(), 'lean-e2e-'))
const DATA = path.join(RUN, 'data.json')
const EXPORT = path.join(RUN, 'export.csv')

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

let pass = 0
let fail = 0
const lines = []

function check(name, ok, detail = '') {
  if (ok) {
    pass++
    lines.push(`  ok   ${name}`)
  } else {
    fail++
    lines.push(`  FAIL ${name}${detail ? '  -> ' + detail : ''}`)
  }
}

function readData() {
  try {
    return JSON.parse(fs.readFileSync(DATA, 'utf8'))
  } catch {
    return null
  }
}

function killTree(pid) {
  try {
    execFileSync('taskkill', ['/PID', String(pid), '/T', '/F'], { stdio: 'ignore' })
  } catch {
    /* already gone */
  }
}

function todayKey() {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

async function launch({ fresh = true } = {}) {
  if (fresh) {
    // These are synthetic profiles under the per-run temporary directory.
    fs.rmSync(path.join(RUN,'auto-backup'),{recursive:true,force:true})
    for (const n of fs.readdirSync(RUN)) if (/^data-before-.*[.]json$/.test(n)) fs.unlinkSync(path.join(RUN,n))
    for (const f of [DATA, DATA + '.bak', EXPORT]) {
      if (fs.existsSync(f)) fs.unlinkSync(f)
    }
  }
  const env = { ...process.env, LEAN_DATA_FILE: DATA, LEAN_EXPORT_TO: EXPORT, LEAN_USER_DATA: path.join(RUN, 'userdata'), LEAN_QUIET: '1' }
  delete env.ELECTRON_RUN_AS_NODE
  delete env.LEAN_SHOT
  delete env.LEAN_SHOT_DIR
  delete env.LEAN_SHOT_LIST
  delete env.LEAN_VIEW

  const portFile = path.join(env.LEAN_USER_DATA, 'DevToolsActivePort')
  fs.rmSync(portFile, { force: true })
  const args = ['--remote-debugging-port=0', '--window-position=-2400,-2400']
  if (!PACKAGED) args.unshift('.')
  const child = spawn(EXE, args, {
    cwd: PACKAGED ? path.dirname(PACKAGED) : APP,
    env,
    stdio: 'ignore'
  })

  children.add(child.pid)
  child.once('exit', () => children.delete(child.pid))
  let target = null
  for (let i = 0; i < 100; i++) {
    await sleep(250)
    try {
      const port = Number(fs.readFileSync(portFile, 'utf8').split(/\r?\n/)[0])
      if (!port) continue
      const res = await fetch(`http://127.0.0.1:${port}/json/list`)
      const list = await res.json()
      target = list.find((t) => t.type === 'page' && t.url.includes('index.html'))
      if (target) break
    } catch {
      /* not up yet */
    }
  }
  if (!target) {
    killTree(child.pid)
    throw new Error('devtools target never appeared')
  }

  const ws = new WebSocket(target.webSocketDebuggerUrl)
  await new Promise((resolve, reject) => {
    ws.onopen = resolve
    ws.onerror = (e) => reject(new Error('ws error: ' + e.message))
  })

  let seq = 0
  const pending = new Map()
  ws.onmessage = (ev) => {
    const msg = JSON.parse(ev.data)
    if (msg.id && pending.has(msg.id)) {
      pending.get(msg.id)(msg)
      pending.delete(msg.id)
    }
  }
  const send = (method, params = {}) =>
    new Promise((resolve) => {
      const id = ++seq
      pending.set(id, resolve)
      ws.send(JSON.stringify({ id, method, params }))
    })

  const js = async (expr) => {
    const r = await send('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true })
    if (r.result && r.result.exceptionDetails) {
      throw new Error('page error: ' + JSON.stringify(r.result.exceptionDetails.exception))
    }
    return r.result && r.result.result ? r.result.result.value : undefined
  }

  await sleep(700)
  return { child, ws, js }
}

const T = (id) => `document.getElementById('${id}').textContent`
const V = (id) => `document.getElementById('${id}').value`
const clickId = (id) => `document.getElementById('${id}').click()`

/* ------------------------------------------------------------------ */

async function main() {
  let app = await launch()

  // ---------- 1. cold start: budget = TDEE − deficit ----------
  check('冷启动剩余 = 2302 − 500', (await app.js(T('remainBig'))) === '1,802',
    await app.js(T('remainBig')))
  check('额度说明包含消耗/缺口/上限',
    (await app.js(T('budgetLine'))).includes('2,302') && (await app.js(T('budgetLine'))).includes('500'),
    await app.js(T('budgetLine')))
  check('蛋白目标按体重算 126 g', (await app.js(T('proteinText'))) === '0 / 126 g',
    await app.js(T('proteinText')))
  check('碳水目标 150 ±25', (await app.js(T('carbText'))).includes('±25'), await app.js(T('carbText')))
  check('保存状态已显示', (await app.js(T('saveText'))).startsWith('已保存'), await app.js(T('saveText')))

  // ---------- 2. add food from the library ----------
  await app.js(clickId('addFood'))
  await sleep(300)
  await app.js(`(() => { const i = document.getElementById('foodSearch'); i.value='鸡胸'; i.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(250)
  check('搜索有结果', (await app.js(`document.querySelectorAll('#foodResults .result').length`)) > 0)

  await app.js(`document.querySelector('#foodResults .result').click()`)
  await sleep(250)
  for (const input of ['', '0', '-2']) {
    const blocked = await app.js(`(() => {
      const qty = document.getElementById('dGrams')
      qty.value = ${JSON.stringify(input)}
      qty.dispatchEvent(new Event('input'))
      confirmAdd()
      return document.getElementById('confirmAdd').disabled && state.meals.length === 0
    })()`)
    check('空或非正份量无法提交（' + (input || '空') + '）', blocked)
  }
  const per = await app.js(T('dPer'))
  const perKcal = Number((per.match(/每 100g：([\d.]+) kcal/) || [])[1])
  await app.js(`(() => { const g=document.getElementById('dGrams'); g.value='150'; g.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(150)
  const shownKcal = Number((await app.js(T('dKcal'))).replace(/,/g, ''))
  check('份量换算正确', shownKcal === Math.round(perKcal * 1.5), `${perKcal} -> ${shownKcal}`)

  await app.js(clickId('confirmAdd'))
  await sleep(500)
  check('记录后弹窗关闭', (await app.js(`document.getElementById('modal').classList.contains('on')`)) === false)
  const b1 = await app.js(T('budgetLine'))
  check('已摄入等于该食物热量', (await app.js(T('eatenBig'))) === Math.round(perKcal * 1.5).toLocaleString('zh-CN'), b1)
  check('剩余相应减少', Number((await app.js(T('remainBig'))).replace(/,/g, '')) === Math.round(1802 - perKcal * 1.5),
    await app.js(T('remainBig')))

  // ---------- 3. edit that entry ----------
  await app.js(`document.querySelector('#mealList .entry .name').click()`)
  await sleep(300)
  check('进入编辑模式', (await app.js(T('saveManual'))) === '保存修改')
  await app.js(`(() => {
    document.getElementById('mKcal').value='500'
    document.getElementById('mCarbs').value='50'
    document.getElementById('mFat').value='15'
    document.getElementById('mProtein').value='20'
    document.getElementById('saveManual').click()
    return 1
  })()`)
  await sleep(500)
  check('修改后已摄入 500', (await app.js(T('eatenBig'))) === '500', await app.js(T('eatenBig')))
  check('碳水显示 50 g', (await app.js(T('carbText'))).startsWith('50 / 150'), await app.js(T('carbText')))

  // ---------- 4. exercise from the library ----------
  await app.js(clickId('addExercise'))
  await sleep(300)
  await app.js(`(() => { const i=document.getElementById('exSearch'); i.value='篮球'; i.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(250)
  check('运动库搜得到篮球', (await app.js(`document.querySelectorAll('#exResults .result').length`)) > 0)
  await app.js(`document.querySelector('#exResults .result').click()`)
  await sleep(250)
  const autoKcal = Number(await app.js(V('eKcal')))
  check('按体重自动算出 478 kcal', autoKcal === 478, String(autoKcal))
  check('抵扣预览 382', (await app.js(T('eCredit'))).includes('382'), await app.js(T('eCredit')))

  await app.js(clickId('confirmEx'))
  await sleep(500)
  check('运动后额度加上 382', (await app.js(T('budgetLine'))).includes('运动 382'), await app.js(T('budgetLine')))
  check('剩余 = 1802 + 382 − 500', (await app.js(T('remainBig'))) === '1,684', await app.js(T('remainBig')))
  check('运动列表出现一条', (await app.js(`document.querySelectorAll('#exerciseList .exercise-row').length`)) === 1)

  // ---------- 5. custom exercise ----------
  await app.js(clickId('addExercise'))
  await sleep(300)
  await app.js(`document.querySelector('#exModal .tabs button[data-extab="custom"]').click()`)
  await sleep(200)
  await app.js(`(() => {
    document.getElementById('eName').value='打沙袋'
    document.getElementById('eKcalH').value='300'
    document.getElementById('eMinutes').value='30'
    for (const id of ['eName','eKcalH','eMinutes']) document.getElementById(id).dispatchEvent(new Event('input'))
    return 1
  })()`)
  await sleep(200)
  check('自定义运动算出 150 kcal', (await app.js(T('eCustomKcal'))) === '150 kcal', await app.js(T('eCustomKcal')))
  await app.js(clickId('saveCustomEx'))
  await sleep(500)
  check('两条运动共抵扣 502', (await app.js(T('budgetLine'))).includes('运动 502'), await app.js(T('budgetLine')))
  check('剩余 = 1802 + 502 − 500', (await app.js(T('remainBig'))) === '1,804', await app.js(T('remainBig')))
  const dataAfterEx = readData()
  check('运动落盘 2 条', dataAfterEx && dataAfterEx.exercises.length === 2, JSON.stringify(dataAfterEx && dataAfterEx.exercises))

  // ---------- 5b. unit exercise (次/个/组) ----------
  await app.js(clickId('addExercise'))
  await sleep(300)
  await app.js(`document.querySelector('#exModal .tabs button[data-extab="custom"]').click()`)
  await sleep(150)
  await app.js(`document.querySelector('#eMode button[data-mode="unit"]').click()`)
  await sleep(120)
  await app.js(`(() => {
    document.getElementById('eName').value='俯卧撑'
    document.getElementById('ePer').value='10'
    document.getElementById('eUnit').value='次'
    document.getElementById('eKcalPer').value='3'
    document.getElementById('eQty').value='100'
    for (const id of ['eName','ePer','eUnit','eKcalPer','eQty']) document.getElementById(id).dispatchEvent(new Event('input'))
    return 1
  })()`)
  await sleep(200)
  check('按次数换算 100 次 = 30 kcal', (await app.js(T('eCustomKcal'))) === '30 kcal', await app.js(T('eCustomKcal')))
  await app.js(clickId('saveCustomEx'))
  await sleep(500)
  check('列表显示 100 次', (await app.js(`document.getElementById('exerciseList').textContent`)).includes('100 次'))
  check('运动共抵扣 526', (await app.js(T('budgetLine'))).includes('运动 526'), await app.js(T('budgetLine')))
  const dataUnitEx = readData()
  const unitRec = dataUnitEx && dataUnitEx.exercises.find((e) => e.name === '俯卧撑')
  check('落盘数量与热量', !!unitRec && unitRec.qty === 100 && unitRec.unit === '次' && unitRec.kcal === 30, JSON.stringify(unitRec))
  await app.js(clickId('addExercise'))
  await sleep(300)
  await app.js(`(() => { const i=document.getElementById('exSearch'); i.value='俯卧撑'; i.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(200)
  check('运动库记住「我的」俯卧撑', (await app.js(`document.querySelector('#exResults .result').textContent`)).includes('3 kcal / 10 次'))
  await app.js(clickId('closeEx'))
  await sleep(200)

  // ---------- 6. backdate a day ----------
  await app.js(clickId('prevDay'))
  await sleep(400)
  const prevLabel = await app.js(T('dateLabel'))
  check('切到前一天', !prevLabel.includes('今天'), prevLabel)
  check('前一天额度回到 1802', (await app.js(T('remainBig'))) === '1,802', await app.js(T('remainBig')))
  await app.js(clickId('addFood'))
  await sleep(250)
  await app.js(`(() => { const i=document.getElementById('foodSearch'); i.value='米饭'; i.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(250)
  await app.js(`document.querySelector('#foodResults .result').click()`)
  await sleep(200)
  await app.js(clickId('confirmAdd'))
  await sleep(500)
  check('补记填到前一天：剩余 1628', (await app.js(T('remainBig'))) === '1,628', await app.js(T('remainBig')))
  const backMeals = readData().meals.filter((m) => m.date !== todayKey())
  check('补记写到了前一天', backMeals.length === 1, JSON.stringify(backMeals))
  await app.js(`(() => { const el = document.getElementById('dateLabel'); el.click(); document.getElementById('dpToday').click(); return 1 })()`)
  await sleep(300)
  await sleep(400)
  check('回到今天后额度不变（含次数运动 24 抵扣）', (await app.js(T('remainBig'))) === '1,828', await app.js(T('remainBig')))

  // ---------- 6b. 日期弹层 ----------
  await app.js(`document.getElementById('dateLabel').click()`)
  await sleep(300)
  check('点日期能打开日历', (await app.js(`!document.getElementById('datePop').hidden`)) === true)
  check('日历有年/月下拉', (await app.js(`document.getElementById('dpMonth').options.length === 12 && document.getElementById('dpYear').options.length > 0`)) === true)
  await app.js(`(() => {
    const sel = document.getElementById('dpMonth')
    sel.value = String((new Date().getMonth() + 11) % 12)
    sel.dispatchEvent(new Event('change'))
    document.querySelector('#dpGrid .dp-day:not(.off)').click()
    return 1
  })()`)
  await sleep(350)
  check('选完自动收起', (await app.js(`document.getElementById('datePop').hidden`)) === true)
  check('跳到了别的月份', !(await app.js(T('dateLabel'))).includes('今天'), await app.js(T('dateLabel')))
  await app.js(`(() => { document.getElementById('dateLabel').click(); document.getElementById('dpToday').click(); return 1 })()`)
  await sleep(300)
  check('回到今天', (await app.js(T('dateLabel'))).includes('今天'), await app.js(T('dateLabel')))
  check('今日三个数字都在', (await app.js(`!!document.getElementById('eatenBig').textContent && !!document.getElementById('capBig').textContent`)) === true)

  // ---------- 7. weight backfill ----------
  await app.js(`document.querySelector('.nav [data-view=weight]').click()`)
  await sleep(300)
  await app.js(`(() => {
    const d=document.getElementById('weightDate')
    d.value='2026-10-01'
    d.dispatchEvent(new Event('change'))
    document.getElementById('weightInput').value='75'
    document.getElementById('saveWeight').click()
    return 1
  })()`)
  await sleep(500)
  await app.js(`(() => {
    document.getElementById('weightInput').value='75.45'
    document.getElementById('saveWeight').click()
    return 1
  })()`)
  await sleep(450)
  check('体重可精确到两位小数', ((readData().weights || []).find((w) => w.date === '2026-10-01') || {}).kg === 75.45,
    JSON.stringify((readData().weights || []).find((w) => w.date === '2026-10-01')))
  check('两位小数显示在列表', (await app.js(`document.querySelector('#weightList .wrow .v').textContent`)).includes('75.45'),
    String(await app.js(`document.querySelector('#weightList .wrow .v').textContent`)))
  await app.js(`(() => {
    document.getElementById('weightInput').value='75'
    document.getElementById('saveWeight').click()
    return 1
  })()`)
  await sleep(450)
  const wRows = await app.js(`[...document.querySelectorAll('#weightList .wrow')].map(r => r.textContent)`)
  check('补记体重出现在列表', wRows.some((t) => t.includes('10月1日') && t.includes('75.0 kg')), JSON.stringify(wRows.slice(0, 2)))
  check('补记体重落盘', (readData().weights || []).some((w) => w.date === '2026-10-01' && w.kg === 75),
    JSON.stringify(readData().weights))

  // 体重目标：默认只读，提交时才更新预算。
  const editGoal = async (target, deficit, cancel = false) => {
    await app.js(clickId('editGoal'))
    await app.js(`(() => {
      document.getElementById('planTarget').value = ${JSON.stringify(target)}
      document.getElementById('planDeficit').value = ${JSON.stringify(deficit)}
      if (${cancel}) document.getElementById('cancelGoal').click()
      else document.getElementById('goalForm').requestSubmit()
    })()`)
    await sleep(260)
  }
  check('编辑字段默认收起', await app.js("document.getElementById('goalForm').hidden"))
  await editGoal('70','500')
  check('显示减重剩余量', (await app.js(T('goalDirection'))) === '还需减' && (await app.js(T('goalDistance'))) === '5.0')
  check('近期体重与目标都可核对', (await app.js(T('goalContext'))).includes('75.0 kg') && (await app.js(T('goalContext'))).includes('70.0 kg'))
  await editGoal('80','-300',true)
  check('取消保留原目标和预算', readData().profile.targetWeight === 70 && readData().profile.deficit === 500)
  await editGoal('80','-300')
  check('增重方向和距离正确', (await app.js(T('goalDirection'))) === '还需增' && (await app.js(T('goalDistance'))) === '5.0')
  check('修改盈余同步每日预算', (await app.js(T('budgetLine'))).includes('+ 盈余 300'))
  await editGoal('75','0')
  check('达到目标时收起差值', (await app.js(T('goalDirection'))) === '已达到目标体重' && !(await app.js(T('goalDistance'))))
  await editGoal('','0')
  check('清除目标保留体重记录', readData().profile.targetWeight === null && readData().weights.length > 0)
  await editGoal('70','500')
  check('体重行显示相对 7 天前的变化', (await app.js(`document.querySelectorAll('#weightList .wrow .k').length`)) > 0)

  // ---------- 8. save button ----------
  await app.js(clickId('saveBtn'))
  await sleep(400)
  check('点保存后状态更新', (await app.js(T('saveText'))).startsWith('已保存'), await app.js(T('saveText')))

  // ---------- 9. persistence ----------
  killTree(app.child.pid)
  await sleep(1000)
  app = await launch({ fresh: false })
  check('重启后饮食还在', (await app.js(T('eatenBig'))) === '500', await app.js(T('eatenBig')))
  check('重启后运动还在', (await app.js(`document.querySelectorAll('#exerciseList .exercise-row').length`)) === 3,
    String(await app.js(`document.querySelectorAll('#exerciseList .exercise-row').length`)))
  await app.js(`document.querySelector('.nav [data-view=weight]').click()`)
  await sleep(300)
  check('重启后补记的体重还在', (await app.js(`document.getElementById('weightList').textContent`)).includes('75.0 kg'))

  // ---------- 10. csv ----------
  const csv = await app.js(`buildCsv()`)
  const header = csv.split('\r\n')[0]
  check('CSV 表头含运动列', header === '类型,日期,餐次,名称,份量,数量(分钟/次/个/组),热量(kcal),碳水(g),脂肪(g),蛋白质(g),体重(kg)', header)
  check('CSV 含运动行', csv.includes('运动,') && csv.includes('篮球'))
  if (fs.existsSync(EXPORT)) fs.unlinkSync(EXPORT)
  await app.js(`document.querySelector('.nav [data-view=settings]').click()`)
  await sleep(250)
  await app.js(clickId('exportCsv'))
  await sleep(700)
  check('导出写出文件', fs.existsSync(EXPORT))
  check('导出带 BOM', fs.existsSync(EXPORT) && fs.readFileSync(EXPORT, 'utf8').charCodeAt(0) === 0xfeff)

  // 比较的是本期实际称重的首尾两天。
  const weightStat = await app.js(`(() => {
    const original = state.weights
    const results = []
    for (const rows of [[[-30,65]], [[-3,65]], [[-3,65],[0,64]], [[-6,65],[0,65],[1,69]]]) {
      state.weights = rows.map(([d,kg]) => ({date:shiftDay(todayKey(),d),kg}))
      renderStats()
      results.push(document.querySelectorAll('#statGrid .stat .v')[2].textContent)
    }
    state.weights = original
    renderStats()
    return results
  })()`)
  check('本期无称重或只有一天均标为记录不足', weightStat[0] === '记录不足' && weightStat[1] === '记录不足', weightStat.join(','))
  check('本期 65 → 64 kg 显示减少 1 kg', weightStat[2] === '-1.0kg', weightStat[2])
  check('同重显示零变化，未来日期不参与', weightStat[3] === '0.0kg', weightStat[3])

  // ---------- 11. stats ----------
  await app.js(`document.querySelector('.nav [data-view=stats]').click()`)
  await sleep(400)
  await app.js(`(() => {
    state.weights = [
      { date: shiftDay(todayKey(), -12), kg: 74.2 }, { date: shiftDay(todayKey(), -9), kg: 73.6 },
      { date: shiftDay(todayKey(), -5), kg: 73.1 }, { date: shiftDay(todayKey(), -1), kg: 72.5 }
    ]
    state.profile.targetWeight = 70
    renderStats()
    return 1
  })()`)
  await sleep(400)
  check('统计页两张图', (await app.js(`document.querySelectorAll('#view-stats svg').length`)) === 2,
    String(await app.js(`document.querySelectorAll('#view-stats svg').length`)))
  check('体重图有目标线', (await app.js(`document.querySelectorAll('#weightChart .goal-line').length`)) === 1)
  check('体重图每个点都有标记', (await app.js(`document.querySelectorAll('#weightChart .dot').length`)) >= 2)
  check('体重图端点标了数字', (await app.js(`document.querySelectorAll('#weightChart .point-val').length`)) >= 2,
    String(await app.js(`document.querySelector('#weightChart .point-val').textContent`)))
  check('热量柱状图带数字', (await app.js(`document.querySelectorAll('#calChart .bar-val').length`)) >= 1,
    String(await app.js(`document.querySelectorAll('#calChart .bar-val').length`)))
  check('统计卡片 4 个', (await app.js(`document.querySelectorAll('#statGrid .stat').length`)) === 4)

  // ---------- 12. settings affect the budget ----------
  await app.js(`document.querySelector('.nav [data-view=settings]').click()`)
  await sleep(300)
  await app.js(`(() => { const i=document.getElementById('sDeficit'); i.value='300'; i.dispatchEvent(new Event('change')); return 1 })()`)
  await sleep(400)
  await app.js(`document.querySelector('.nav [data-view=today]').click()`)
  await sleep(300)
  check('缺口改 300 后额度 2002+', (await app.js(T('budgetLine'))).includes('缺口 300'), await app.js(T('budgetLine')))
  await app.js(`document.querySelector('.nav [data-view=settings]').click()`)
  await sleep(200)
  await app.js(`(() => { const i=document.getElementById('sDeficit'); i.value='500'; i.dispatchEvent(new Event('change')); return 1 })()`)
  await sleep(300)

  // ---------- 13. corrupt file waits for a manual .bak recovery ----------
  killTree(app.child.pid)
  await sleep(900)
  fs.writeFileSync(DATA, '{ broken json', 'utf8')
  fs.writeFileSync(DATA + '.bak', JSON.stringify({
    version: 2,
    profile: { sex: 'male', age: 25, height: 175, activity: 1.375, tdeeOverride: null, deficit: 500, exerciseCredit: 0.8, proTarget: null, carbTarget: 150, carbRange: 25, targetWeight: null },
    meals: [{ id: 'bak1', date: todayKey(), meal: 'lunch', name: '备份餐', grams: 0, servings: 0, kcal: 321, carbs: 10, fat: 5, protein: 12 }],
    weights: [], exercises: [], customFoods: [], customExercises: []
  }), 'utf8')
  app = await launch({ fresh: false })
  check('损坏后等待人工核对，不自动回退', await app.js("!$('recoveryPanel').hidden && !bootOk"))
  await app.js("window.confirm=()=>true; $('recoverRecords').click()")
  await sleep(250)
  await app.js("[...document.querySelectorAll('.restore-row')].find(row=>row.textContent.includes('data.json.bak')).click()")
  await sleep(900)
  check('确认后从 .bak 恢复', (await app.js(T('eatenBig'))) === '321', await app.js(T('eatenBig')))

  // ---------- 12. 我的食物 / 我的运动：独立增删改 ----------
  await app.js(`document.querySelector('.nav [data-view=settings]').click()`)
  await sleep(300)
  await app.js(clickId('addCustomFood'))
  await sleep(300)
  await app.js(`(() => {
    const s = (id, v) => { const el = document.getElementById(id); el.value = v; el.dispatchEvent(new Event('input')) }
    s('cfName', '剑盾面包'); s('cfK', '144'); s('cfC', '21.7'); s('cfF', '3.2'); s('cfP', '9')
    return 1
  })()`)
  await app.js(clickId('cfSave'))
  await sleep(400)
  const customFoodText = await app.js(`document.getElementById('customList').textContent`)
  check('设置页能直接新增食物', customFoodText.includes('剑盾面包') && customFoodText.includes('144 kcal'), customFoodText)

  await app.js(`document.querySelector('#customList .food-row.editable').click()`)
  await sleep(300)
  await app.js(`(() => { const el = document.getElementById('cfK'); el.value = '200'; el.dispatchEvent(new Event('input')); return 1 })()`)
  await app.js(clickId('cfSave'))
  await sleep(400)
  check('能改自定义食物的数值', (await app.js(`document.getElementById('customList').textContent`)).includes('200 kcal'))

  await app.js(`document.querySelector('.nav [data-view=today]').click()`)
  await sleep(250)
  await app.js(clickId('addFood'))
  await sleep(300)
  await app.js(`(() => { const i = document.getElementById('foodSearch'); i.value = '剑盾'; i.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(250)
  check('记饮食时能搜到自定义食物', (await app.js(`document.querySelector('#foodResults .result').textContent`)).includes('剑盾面包'))
  await app.js(clickId('closeModal'))
  await sleep(250)

  await app.js(`document.querySelector('.nav [data-view=settings]').click()`)
  await sleep(250)
  await app.js(clickId('addCustomEx'))
  await sleep(300)
  await app.js(`document.querySelector('#ceMode button[data-mode="unit"]').click()`)
  await sleep(120)
  await app.js(`(() => {
    const s = (id, v) => { const el = document.getElementById(id); el.value = v; el.dispatchEvent(new Event('input')) }
    s('ceName', '俯卧撑'); s('cePer', '10'); s('ceUnit', '次'); s('ceKcalPer', '3')
    return 1
  })()`)
  await app.js(clickId('ceSave'))
  await sleep(400)
  check('设置页能直接新增按次数的运动', (await app.js(`document.getElementById('customExList').textContent`)).includes('3 kcal / 10 次'))

  await app.js(`document.querySelector('.nav [data-view=today]').click()`)
  await sleep(250)
  await app.js(clickId('addExercise'))
  await sleep(300)
  await app.js(`(() => { const i = document.getElementById('exSearch'); i.value = '俯卧撑'; i.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(250)
  await app.js(`document.querySelector('#exResults .result').click()`)
  await sleep(300)
  check('运动详情默认 10 次 = 3 kcal', (await app.js(`document.getElementById('eKcal').value`)) === '3')
  await app.js(`(() => { const el = document.getElementById('eDur'); el.value = '100'; el.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(200)
  await app.js(clickId('confirmEx'))
  await sleep(400)
  const exText = await app.js(`document.getElementById('exerciseList').textContent`)
  check('自建运动可直接记录 100 次', exText.includes('100 次') && exText.includes('30 kcal'), exText)

  await app.js(`document.querySelector('.nav [data-view=settings]').click()`)
  await sleep(250)
  await app.js(`document.querySelector('#customExList .food-row.editable').click()`)
  await sleep(300)
  await app.js(clickId('ceDelete'))
  await sleep(350)
  check('能删除自建运动', !(await app.js(`document.getElementById('customExList').textContent`)).includes('俯卧撑'))
  await app.js(`document.querySelector('#customList .food-row.editable').click()`)
  await sleep(300)
  await app.js(clickId('cfDelete'))
  await sleep(350)
  check('能删除自建食物', !(await app.js(`document.getElementById('customList').textContent`)).includes('剑盾面包'))

  // ---------- 12.5 新功能：撤销删除 / 手填自动补营养素 / 达标口径 ----------
  await app.js(`document.querySelector('.nav [data-view=today]').click()`)
  await sleep(200)
  const before = await app.js(`state.meals.length`)
  await app.js(`document.querySelectorAll('#mealList .entry .del')[0].click()`)
  await sleep(300)
  check('删除后记录减少', (await app.js(`state.meals.length`)) === before - 1, `${before} -> ${await app.js(`state.meals.length`)}`)
  check('提示条出现撤销按钮', (await app.js(`!!document.querySelector('#toast .toast-act')`)) === true)
  await app.js(`document.querySelector('#toast .toast-act').click()`)
  await sleep(350)
  check('点撤销能恢复记录', (await app.js(`state.meals.length`)) === before, `${await app.js(`state.meals.length`)}`)

  await app.js(`document.querySelector('.nav [data-view=settings]').click()`)
  await sleep(250)
  await app.js(`document.getElementById('addCustomFood').click()`)
  await sleep(300)
  await app.js(`(() => { const sv=(id,v)=>{const el=document.getElementById(id); el.value=v; el.dispatchEvent(new Event('input'))}; sv('cfName','自动补营养素测试'); sv('cfK','400'); return 1 })()`)
  await sleep(250)
  const hint = await app.js(`document.getElementById('cfHint').textContent`)
  check('手填食物给出营养素建议', hint.includes('碳水') && hint.includes('脂肪'), hint)
  await app.js(`document.getElementById('cfSave').click()`)
  await sleep(350)
  const autoFood = await app.js(`JSON.stringify(state.customFoods.find(f=>f.n==='自动补营养素测试'))`)
  const af = JSON.parse(autoFood)
  check('自动补的营养素既不为 0 也不过分离谱', af && af.c > 0 && af.f > 0 && af.p > 0 && Math.abs(4*af.c+9*af.f+4*af.p-400) < 40, autoFood)

  // ---------- 13. 按份食物按个记录 ----------
  await app.js(`document.querySelector('.nav [data-view=today]').click()`)
  await sleep(200)
  await app.js(clickId('addFood'))
  await sleep(300)
  await app.js(`(() => { const i = document.getElementById('foodSearch'); i.value='鸡腿堡'; i.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(250)
  check('能搜到按份汉堡', (await app.js(`document.getElementById('foodResults').textContent`)).includes('香辣鸡腿堡'))
  await app.js(`[...document.querySelectorAll('#foodResults .result')].find(r=>r.textContent.includes('自制香辣鸡腿堡')).click()`)
  await sleep(250)
  check('按份食物按个计', (await app.js(T('dUnit'))) === '个', await app.js(T('dUnit')))
  const catalog = JSON.parse(fs.readFileSync(path.join(APP, 'data', 'foods.json'), 'utf8'))
  const burger = catalog.find(f => f.n === '自制香辣鸡腿堡')
  await app.js("document.getElementById('dGrams').value='0.26';updateDetailCalc()")
  check('按份预览保留两位小数', (await app.js(T('dKcal'))) === String(Math.round(burger.k * 0.26)) && await app.js("$('foodQtyHint').hidden"))
  await app.js("$('dGrams').value='0.256';updateDetailCalc()")
  check('第三位小数按预览提示取整', (await app.js(T('foodQtyHint'))).includes('0.26'))
  await app.js("document.getElementById('dGrams').value='1';updateDetailCalc()")
  check('一份热量与所选食物的库内记录一致', (await app.js(T('dKcal'))) === String(burger.k), await app.js(T('dKcal')))
  await app.js(clickId('confirmAdd'))
  await sleep(400)
  check('记录显示 1个', (await app.js(`document.getElementById('mealList').textContent`)).includes('1个'))

  // ---------- 14. 常吃 ----------
  await app.js(clickId('addFood'))
  await sleep(300)
  await app.js(`(() => { const i = document.getElementById('foodSearch'); i.value='米饭'; i.dispatchEvent(new Event('input')); return 1 })()`)
  await sleep(250)
  await app.js(`[...document.querySelectorAll('#foodResults .result')].find(r=>r.textContent.trim().startsWith('米饭')).click()`)
  await sleep(200)
  await app.js(clickId('favToggle'))
  await sleep(200)
  check('点星后变成已收藏', (await app.js(T('favToggle'))) === '★', await app.js(T('favToggle')))
  await app.js(clickId('closeModal'))
  await sleep(250)
  check('饮食页出现常吃按钮', (await app.js(`document.getElementById('favChips').textContent`)).includes('米饭'))
  const beforeFav = await app.js(`document.querySelectorAll('#mealList .entry').length`)
  await app.js(`document.querySelector('#favChips .chip').click()`)
  await sleep(350)
  const afterFav = await app.js(`document.querySelectorAll('#mealList .entry').length`)
  check('常吃能一键记一笔', afterFav === beforeFav + 1, `${beforeFav} -> ${afterFav}`)

  await app.js(`document.querySelector('.nav [data-view=settings]').click()`)
  await sleep(250)
  await app.js("document.querySelectorAll('.settings-nav button')[2].click()")
  check('切换设置分组显示食物与运动', await app.js("$('favList').getClientRects().length > 0 && !$('sDeficit').getClientRects().length"))
  check('设置页能看到常吃列表', (await app.js(`document.getElementById('favList').textContent`)).includes('米饭'))
  await app.js(`document.querySelector('#favList .del').click()`)
  await sleep(300)
  check('设置页能移除常吃', !(await app.js(`document.getElementById('favList').textContent`)).includes('米饭'))

  check('连续减半再编辑和加一份保持精度', await app.js(`(() => {
    activateView('today')
    const meal = state.meals.find(m => m.name === '自制香辣鸡腿堡')
    const kcal = meal.kcal
    stepServings(meal, 0, 0.5)
    stepServings(meal, 0, 0.5)
    editServings(meal)
    const quarter = $('promptInput').valueAsNumber === 0.25
    submitPrompt()
    stepServings(meal, 1)
    return quarter && meal.servings === 1.25 && Math.abs(meal.kcal - kcal * 1.25) < 0.001
  })()`))
  check('未称重显示最近记录，加载历史保留输入', await app.js(`(() => {
    state.weights = Array.from({length: 65}, (_, i) => ({ date: shiftDay(todayKey(), -i-1), kg: 71 }))
    $('weightDate').value = todayKey()
    activateView('weight')
    $('weightInput').value = '71.5'
    $('moreWeights').click()
    return $('weightList').children.length === 65 && $('moreWeights').hidden &&
      $('weightInput').value === '71.5' && Number($('wLatest').textContent) === 71
  })()`))
  check('运动抵扣后柱状图使用当日预算', await app.js(`(() => {
    const k = todayKey()
    state.exercises = [{date:k,kcal:500}]
    state.profile.exerciseCredit = 1
    state.profile.kcalFuzz = 0
    const v = dailyBalance(k,0).budget
    return calSvg([k],[v]).includes('bar-c ok') && calSvg([k],[v+1]).includes('bar-c over')
  })()`))
  await app.js("setSaveStatus('error')")
  check('重试按钮可点击且不属于拖动区域',await app.js("!$('saveText').disabled && getComputedStyle($('saveText')).webkitAppRegion === 'no-drag'"))
  await app.js("$('saveText').click()")
  await sleep(400)
  check('重试成功显示已保存', (await app.js(T('saveText'))).startsWith('已保存'))
  killTree(app.child.pid)
  await sleep(600)

  const future = JSON.stringify({ version: 4, meals: [{ id: 'future' }] })
  const older = JSON.stringify({ version: 3, meals: [] })
  fs.writeFileSync(DATA, future)
  fs.writeFileSync(DATA + '.bak', older)
  app = await launch({ fresh: false })
  check('升级提示页仍有关闭按钮', await app.js("$('winClose').getClientRects().length > 0"))
  check('新格式弹出升级提示并隐藏恢复入口', await app.js("document.getElementById('recoveryHeading').textContent.includes('升级') && !document.getElementById('recoveryPanel').hidden && document.getElementById('recoverRecords').hidden"))
  await app.js("window.prepareLeanClose()")
  check('关闭前保留新主文件和旧备份', fs.readFileSync(DATA, 'utf8') === future && fs.readFileSync(DATA + '.bak', 'utf8') === older)
  killTree(app.child.pid)

  console.log('\n=== Lean e2e ===')
  console.log(lines.join('\n'))
  console.log(`\n${pass} passed, ${fail} failed\n`)
  process.exit(fail ? 1 : 0)
}

main().catch((err) => {
  console.error('\nHARNESS ERROR:', err)
  process.exit(2)
})
