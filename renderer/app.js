/* Lean — 热量、运动与体重记录 */

const MEAL_ORDER = ['breakfast', 'lunch', 'dinner', 'snack']
const MEAL_LABELS = { breakfast: '早餐', lunch: '午餐', dinner: '晚餐', snack: '加餐' }
const WEEK = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']

/** 当前数据结构版本；改动字段含义时才 +1，并在 migrateData 里加一段换算 */
const DATA_VERSION = 3

const DEFAULT_DATA = {
  version: DATA_VERSION,
  profile: {
    sex: 'male',
    age: 25,
    height: 175,
    activity: 1.375,
    tdeeOverride: null,
    deficit: 500,
    exerciseCredit: 0.8,
    proTarget: null,
    carbTarget: 150,
    carbRange: 25,
    kcalFuzz: 100,
    kcalLow: 70,
    targetWeight: null
  },
  meals: [],
  weights: [],
  exercises: [],
  customFoods: [],
  customExercises: [],
  favorites: [],
  feed: [],
  tipByDate: {}
}

let state = structuredClone(DEFAULT_DATA)
let foods = []
let exerciseLib = []
let selectedFood = null
let selectedEx = null
let editingMeal = null
let editingCustomFood = null
let editingCustomEx = null
let viewDate = ''
let statsPeriod = 'week'
let weightYear = 'all'
let weightLimit = 60
let weightRange = 90
let calRange = 14
let saveTimer = null

/* ---------------- helpers ---------------- */

const $ = (id) => document.getElementById(id)
const pad = (n) => String(n).padStart(2, '0')

function todayKey() {
  return new Date(Date.now()+8*3600000).toISOString().slice(0,10)
}

function parseDay(key) {
  const [y, m, d] = key.split('-').map(Number)
  return new Date(y, m - 1, d)
}

function dayKeyOf(d) {
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
}

function shiftDay(key, delta) {
  const d = parseDay(key)
  d.setDate(d.getDate() + delta)
  return dayKeyOf(d)
}

function labelOf(key) {
  const d = parseDay(key)
  const base = `${d.getFullYear()}年${d.getMonth() + 1}月${d.getDate()}日 ${WEEK[d.getDay()]}`
  return key === todayKey() ? `${base} · 今天` : base
}

function fmt(n) { return Math.round(n).toLocaleString('zh-CN') }
function round1(n) { return Math.round(n * 10) / 10 }
function round2(n) { return Math.round(n * 100) / 100 }
function fmtKg(n) {
  if (!Number.isFinite(n)) return '—'
  const s = n.toFixed(2)
  return s.endsWith('0') ? s.slice(0, -1) : s
}

function uid() {
  if (window.crypto && crypto.randomUUID) return crypto.randomUUID()
  return 'id-' + Date.now().toString(36) + Math.random().toString(36).slice(2, 8)
}

// A closing modal can remain focusable for its exit animation. Never let a
// late autofocus timer bring a hidden field back into the sync edit guard.
// A new request supersedes older ones for that modal (including tab switches).
const modalFocusTimers=new WeakMap()
function focusWhenOpen(id,delay,select=false) {
  const target=$(id),modal=target?.closest('.modal')
  if(!modal)return
  clearTimeout(modalFocusTimers.get(modal))
  modalFocusTimers.set(modal,setTimeout(()=>{
    modalFocusTimers.delete(modal)
    if(!modal.classList.contains('on') || !target.isConnected || !target.getClientRects().length ||
       target.disabled || target.closest('[inert], [hidden]') || document.hidden)return
    const active=document.activeElement
    if(active!==target && active?.matches('input,textarea,select,[contenteditable=true]'))return
    if([...document.querySelectorAll('.modal.on')].some(other=>other!==modal))return
    target.focus()
    if(select)target.select()
  },delay))
}

function toast(msg, opts) {
  const act = (opts && opts.action) || null
  // A background failure must not remove a still-valid undo button.
  const el = $(act ? 'toast' : 'toastError')
  el.innerHTML = `<span class="toast-msg">${escapeHtml(msg)}</span>` + (act ? '<button class="toast-act">撤销</button>' : '')
  el.classList.add('on')
  clearTimeout(el._t)
  let undone = false
  if (act) {
    el.querySelector('.toast-act').onclick = (event) => {
      if (undone) return
      undone = true
      el.classList.remove('on')
      clearTimeout(el._t)
      el.replaceChildren()
      act.run(event)
    }
  }
  el._t = setTimeout(() => {
    undone = true
    el.classList.remove('on')
    if (act) el.replaceChildren()
  }, act ? 6000 : 1600)
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) =>
    ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]))
}

/** 设置页顶部那行「备份到云盘」的状态文字 */
async function refreshBackupInfo() {
  if (typeof window.lean.backupInfo !== 'function') return
  const info = await window.lean.backupInfo()
  const status = $('backupStatus')
  const note = $('backupDirNote')
  if (info && info.valid) {
    status.textContent = '已设置'
    note.textContent = info.dir
    note.title = info.dir
  } else if (info && info.dir) {
    status.textContent = '文件夹不见了'
    note.textContent = info.dir + '（可能被移动或改名，重新选一次）'
  } else {
    status.textContent = '未设置'
    note.textContent = '手动备份时，同一天更新同一份文件'
  }
}

function defaultMeal() {
  const h = new Date(Date.now()+8*3600000).getUTCHours()
  if (h < 10) return 'breakfast'
  if (h < 15) return 'lunch'
  if (h < 21) return 'dinner'
  return 'snack'
}

/* ---------------- profile / targets ---------------- */

function latestWeight(weights = state.weights) {
  const today = todayKey()
  let latest = null
  for (const w of weights) {
    if (w && typeof w.date === 'string' && w.date <= today && Number.isFinite(Number(w.kg)) && Number(w.kg) > 0 && (!latest || w.date >= latest.date)) latest = w
  }
  return latest ? Number(latest.kg) : null
}

function bodyWeight() { return latestWeight() ?? 70 }

function bmr(p = state.profile, weight = bodyWeight()) {
  const base = 10 * weight + 6.25 * p.height - 5 * p.age
  return Math.round(p.sex === 'male' ? base + 5 : base - 161)
}

function autoTdee() { return Math.round(bmr() * state.profile.activity) }


function tdee() { return state.profile.tdeeOverride ?? autoTdee() }

/** 每天能吃的基础额度：消耗 − 目标缺口 */
function allowanceBase() { return Math.max(0, tdee() - (state.profile.deficit || 0)) }

function exercisesOf(date) { return state.exercises.filter((e) => e.date === date) }
function exerciseBurn(date) { return exercisesOf(date).reduce((s, e) => s + (e.kcal || 0), 0) }

// 只在本地当天留存一次生效值。浏览或补录过去的记录不回写过去的目标。
// 运动加回额按那天的运动记录和当时的比例计算，修正运动量仍然有效。
function currentGoal() {
  return {
    baseline: Number(tdee()), deficit: Number(state.profile.deficit ?? 0),
    exerciseCredit: Number(state.profile.exerciseCredit ?? 0.8),
    kcalFuzz: calorieFuzz(), kcalLow: calorieLow()
  }
}
function goalOn(date) {
  const today = todayKey()
  if (date > today) return null
  if (date < today) return window.LeanGoals.at(state.goalHistory, date)
  const goal = currentGoal()
  return window.LeanGoals.valid(goal) ? goal : null
}
function creditText(date, kcal, unit) {
  const goal = goalOn(date)
  if (!goal) return '—'
  const n = fmt(Math.round(kcal * goal.exerciseCredit))
  return unit ? n + ' kcal' : '+' + n + ' 抵扣'
}
function dailyBalance(date, eaten) {
  return window.LeanGoals.balance(goalOn(date), exerciseBurn(date), eaten)
}

function proTarget() { return state.profile.proTarget ?? Math.round(bodyWeight() * 1.8) }
function carbTarget() { return state.profile.carbTarget || 0 }
function carbRange() { return state.profile.carbRange || 0 }
/** 热量浮动值：吃超「每日可吃 + 运动抵扣 + 这个值」才判红 */
function calorieFuzz() { return Math.max(0, Number(state.profile.kcalFuzz) || 0) }
/** 吃偏少阈值：低于每日可吃的这个百分比就标黄 */
function calorieLow() { return Math.min(100, Math.max(0, Number(state.profile.kcalLow) || 0)) }

/* ---------------- persistence ---------------- */

function setSaveStatus(kind) {
  const el = $('saveText')
  if (kind === 'saving') {
    el.textContent = '保存中…'
  } else if (kind === 'error') {
    el.textContent = '保存失败 · 点这里重试'
  } else {
    const d = new Date()
    el.textContent = `已存本机 ${pad(d.getHours())}:${pad(d.getMinutes())}`
  }
  el.disabled = kind !== 'error'
  el.classList.toggle('err', kind === 'error')
  el.title = kind === 'error' ? '数据还没写进磁盘，点一下重试' : ''
}

/** 存盘前统一盖上当前结构版本号，老版本数据会被 migrateData 先补成新结构 */
let persistedSettings={}, displaySettingDraft={}
function captureRawSettings(source, migrated) {
  const raw = Object.fromEntries(['profile','goalHistory'].filter(k=>Object.hasOwn(source||{},k))
    .map(k=>[k,structuredClone(source[k])]))
  // Only carry the explicit v1 conversion. Defaults shown on screen are not saved settings.
  if (migrated && Object.hasOwn(raw.profile || {}, 'calTarget') && !Object.hasOwn(migrated.profile, 'calTarget')) {
    delete raw.profile.calTarget
    raw.profile.deficit = migrated.profile.deficit
  }
  return raw
}
function projectSettingsView(redraw=true) {
  const loaded=migrateData({version:DATA_VERSION,...structuredClone(persistedSettings)})
  state.profile={...loaded.profile,...displaySettingDraft}
  if(Object.hasOwn(persistedSettings,'goalHistory'))state.goalHistory=structuredClone(persistedSettings.goalHistory)
  else delete state.goalHistory
  if(!redraw)return
  renderSettings();renderToday();renderStats()
  if($('view-weight').classList.contains('active'))renderWeight()
}
const settingDrafts=window.LeanSettingsDrafts.create({
  goal:()=>currentGoal(),
  preview:values=>{state.profile={...state.profile,...values}},
  ready:()=>bootOk&&!restoring,
  present(values,verified){
    if(verified)persistedSettings=captureRawSettings(verified)
    displaySettingDraft=values
    projectSettingsView()
  },
  toast:message=>toast(message)
})
function snapshotForSave() {
  const {profile,goalHistory,...journal}=state
  return {...journal,...structuredClone(persistedSettings),version:DATA_VERSION}
}

let syncDiskReady=false
let diskWriteVersion=0
let writing=0
// Consumption follows a successful write, not a timer; retries and interleaved
// saves must not lose a click. Nothing in a restore/import enters this queue.
let removalClicks=[]
function removed(event,table,id) {
  if(!event?.isTrusted || event.type!=='click' || id==null)return
  removalClicks.push({table,id})
}
function undoRow(table,row,index) {
  const rows=state[table]
  if(rows.some(x=>table==='weights'?x.date===row.date:x===row||row.id!=null&&x.id===row.id))return
  rows.splice(Math.max(0,index),0,row)
}
const removedWeights=new Map()
function save(commit=false) {
  diskWriteVersion++
  syncDiskReady=false
  window.LeanAccount?.edited()
  setSaveStatus('saving')
  clearTimeout(saveTimer)
  // For a completed single-button edit post the fsync IPC before paint;
  // keep normal coalescing for compound or intermediate form edits.
  const fast=window.LeanAccount?.lowLatency()
  if(fast&&commit===true){void saveNow(true,window.LeanAccount?.previewEpoch?.());return}
  saveTimer = setTimeout(() => { saveNow(true) }, fast?0:150)
}

async function saveNow(silent,previewEpoch) {
  clearTimeout(saveTimer)
  saveTimer=null
  const written=++diskWriteVersion
  writing=written
  syncDiskReady=false
  try {
    const sent=removalClicks.slice()
    await window.lean.saveData(snapshotForSave(),sent,previewEpoch)
    if(sent.length)removalClicks=removalClicks.filter(item=>!sent.includes(item))
    if(writing===written)writing=0
    if(written===diskWriteVersion){
      syncDiskReady=true
      setSaveStatus('saved')
      window.LeanAccount?.saved()
    }
    return true
  } catch (err) {
    if(writing===written)writing=0
    // 磁盘满、文件被占用都走这里：界面要留着，让用户能重试，而不是整页报错
    console.error('[Lean] 保存失败', err)
    setSaveStatus('error')
    if (!silent) toast(`保存失败：${err && err.message ? err.message : '写不进磁盘'}`)
    return false
  }
}

/* ---------------- aggregates ---------------- */

function totalsOf(list) {
  return list.reduce((acc, m) => ({
    kcal: acc.kcal + (m.kcal || 0),
    carbs: acc.carbs + (m.carbs || 0),
    fat: acc.fat + (m.fat || 0),
    protein: acc.protein + (m.protein || 0)
  }), { kcal: 0, carbs: 0, fat: 0, protein: 0 })
}

function mealsOf(date) { return state.meals.filter((m) => m.date === date) }

function amountLabel(m) {
  // 份数用「×n份」表示：2份 → ×2份，0.5份 → ×0.5份
  if (m.servings) return `×${round2(m.servings)}${m.unit || '份'}`
  if (m.grams) return `${m.grams}g`
  return ''
}

/* ---------------- today ---------------- */

/** 某一天默认的那条冷知识（只由日期决定，所以回看某天永远是同一条） */
function defaultTipIndex(key) {
  return Math.floor(Date.parse(key + 'T00:00:00+08:00') / 864e5) % TIPS.length
}

/** 每天按日期挑一条；用户手动「换一条」后记进 state.tipByDate，回看这天仍是换过的那条 */
function renderTip() {
  if (typeof TIPS === 'undefined' || !TIPS.length) return
  const key = viewDate
  const saved = state.tipByDate && state.tipByDate[key]
  const idx = Number.isInteger(saved) ? saved : defaultTipIndex(key)
  $('tipText').textContent = TIPS[(idx + TIPS.length) % TIPS.length]
}

function renderToday(appended) {
  const key = viewDate
  $('dateLabel').textContent = labelOf(key)

  const list = mealsOf(key)
  const sum = totalsOf(list)
  const { goal, baseline, burn, credit, budget: allow, remaining: remain, deficit } = dailyBalance(key, sum.kcal)
  $('balanceValue').textContent = goal && list.length ? fmt(Math.abs(deficit)) : '—'
  $('balanceLabel').textContent = !goal ? '估算缺口' : deficit < 0 ? '估算盈余' : deficit === 0 && list.length ? '估算持平' : '估算缺口'
  $('journalTitle').textContent = key === todayKey() ? '今日记录' : '当日记录'
  $('nextDay').disabled = key >= todayKey()

  const big = $('remainBig')
  big.textContent = goal ? fmt(Math.abs(remain)) : '—'
  big.classList.toggle('over', remain < 0)
  $('remainLabel').textContent = !goal ? '当日目标未知' : remain < 0 ? '超出预算' : '剩余预算'

  $('eatenBig').textContent = fmt(sum.kcal)
  $('capBig').textContent = goal ? fmt(allow) : '—'
  $('exCreditBig').textContent = !goal ? '—' : credit ? `+${fmt(credit)}` : '0'
  $('budgetLine').textContent = goal
    ? `消耗 ${fmt(baseline)} ${goal.deficit >= 0 ? '− 缺口' : '+ 盈余'} ${fmt(Math.abs(goal.deficit))}` +
      (credit ? ` + 运动 ${fmt(credit)}` : '') + ` = 上限 ${fmt(allow)}`
    : '这一天没有可用的目标快照。只显示实际记录，不用现在的目标倒推。'

  const pct = allow > 0 ? sum.kcal / allow : goal && sum.kcal > 0 ? 1 : 0
  const C = 2 * Math.PI * 52
  const ring = $('ringFg')
  ring.style.strokeDashoffset = String(C * (1 - Math.min(pct, 1)))
  ring.classList.toggle('over', remain < 0)
  $('ringPct').textContent = allow > 0 ? `${Math.round(pct * 100)}%` : '—'

  // protein
  const pT = proTarget()
  const pPct = pT > 0 ? Math.min(sum.protein / pT, 1) : 0
  $('proteinText').textContent = `${round1(sum.protein)} / ${pT} g`
  $('proteinBar').style.width = `${pPct * 100}%`
  $('proteinBar').style.background = pPct >= 1 ? 'var(--green)' : 'var(--green-soft)'

  // carbs: 目标 ± 浮动
  const cT = carbTarget()
  const cR = carbRange()
  const upper = Math.max(cT + cR, 1)
  const scale = Math.max(upper, sum.carbs, 1)
  $('carbText').textContent = cT ? `${round1(sum.carbs)} / ${cT} ±${cR} g` : `${round1(sum.carbs)} g`
  $('carbBar').style.width = `${Math.min(100, (sum.carbs / scale) * 100)}%`
  const band = $('carbBand')
  if (cT && cR) {
    const left = Math.max(0, ((cT - cR) / scale) * 100)
    const width = Math.max(0, ((2 * cR) / scale) * 100)
    band.style.left = `${left}%`
    band.style.width = `${width}%`
    band.style.display = ''
  } else {
    band.style.display = 'none'
  }
  const carbOut = cT > 0 && (sum.carbs < cT - cR || sum.carbs > cT + cR)
  $('carbText').classList.toggle('warn', carbOut)

  // fat
  $('fatText').textContent = `${round1(sum.fat)} g`
  $('fatBar').style.width = `${Math.min(100, (sum.fat / Math.max(70, sum.fat)) * 100)}%`

  renderTip()
  $('mealTotal').textContent = list.length ? `${fmt(sum.kcal)} kcal` : '—'
  $('exerciseTotal').textContent = burn ? `消耗 ${fmt(burn)}` + (goal ? ` · 加回 ${fmt(credit)}` : '') : '—'

  renderChips()
  renderFavs()
  renderMealList(list,appended?.date===key?appended.meal:null)
  if(!appended)renderExerciseList(key)
}

function renderChips() {
  const box = $('recentChips')
  box.innerHTML = ''
  const seen = new Set()
  const recent = []
  for (let i = state.meals.length - 1; i >= 0 && recent.length < 5; i--) {
    const m = state.meals[i]
    const k = m.name + '|' + (m.grams || m.servings || 0)
    if (seen.has(k)) continue
    seen.add(k)
    recent.push(m)
  }
  for (const m of recent) {
    const b = document.createElement('button')
    b.className = 'chip'
    b.textContent = amountLabel(m) ? `${m.name} ${amountLabel(m)}` : m.name
    b.title = '再记一次到当前日期'
    b.onclick = () => {
      state.meals.push({ ...m, id: uid(), date: viewDate, ts: Date.now(), meal: defaultMeal() })
      save()
      renderToday()
    }
    box.appendChild(b)
  }
}

/* ---------------- 常吃 ---------------- */

// 兼容旧品牌名称，保留历史记录与同名自建食物。
let foodNames
function foodName(name) {
  if (!foodNames) {
    foodNames = new Map()
    for (const f of foods) for (const old of f.legacy || []) foodNames.set(old, f.n)
    for (const f of foods) foodNames.delete(f.n)
  }
  return foodNames.has(name) && !state.customFoods.some(f => f.n === name) ? foodNames.get(name) : name
}

function favoriteBindings() {
  return Array.isArray(state._leanFavoriteLinksV1)?state._leanFavoriteLinksV1:[]
}
function bindFavoriteKeys() {
  const next=[]
  for(const key of state.favorites||[]) {
    const prior=favoriteBindings().find(l=>l?.key===key && l.id!=null)
    if(prior){next.push({key,id:prior.id});continue}
    const candidates=state.customFoods.filter(f=>f.n===key && f.id!=null)
    if(candidates.length===1)next.push({key,id:candidates[0].id})
  }
  if(next.length)state._leanFavoriteLinksV1=next
  else delete state._leanFavoriteLinksV1
}
function favItem(name) {
  const link=favoriteBindings().find(l=>l?.key===name)
  if(link) {
    const matches=state.customFoods.filter(f=>f.id===link.id)
    return matches.length===1?{...matches[0],custom:true}:null
  }
  name = foodName(name)
  const own = state.customFoods.find(f => f.n === name)
  return own ? { ...own, custom: true } : foods.find(f => f.n === name) || null
}

function isFav(name) {
  return (state.favorites || []).some(n => favItem(n)?.n === foodName(name))
}

function toggleFav(name,event,exactKey) {
  if (!Array.isArray(state.favorites)) state.favorites = []
  const matches=n=>exactKey!==undefined?n===exactKey:favItem(n)?.n===foodName(name)
  const i = state.favorites.findIndex(matches)
  if (i >= 0) {
    for(const key of state.favorites.filter(matches))removed(event,'favorites',key)
    state.favorites = state.favorites.filter(n => !matches(n))
  } else {
    if(exactKey!==undefined || state.favorites.includes(name))return toast('同名常吃已关联其他食物，请先核对。')
    state.favorites.push(name)
  }
  bindFavoriteKeys()
  save()
  renderFavs()
  renderFavList()
}

function addFavQuick(name) {
  const f = favItem(name)
  if (!f) { toast(`${name} 已经不在食物库里了`); return }
  const qty = f.custom || f.per ? 1 : (f.g || 100)
  if (!addFoodEntry(f, qty, defaultMeal())) return
  renderToday()
  renderStats()
}

function renderFavs() {
  const box = $('favChips')
  if (!box) return
  box.innerHTML = ''
  const favs = (state.favorites || []).filter((n) => favItem(n)).slice(0, 10)
  if (!favs.length) {
    box.style.display = 'none'
    return
  }
  box.style.display = ''
  for (const n of favs) {
    const f = favItem(n)
    const b = document.createElement('button')
    b.className = 'chip fav'
    b.textContent = f.n + (f.custom ? ' · 1份' : f.per ? ` · 1${f.u || '份'}` : ` · ${f.g || 100}g`)
    b.title = '一键记一笔'
    b.onclick = () => addFavQuick(n)
    box.appendChild(b)
  }
}

function renderFavList() {
  const box = $('favList')
  if (!box) return
  box.innerHTML = ''
  const favs = (state.favorites || []).map((n) => ({ n, f: favItem(n) })).filter((x) => x.f)
  $('favCount').textContent = `${favs.length} 个`
  if (!favs.length) {
    box.innerHTML = '<div class="empty">在食物详情页点 ☆ 就能加到这里，之后在饮食页一键记录。</div>'
    return
  }
  for (const { n, f } of favs) {
    const row = document.createElement('div')
    row.className = 'food-row'
    const meta = f.custom ? `${f.k} kcal · 每份` : f.per ? `${f.k} kcal · 每${f.u || '份'}` : `${f.k} kcal · /100g`
    row.innerHTML = `<span class="fn">${escapeHtml(f.n)}</span><span class="fm">${meta}</span><button class="del" title="移出常吃">×</button>`
    row.querySelector('.del').onclick = (event) => toggleFav(f.n,event,n)
    box.appendChild(row)
  }
}


/* ---------------- 记录附图 ---------------- */

// 待保存的图片文件名（手填食物 / 手填运动各一份）
let draftPhotos = []
let draftOriginals = new Set()
let draftPhotoTarget = 'm'

const MAX_SIDE = 1600

// 把用户选的图压到最长边 1600px，再转成 dataURL 给主进程落地。
function shrinkImage(file) {
  return new Promise((resolve, reject) => {
    const url = URL.createObjectURL(file)
    const img = new Image()
    img.onload = () => {
      let { width: w, height: h } = img
      const scale = Math.min(1, MAX_SIDE / Math.max(w, h))
      w = Math.round(w * scale)
      h = Math.round(h * scale)
      const canvas = document.createElement('canvas')
      canvas.width = w
      canvas.height = h
      const ctx = canvas.getContext('2d')
      ctx.drawImage(img, 0, 0, w, h)
      URL.revokeObjectURL(url)
      // webp 体积小很多；老引擎不支持时自动退回 png
      let out = canvas.toDataURL('image/webp', 0.86)
      if (!out.startsWith('data:image/webp')) out = canvas.toDataURL('image/jpeg', 0.86)
      resolve(out)
    }
    img.onerror = () => {
      URL.revokeObjectURL(url)
      reject(new Error('这张图读不出来'))
    }
    img.src = url
  })
}

let photoRequest = 0
async function attachPhotos(fileList) {
  const file = fileList && fileList[0]
  if (!file || !/^image\/(png|jpe?g|webp)$/.test(file.type)) return toast('请选择 jpg、png 或 webp 图片')
  const request = ++photoRequest
  const modal = $({m:'modal', e:'exModal', cf:'cfModal'}[draftPhotoTarget])
  try {
    const res = await window.lean.addImage(await shrinkImage(file))
    if (!res.ok) return toast(res.error || '图片保存失败')
    if (request !== photoRequest || !modal?.classList.contains('on')) {
      await window.lean.deleteImage(res.file)
      return
    }
    const old = draftPhotos[0]
    draftPhotos = [res.file]
    renderThumbs()
    if (old && !draftOriginals.has(old)) await window.lean.deleteImage(old)
  } catch (err) { toast(err.message || '图片读不出来') }
}

function renderThumbs() {
  const box = $({ e: 'eThumbs', cf: 'cfThumbs' }[draftPhotoTarget] || 'mThumbs')
  if (!box) return
  const btn = $({ e: 'ePhoto', cf: 'cfPhoto', m: 'mPhoto' }[draftPhotoTarget])
  const label = btn.querySelector('span') || btn
  label.textContent = draftPhotos.length ? '替换附图' : '添加附图'
  box.innerHTML = ''
  if (!draftPhotos.length) {
    box.style.display = 'none'
    return
  }
  box.style.display = ''
  draftPhotos.forEach((file, i) => {
    const wrap = document.createElement('div')
    wrap.className = 'thumb'
    const img = document.createElement('img')
    img.alt = '附图'
    img.onclick = () => openLightbox(file)
    const rm = document.createElement('button')
    rm.className = 'rm'
    rm.type = 'button'
    rm.textContent = '✕'
    rm.title = '去掉这张'
    rm.onclick = async (ev) => {
      ev.stopPropagation()
      const wasOriginal = draftOriginals.has(file)
      draftPhotos.splice(i, 1)
      // 原本就属于这条记录的图先留着，等保存时再清理；本次新加的可以直接删
      if (!wasOriginal) await window.lean.deleteImage(file)
      renderThumbs()
    }
    wrap.appendChild(img)
    wrap.appendChild(rm)
    box.appendChild(wrap)
    showThumbImage(img, file)
  })
}

async function showThumbImage(imgEl, file) {
  const src = await window.lean.readImage(file)
  if (src) imgEl.src = src
  else imgEl.style.visibility = 'hidden'
}

async function openLightbox(file) {
  const src = await window.lean.readImage(file)
  if (!src) return toast('这张图找不到了')
  $('lightboxImg').src = src
  $('lightbox').style.display = 'flex'
}

function closeLightbox() {
  $('lightbox').style.display = 'none'
  $('lightboxImg').removeAttribute('src')
}

function resetPhotos(target, originals) {
  photoRequest++
  draftPhotos = []
  draftPhotoTarget = target
  // 记录一下「打开弹窗时就已经存在的图」：在弹窗里点 ✕ 只从草稿里拿掉，
  // 真删文件要等点了保存——否则取消编辑会把原记录的照片一起删掉。
  draftOriginals = new Set((originals || []).filter(Boolean))
  renderThumbs()
}

/** 保存时把「原本有、现在不要了」的图片真正删掉；保留的不动 */
function cleanupRemovedOriginals() {
  for (const file of draftOriginals) {
    if (!draftPhotos.includes(file)) window.lean.deleteImage(file).catch(() => {})
  }
  draftOriginals = new Set()
}

// 记录列表里的小缩略图
function attachShotIcon(imgEl, file) {
  window.lean.readImage(file).then((src) => {
    if (src) imgEl.src = src
    else imgEl.remove()
  })
}

/** 动态图：新数据存文件名，老数据可能还是内嵌 data URL，两种都认 */
function showFeedImage(imgEl, src) {
  if (String(src).startsWith('data:image/')) { imgEl.src = src; return }
  attachShotIcon(imgEl, src)
}

// 删除记录后有 6 秒撤销窗口，图片先排队，撤销时取消。
// 以前是立刻删文件，一撤销就变成一条指着空文件的记录。
const pendingPhotoDeletes = new Map()
const PHOTO_DELETE_DELAY = 6500

function dropPhoto(file) {
  if (!file || pendingPhotoDeletes.has(file)) return
  const timer = setTimeout(() => {
    pendingPhotoDeletes.delete(file)
    window.lean.deleteImage(file).catch(() => {})
  }, PHOTO_DELETE_DELAY)
  pendingPhotoDeletes.set(file, timer)
}

/** 撤销删除时把图片从待删队列里拿回来 */
function keepPhoto(file) {
  const timer = pendingPhotoDeletes.get(file)
  if (!timer) return
  clearTimeout(timer)
  pendingPhotoDeletes.delete(file)
}

function renderMealList(list,changed) {
  const box = $('mealList')
  $('mealHead').style.display = list.length ? '' : 'none'
  const partial=MEAL_ORDER.includes(changed)&&box.dataset.viewDate===viewDate
  box.dataset.viewDate=viewDate
  if(!partial)box.innerHTML=''
  else box.querySelector('.empty')?.remove()
  const sumBox = $('mealSum')
  if (!list.length) {
    box.innerHTML = '<div class="empty">这一天还没有饮食记录。</div>'
    if (sumBox) sumBox.style.display = 'none'
    return
  }
  // 当天总计：热量 + 碳水 / 脂肪 / 蛋白
  if (sumBox) {
    const t = totalsOf(list)
    sumBox.style.display = ''
    sumBox.innerHTML = `
      <span class="name">总计 · ${list.length} 项</span>
      <span class="num">${fmt(t.kcal)}</span>
      <span class="num c">${round1(t.carbs)}</span>
      <span class="num f">${round1(t.fat)}</span>
      <span class="num p">${round1(t.protein)}</span>
      <span class="blank"></span>`
  }
  for (const key of MEAL_ORDER) {
    if(partial&&changed!==key)continue
    const items = list.filter((m) => m.meal === key)
    if (!items.length) continue
    const sum = totalsOf(items)
    const group = document.createElement('div')
    group.className = 'meal-group'
    group.dataset.meal=key

    const title = document.createElement('div')
    title.className = 'meal-title'
    title.innerHTML = `<span>${MEAL_LABELS[key]}</span><b>${fmt(sum.kcal)} kcal</b>`
    group.appendChild(title)

    for (const m of items) {
      const row = document.createElement('div')
      row.className = 'entry'
      row.innerHTML = `
        <span class="name" title="点击修改名称和热量">${escapeHtml(m.name)}<img class="shot" alt="附图"></span><span class="qty-step" title="点击改份数">${escapeHtml(amountLabel(m) || '改份数')}</span>${m.servings > 1 ? '<button class="qty-adj minus-one" title="只删掉其中一份">−1份</button>' : ''}${(m.servings > 0 || !(m.grams > 0)) ? '<button class="qty-adj plus-one" title="再加一份">+1份</button>' : ''}${m.servings > 0 ? '<button class="qty-adj times-two" title="份数翻倍，热量和营养素一起翻倍">×2</button><button class="qty-adj div-two" title="份数减半，热量和营养素一起减半">÷2</button>' : ''}
        <span class="num">${fmt(m.kcal)}</span>
        <span class="num c">${round1(m.carbs || 0)}</span>
        <span class="num f">${round1(m.fat || 0)}</span>
        <span class="num p">${Number.isFinite(m.protein) ? round1(m.protein) : '—'}</span>
        <button class="del" title="删除整条">×</button>`
      const shotEl = row.querySelector('.shot')
      if (m.photo) {
        shotEl.title = '点击看大图'
        shotEl.onclick = (ev) => { ev.stopPropagation(); openLightbox(m.photo) }
        attachShotIcon(shotEl, m.photo)
      } else shotEl.remove()
      row.querySelector('.name').onclick = () => openEdit(m)
      const qtyEl = row.querySelector('.qty-step')
      if (qtyEl) qtyEl.onclick = () => editServings(m)
      const minusEl = row.querySelector('.minus-one')
      if (minusEl) minusEl.onclick = (ev) => { ev.stopPropagation(); stepServings(m, -1) }
      const plusEl = row.querySelector('.plus-one')
      if (plusEl) plusEl.onclick = (ev) => { ev.stopPropagation(); stepServings(m, 1) }
      const x2El = row.querySelector('.times-two')
      if (x2El) x2El.onclick = (ev) => { ev.stopPropagation(); stepServings(m, 0, 2) }
      const d2El = row.querySelector('.div-two')
      if (d2El) d2El.onclick = (ev) => { ev.stopPropagation(); stepServings(m, 0, 0.5) }
      row.querySelector('.del').onclick = (event) => {
        removed(event,'meals',m.id)
        const index = state.meals.indexOf(m)
        state.meals = state.meals.filter((x) => x !== m)
        dropPhoto(m.photo)
        save()
        renderToday()
        renderStats()
        toast($('syncControls').hidden ? `已删除「${m.name}」` : `已在本机删除「${m.name}」`, {
          action: {
            run: (event) => {
              keepPhoto(m.photo)
              if(event?.isTrusted&&event.type==='click')removalClicks.push({table:'meals',id:m.id,undo:true})
              undoRow('meals',m,index)
              save()
              renderToday()
              renderStats()
            }
          }
        })
      }
      group.appendChild(row)
    }
    if(partial){
      const old=box.querySelector('[data-meal="'+key+'"]')
      if(old)old.replaceWith(group)
      else{
        const next=[...box.children].find(el=>MEAL_ORDER.indexOf(el.dataset.meal)>MEAL_ORDER.indexOf(key))
        box.insertBefore(group,next||null)
      }
    }else box.appendChild(group)
  }
}

function renderExerciseList(date) {
  const box = $('exerciseList')
  const list = exercisesOf(date)
  box.innerHTML = ''
  if (!list.length) {
    box.innerHTML = '<div class="empty">这一天还没有运动记录。</div>'
    return
  }
  for (const e of list) {
    const row = document.createElement('div')
    row.className = 'exercise-row'
    const amount = e.unit && e.unit !== '分钟' ? `${e.qty} ${e.unit}` : `${e.minutes ?? e.qty} 分钟`
    row.innerHTML = `
      <span class="name">${escapeHtml(e.name)}<img class="shot" alt="附图"><span class="meta"> · ${amount}</span></span>
      <span class="burn">${fmt(e.kcal)} kcal</span>
      <span class="credit">${creditText(date, e.kcal || 0, false)}</span>
      <button class="del" title="删除">×</button>`
    const exShot = row.querySelector('.shot')
    if (e.photo) {
      exShot.title = '点击看大图'
      exShot.onclick = () => openLightbox(e.photo)
      attachShotIcon(exShot, e.photo)
    } else exShot.remove()
    row.querySelector('.del').onclick = (event) => {
      removed(event,'exercises',e.id)
      const index = state.exercises.indexOf(e)
      state.exercises = state.exercises.filter((x) => x !== e)
      dropPhoto(e.photo)
      save()
      renderToday()
      renderStats()
      toast(`已删除「${e.name}」`, {
        action: {
          run: (event) => {
            if(event?.isTrusted&&event.type==='click')removalClicks.push({table:'exercises',id:e.id,undo:true})
            keepPhoto(e.photo)
            undoRow('exercises',e,index)
            save()
            renderToday()
            renderStats()
          }
        }
      })
    }
    box.appendChild(row)
  }
}

/* ---------------- weight ---------------- */

function renderWeightGoal() {
  const current = latestWeight()
  const target = Number(state.profile.targetWeight)
  const hasTarget = Number.isFinite(target) && target > 0
  const difference = hasTarget && current ? round2(target - current) : null
  let label = '尚未设置目标'
  if (hasTarget) {
    if (difference === null) label = '等待首次称重'
    else if (difference === 0) label = '已达到目标体重'
    else label = difference > 0 ? '还需增' : '还需减'
  }
  $('goalDirection').textContent = label
  $('goalDistance').textContent = difference ? fmtKg(Math.abs(difference)) : ''
  $('goalUnit').textContent = difference ? 'kg' : ''
  const context = []
  if (current) context.push('最近体重 ' + fmtKg(current) + ' kg')
  if (hasTarget) context.push('目标 ' + fmtKg(target) + ' kg')
  $('goalContext').textContent = context.join('　·　')
  $('editGoal').textContent = hasTarget ? '调整目标' : '设置目标'
}

function editWeightGoal(editing) {
  $('goalForm').hidden = !editing
  $('goalSummary').hidden = editing
  $('editGoal').hidden = editing
  $('editGoal').setAttribute('aria-expanded', String(editing))
  if (editing) {
    $('planTarget').value = state.profile.targetWeight ?? ''
    $('planDeficit').value = state.profile.deficit ?? 0
    $('planTarget').focus()
  } else {
    $('editGoal').focus()
  }
}

// ---------- 动态 ----------
function fmtPostTime(ts) {
  const d = new Date(ts)
  const x = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${x(d.getMonth() + 1)}-${x(d.getDate())} ${x(d.getHours())}:${x(d.getMinutes())}`
}

/** 最近记录用的短日期：今天 / 昨天 / 10月27日 */
function fmtDate(ts) {
  if (!Number.isFinite(ts) || ts <= 0) return '时间未知'
  const offset = 8 * 3600000
  const d = new Date(ts + offset)
  if (!Number.isFinite(d.getTime())) return '时间未知'
  const days = Math.floor((Date.now() + offset) / 86400000) - Math.floor((ts + offset) / 86400000)
  if (days === 0) return '今天'
  if (days === 1) return '昨天'
  return `${d.getUTCMonth() + 1}月${d.getUTCDate()}日`
}

function latestKg() {
  const asc = [...state.weights].sort((a, b) => a.date.localeCompare(b.date))
  return asc.length ? asc[asc.length - 1].kg : null
}

function renderFeed() {
  const box = $('feedList')
  const list = state.feed || []
  if (!list.length) {
    box.innerHTML = '<div class="feed-empty"><svg aria-hidden="true" class="line-icon" viewBox="0 0 24 24"><path d="M5 4h14q2 0 2 2v10q0 2-2 2h-9l-5 3v-3q-2 0-2-2V6q0-2 2-2Z M7 9h10M7 13h6"/></svg><h2>还没有动态</h2><p>写下今天的感受，或留一张照片。</p><button class="ghost-btn">记录第一条动态</button></div>'
    box.querySelector('button').onclick = () => $('newPost').click()
    return
  }
  box.innerHTML = ''
  for (const p of list) {
    const el = document.createElement('div')
    el.className = 'feed-card'
    const kg = p.kg != null ? `<span class="feed-kg">${fmtKg(p.kg)} kg</span>` : ''
    el.innerHTML = `<div class="feed-head"><span>${fmtPostTime(p.ts)}</span>${kg}<button class="link del">删除</button></div>
      ${p.text ? `<p class="feed-text">${escapeHtml(p.text).replace(/\n/g, '<br>')}</p>` : ''}
      ${p.img ? '<img class="feed-img" alt="">' : ''}`
    const pic = el.querySelector('.feed-img')
    if (pic) showFeedImage(pic, p.img)
    el.querySelector('.del').onclick = (event) => {
      removed(event,'feed',p.id)
      state.feed = state.feed.filter((x) => x !== p)
      dropPhoto(p.img)
      save()
      renderFeed()
    }
    box.appendChild(el)
  }
}

let postImg = null

function openPost() {
  postImg = null
  $('postText').value = ''
  $('postPreview').innerHTML = ''
  const kg = latestKg()
  $('postMeta').textContent = kg != null ? `会带上当前体重 ${fmtKg(kg)} kg` : '还没有体重记录'
  $('postModal').classList.add('on')
  focusWhenOpen('postText',30)
}

function compressImage(file) {
  return new Promise((resolve) => {
    const reader = new FileReader()
    reader.onload = () => {
      const img = new Image()
      img.onload = () => {
        const max = 1280
        const scale = Math.min(1, max / Math.max(img.width, img.height))
        const cv = document.createElement('canvas')
        cv.width = Math.round(img.width * scale)
        cv.height = Math.round(img.height * scale)
        cv.getContext('2d').drawImage(img, 0, 0, cv.width, cv.height)
        resolve(cv.toDataURL('image/jpeg', 0.82))
      }
      img.src = reader.result
    }
    reader.readAsDataURL(file)
  })
}

function renderWeight() {
  renderWeightGoal()
  const key = $('weightDate').value || todayKey()
  $('weightDateBtn').textContent = labelOf(key)
  const rec = state.weights.find((w) => w.date === key)
  $('weightInput').value = rec ? rec.kg : ''
  $('weightHint').textContent = rec ? '这一天已记录，修改后点「更新」' : '这一天还没记，填个数点「记录」'

  const all = [...state.weights].sort((a, b) => a.date.localeCompare(b.date))
  const newest = all[all.length - 1]
  const displayed = rec || newest
  $('wnLabel').textContent = rec ? '所选日期体重' : '最新体重'
  $('wLatest').textContent = displayed ? fmtKg(displayed.kg) : '—'
  const previous = displayed && all[all.indexOf(displayed) - 1]
  const change = previous ? round2(displayed.kg - previous.kg) : null
  $('wLatestMeta').textContent = displayed
    ? labelOf(displayed.date) + (previous ? ` · 比上次 ${change > 0 ? '+' : ''}${fmtKg(change)} kg` : '')
    : '还没有体重记录'
  $('saveWeight').textContent = rec ? '更新' : '记录'

  // 近期变化速度：近 30 天 / 近 90 天
  const ws = all
  const last = newest
  const bits = []
  for (const span of [30, 90]) {
    const cut = shiftDay(todayKey(), -(span - 1))
    const first = ws.find((w) => w.date >= cut)
    if (!first || !last || first.date === last.date) continue
    const diff = round2(last.kg - first.kg)
    bits.push(`近 ${span} 天  ${diff > 0 ? '+' : ''}${fmtKg(diff)} kg`)
  }
  $('weightTrend').textContent = bits.length ? bits.join(' · ') : ''

  renderWeightHistory()
}

function renderWeightHistory() {
  const box = $('weightList')
  const allRows = [...state.weights].sort((a, b) => b.date.localeCompare(a.date))
  // 按年筛选：记录一多，全都铺出来要滚很久
  const years = [...new Set(allRows.map((w) => w.date.slice(0, 4)))].sort().reverse()
  if (!years.includes(weightYear)) weightYear = 'all'
  const shown = weightYear === 'all' ? allRows : allRows.filter((w) => w.date.startsWith(weightYear))
  const sel = $('weightYear')
  if (sel) {
    sel.innerHTML = ['<option value="all">全部</option>']
      .concat(years.map((y) => `<option value="${y}">${y} 年</option>`))
      .join('')
    sel.value = weightYear
    sel.style.display = years.length > 1 ? '' : 'none'
  }
  const sorted = shown.slice(0, weightLimit)
  const more = $('moreWeights')
  more.hidden = sorted.length >= shown.length
  more.textContent = '再显示 ' + Math.min(60, shown.length - sorted.length) + ' 条'
  more.onclick = () => { weightLimit += 60; renderWeightHistory() }
  const count = $('weightCount')
  if (count) count.textContent = shown.length > sorted.length ? `已显示 ${sorted.length} 条，共 ${shown.length} 条` : shown.length ? `共 ${shown.length} 条` : ''
  const asc = [...state.weights].sort((a, b) => a.date.localeCompare(b.date))
  const baseOf = (key) => {
    const cut = shiftDay(key, -7)
    let base = null
    for (const w of asc) { if (w.date <= cut) base = w; else break }
    return base
  }
  if (!sorted.length) {
    box.innerHTML = '<div class="empty">还没有体重记录。</div>'
    return
  }
  box.innerHTML = ''
  sorted.forEach((w) => {
    const prev = baseOf(w.date)
    const delta = prev && prev.date !== w.date ? round2(w.kg - prev.kg) : null
    const row = document.createElement('div')
    row.className = 'wrow'
    row.innerHTML = `
      <span class="d">${labelOf(w.date)}</span>
      <span class="v">${fmtKg(w.kg)} kg</span>
      <span class="k ${delta > 0 ? 'up' : delta < 0 ? 'down' : ''}">${
        delta === null ? '' : delta > 0 ? `+${fmtKg(delta)}` : fmtKg(delta)}</span>
      <button class="del" title="删除这条">×</button>`
    const delBtn = row.querySelector('.del')
    if (delBtn) delBtn.onclick = (event) => {
      removed(event,'weights',w.date)
      removedWeights.set(w.date,w.id)
      const index = state.weights.indexOf(w)
      state.weights = state.weights.filter((x) => x !== w)
      save()
      renderWeight()
      renderStats()
      renderToday()
      renderSettings()
      toast(`已删除 ${labelOf(w.date)} 的体重`, {
        action: {
          run: (event) => {
            if(event?.isTrusted&&event.type==='click')removalClicks.push({table:'weights',id:w.date,undo:true})
            undoRow('weights',w,index)
            save()
            renderWeight()
            renderStats()
            renderToday()
            renderSettings()
          }
        }
      })
    }
    box.appendChild(row)
  })
}

/* ---------------- stats ---------------- */

// 水等确实记了 0 kcal 的食物与空日不同。没有饮食记录不参与日均和达标判断。
function recordedIntake(date) {
  const rows = mealsOf(date)
  return rows.length ? totalsOf(rows).kcal : null
}

function budgetStatus(date, intake, budget) {
  if (intake == null) return 'none'
  const goal = goalOn(date)
  if (!goal || budget == null) return 'unknown'
  if (intake > budget + goal.kcalFuzz) return 'over'
  if (date !== todayKey() && intake < budget * goal.kcalLow / 100) return 'low'
  return 'ok'
}

function renderStats() {
  const today = parseDay(todayKey())
  const span = statsPeriod === 'week' ? 7 : statsPeriod === 'month' ? 30 : Math.max(1, Math.round((today - parseDay(`${today.getFullYear()}-01-01`)) / 864e5) + 1)
  const days = []
  for (let i = span - 1; i >= 0; i--) {
    const d = new Date(today)
    d.setDate(d.getDate() - i)
    days.push(dayKeyOf(d))
  }

  const intakes = days.map(recordedIntake)
  const logged = intakes.filter((v) => v != null)
  const avg = logged.length ? Math.round(logged.reduce((a, b) => a + b, 0) / logged.length) : 0
  const burned = days.reduce((s, k) => s + exerciseBurn(k), 0)
  const dayStatus = days.map((k, i) => budgetStatus(k, intakes[i], dailyBalance(k, intakes[i]).budget))
  const comparable = logged.length - dayStatus.filter(s => s === 'unknown').length
  const onTarget = dayStatus.filter((s) => s === 'ok').length

  const ws = [...state.weights].sort((a, b) => a.date.localeCompare(b.date))
  const periodWeights = ws.filter(w => w.date >= days[0] && w.date <= days[days.length - 1])
  const first = periodWeights[0]
  const last = periodWeights[periodWeights.length - 1]
  const periodDelta = first && first.date !== last.date ? round2(last.kg - first.kg) : null

  const grid = $('statGrid')
  grid.innerHTML = ''
  const prefix = statsPeriod === 'week' ? '近 7 天' : statsPeriod === 'month' ? '近 30 天' : '今年'
  const cells = [
    [`${prefix}日均摄入`, logged.length ? fmt(avg) : '—', 'kcal'],
    [`${prefix}运动消耗`, burned ? fmt(burned) : '—', 'kcal'],
    ['体重变化', periodDelta === null ? '记录不足' : `${periodDelta > 0 ? '+' : ''}${fmtKg(periodDelta)}`, periodDelta === null ? '' : 'kg'],
    ['预算范围内', comparable ? `${onTarget}` : '—', comparable ? `/ ${comparable} 天可比` : ' 暂无可比记录']
  ]
  const legend = (() => {
    const over = dayStatus.filter((s) => s === 'over').length
    const low = dayStatus.filter((s) => s === 'low').length
    const none = dayStatus.filter((s) => s === 'none').length
    const bits = []
    if (logged.length > comparable) bits.push(`目标未知 ${logged.length - comparable} 天`)
    if (low) bits.push(`记录偏少 ${low} 天`)
    if (over) bits.push(`超出 ${over} 天`)
    if (none) bits.push(`没记录 ${none} 天`)
    return bits.join(' · ')
  })()
  for (const [k, v, unit] of cells) {
    const el = document.createElement('div')
    el.className = 'stat'
    el.innerHTML = `<div class="k">${k}</div><div class="v">${v}<small>${unit}</small></div>`
    grid.appendChild(el)
  }
  const lg = document.createElement('div')
  lg.className = 'stat-legend'
  lg.textContent = legend
  if (legend) grid.appendChild(lg)

  renderCalMonth()
  renderReport(dayStatus, days, avg, logged.length)

  // 体重图：按所选跨度
  const wCut = shiftDay(todayKey(), -(weightRange - 1))
  const wPts = ws.filter((w) => w.date >= wCut)
  $('weightChart').innerHTML = weightSvg(wPts)
  if (wPts.length >= 2) {
    const a = wPts[0]
    const z = wPts[wPts.length - 1]
    const d = round2(z.kg - a.kg)
    const spanDays = Math.max(1, Math.round((parseDay(z.date) - parseDay(a.date)) / 864e5))
    const perWeek = round1((d / spanDays) * 7)
    const sign = (n) => (n > 0 ? '+' : '')
    $('weightDelta').textContent =
      `${fmtKg(a.kg)} → ${fmtKg(z.kg)} kg（${sign(d)}${fmtKg(d)}，${sign(perWeek)}${fmtKg(perWeek)}/周）`
  } else {
    $('weightDelta').textContent = '—'
  }

  // 热量图：按所选跨度
  const cDays = []
  for (let i = calRange - 1; i >= 0; i--) cDays.push(shiftDay(todayKey(), -i))
  const cValues = cDays.map(recordedIntake)
  $('calRangeTitle').textContent = `近 ${calRange} 天热量`
  $('calChart').innerHTML = calSvg(cDays, cValues)
  const loggedAll = cValues.filter((v) => v != null)
  $('calAvg').textContent = loggedAll.length
    ? `日均 ${fmt(loggedAll.reduce((a, b) => a + b, 0) / loggedAll.length)} kcal`
    : '—'
}

/* 日历看的月份：{ y, m }，默认当月；可以往前翻着看历史 */
let calCursor = null
function calCursorNow() {
  if (!calCursor) {
    const [y, m] = todayKey().split('-').map(Number)
    calCursor = { y, m }
  }
  return calCursor
}
function shiftCalMonth(delta) {
  const c = calCursorNow()
  const d = new Date(c.y, c.m - 1 + delta, 1)
  calCursor = { y: d.getFullYear(), m: d.getMonth() + 1 }
  renderCalMonth()
}

/* 月历显示估算的缺口或盈余，点击日期回看当天的记录。 */
const CAL_COLS = 7
function renderCalMonth() {
  const todayK = todayKey()
  const [ty, tm] = todayK.split('-').map(Number)
  const cur = calCursorNow()
  const y = cur.y
  const m = cur.m
  const daysInMonth = new Date(y, m, 0).getDate()
  const wrap = $('calMonth')
  wrap.innerHTML = ''

  const isCurrent = y === ty && m === tm
  const title = $('calTitle')
  title.textContent = `${y} 年 ${m} 月`
  title.className = isCurrent ? 'cur' : 'past'
  $('calNext').disabled = isCurrent

  // 月初空位：让 1 号落在正确的星期下（周一为第一列）
  const firstDow = (new Date(y, m - 1, 1).getDay() + 6) % 7
  const pad = (n) => String(n).padStart(2, '0')
  const cells = []
  for (let i = 0; i < firstDow; i++) cells.push(null)
  for (let day = 1; day <= daysInMonth; day++) {
    cells.push({ day, k: `${y}-${pad(m)}-${pad(day)}` })
  }
  // 只补齐行尾，保证每一排都是整整 7 格，最右一列的日期号才对得上
  while (cells.length % CAL_COLS) cells.push(null)

  let okCount = 0
  let loggedCount = 0
  let evenCount = 0
  let overCount = 0
  for (let i = 0; i < cells.length; i++) {
    const c = cells[i]
    const el = document.createElement(c && c.k <= todayK ? 'button' : 'div')
    el.className = 'cal-cell'
    if (!c) { el.classList.add('blank'); wrap.appendChild(el); continue }

    const { day, k } = c
    const sub = document.createElement('div')
    sub.className = 'cal-sub'
    if (k > todayK) el.classList.add('future')

    const ring = document.createElement('div')
    ring.className = 'cal-day'
    ring.textContent = day
    const dk = k.slice(5).replace('-', '/')
    const eaten = recordedIntake(k)
    const isToday = k === todayK
    if (eaten != null) {
      const { deficit, remaining } = dailyBalance(k, eaten)
      if (deficit == null) {
        ring.classList.add('logged', 'unknown')
        el.title = dk + ' · 摄入 ' + fmt(eaten) + ' kcal · 当日目标未知'
        sub.textContent = '—'
      } else {
        const kind = deficit < 0 ? 'over' : deficit > 0 ? 'ok' : 'even'
        const label = deficit < 0 ? '盈余' : deficit > 0 ? '缺口' : '持平'
        ring.classList.add('logged', kind)
        if (deficit < 0) overCount++
        else if (deficit > 0) okCount++
        else evenCount++
        el.title = dk + ' · 摄入 ' + fmt(eaten) + ' · ' + (remaining >= 0 ? '剩余预算 ' : '超出预算 ') + fmt(Math.abs(remaining)) + ' · 估算' + label + ' ' + fmt(Math.abs(deficit)) + ' kcal'
        sub.textContent = fmt(Math.abs(deficit))
        sub.classList.add(kind)
      }
      loggedCount++
    } else if (isToday) {
      ring.classList.add('today-empty')
      el.title = `${dk} · 今天还没记`
    } else {
      el.title = k > todayK ? `${dk} · 还没到` : `${dk} · 没记录`
    }
    if (k <= todayK) {
      el.type = 'button'
      el.setAttribute('aria-label', el.title + '，查看记录')
      el.onclick = () => {
        viewDate = k
        $('weightDate').value = k
        activateView('today')
        renderToday()
        document.querySelector('main').scrollTop = 0
      }
    }
    if (isToday) ring.classList.add('today')
    el.append(ring, sub)
    wrap.appendChild(el)
  }

  const bits = [`记了 ${loggedCount} 天`]
  if (okCount) bits.push(`缺口 ${okCount} 天`)
  const unknownCount = loggedCount - okCount - evenCount - overCount
  if (unknownCount) bits.push(`目标未知 ${unknownCount} 天`)
  if (evenCount) bits.push(`持平 ${evenCount} 天`)
  if (overCount) bits.push(`盈余 ${overCount} 天`)
  $('calMonthStat').textContent = `${isCurrent ? '本月' : '当月'} ${bits.join(' · ')}`
}
/* 本期小结：把上面的数字翻译成人话 */
function renderReport(dayStatus, days, avg, logged) {
  const period = statsPeriod === 'week' ? '近 7 天' : statsPeriod === 'month' ? '近 30 天' : '今年'
  const span = days.length
  $('reportTitle').textContent = `${period}（${days[0].slice(5).replace('-', '/')} – ${days[days.length - 1].slice(5).replace('-', '/')}）`

  const out = []
  const n = (v) => `<b>${fmt(v)}</b>`

  if (!logged) {
    $('reportBody').textContent = period + '暂无饮食记录。'
    return
  }
  const over = dayStatus.filter(s => s === 'over').length
  const low = dayStatus.filter(s => s === 'low').length
  const unknown = dayStatus.filter(s => s === 'unknown').length
  out.push(`已记录 ${n(logged)} / ${span} 天。` +
    (unknown ? `其中 ${n(unknown)} 天没有历史目标，不参与预算比较。` : '') +
    (logged > unknown ? `可比较的 ${n(logged - unknown)} 天中，${n(over)} 天超出预算浮动范围。` : ''))

  // 2. 与上周/上一期对比
  const prevDays = []
  for (let i = 1; i <= span; i++) {
    const d = new Date(parseDay(days[0]))
    d.setDate(d.getDate() - i)
    prevDays.push(dayKeyOf(d))
  }
  const prevIntakes = prevDays.map(recordedIntake).filter((v) => v != null)
  const prevAvg = prevIntakes.length ? prevIntakes.reduce((a, b) => a + b, 0) / prevIntakes.length : 0
  if (prevAvg > 0 && avg > 0) {
    const d = Math.round(avg - prevAvg)
    const cls = Math.abs(d) <= 80 ? 'good' : d > 0 ? 'warn' : 'good'
    out.push(`比前 ${span} 天${d >= 0 ? '多' : '少'} <span class="${cls}">${Math.abs(d)}</span> kcal/天。`)
  }

  if (low) out.push(`有 ${n(low)} 天摄入低于记录偏少阈值，可以检查是否漏记。`)
  if (logged < span) out.push('未记录的日期不计入日均摄入。')

  $('reportBody').innerHTML = out.map((t) => `<p>${t}</p>`).join('')
}

function weightSvg(points) {
  if (points.length < 2) {
    return '<div class="empty">至少记两次体重，才画得出趋势。</div>'
  }
  const W = 700, H = 230, pl = 44, pr = 16, pt = 18, pb = 30
  const t = points.map((p) => parseDay(p.date).getTime())
  const kg = points.map((p) => p.kg)
  const goal = state.profile.targetWeight

  let lo = Math.min(...kg)
  let hi = Math.max(...kg)
  if (goal) { lo = Math.min(lo, goal); hi = Math.max(hi, goal) }
  lo -= 0.6; hi += 0.6
  const minT = Math.min(...t), maxT = Math.max(...t)
  const spanT = maxT - minT || 1
  const spanY = hi - lo || 1

  const X = (v) => pl + ((v - minT) / spanT) * (W - pl - pr)
  const Y = (v) => pt + (1 - (v - lo) / spanY) * (H - pt - pb)

  let grid = ''
  for (let i = 0; i <= 3; i++) {
    const val = lo + (spanY * i) / 3
    const y = Y(val)
    grid += `<line class="grid-line" x1="${pl}" y1="${y}" x2="${W - pr}" y2="${y}"/>`
    grid += `<text class="axis" x="${pl - 8}" y="${y + 3}" text-anchor="end">${val.toFixed(1)}</text>`
  }

  const pts = points.map((p, i) => [X(t[i]), Y(p.kg)])
  const line = pts.map((p) => p.join(',')).join(' ')

  let avg = ''
  if (points.length >= 4) {
    const win = 3
    const smoothed = points.map((_, i) => {
      const slice = kg.slice(Math.max(0, i - win + 1), i + 1)
      return slice.reduce((a, b) => a + b, 0) / slice.length
    })
    avg = `<polyline class="series-avg" points="${smoothed.map((v, i) => [X(t[i]), Y(v)].join(',')).join(' ')}"/>`
  }

  let goalLine = ''
  if (goal) {
    const y = Y(goal)
    goalLine = `<line class="goal-line" x1="${pl}" y1="${y}" x2="${W - pr}" y2="${y}"/>
      <text class="axis" x="${W - pr}" y="${y - 5}" text-anchor="end">目标 ${goal} kg</text>`
  }

  const lastIdx = pts.length - 1
  const dots = pts
    .map((p, i) => `<circle class="dot${i === lastIdx ? ' dot-end' : ''}" cx="${p[0]}" cy="${p[1]}" r="${i === lastIdx ? 4 : 2.4}"/>`)
    .join('')
  // 每个点都标数值。点一多就自动缩小字号、拉开标数间隔，避免糊成一片：
  // 按「每个数大约要占多少像素」反推间隔，保证相邻标签不重叠。
  const slot = pts.length > 1 ? (W - pl - pr) / (pts.length - 1) : W
  const narrow = pts.length > 16
  const step = slot >= 26 ? 1 : Math.max(1, Math.ceil(26 / slot))
  const mark = (i) => {
    const [x, y] = pts[i]
    let dy = narrow ? (i % 2 === 0 ? -8 : 15) : -9
    if (i === 0) dy = -7
    if (i === lastIdx) dy = -7
    const anchor = i === 0 ? 'start' : i === lastIdx ? 'end' : 'middle'
    const dx = i === 0 ? 4 : i === lastIdx ? -4 : 0
    return `<text class="point-val${narrow ? ' small' : ''}" x="${x + dx}" y="${y + dy}" text-anchor="${anchor}">${fmtKg(points[i].kg)}</text>`
  }
  let vals = ''
  for (let i = 0; i < pts.length; i++) {
    // 首尾一定标，中间按间隔标，最后一个也补上，让右侧有个收尾
    if (i === 0 || i === lastIdx || i % step === 0) vals += mark(i)
  }
  // 横轴日期：首尾靠内对齐（否则贴边被裁），中间按间隔取，且保证最后一个也标上
  const bypass = (i) => i === 0 || i === lastIdx
  const anchorOf = (i) => (i === 0 ? 'start' : i === lastIdx ? 'end' : 'middle')
  const xOf = (i) => pts[i][0] + (i === 0 ? 1 : i === lastIdx ? -1 : 0)
  const dayText = (k, i) => (bypass(i) ? k : k.slice(5))
  // 依据实际横坐标留出首尾完整日期的空间，兼容不等间隔的称重日期。
  let previousX = xOf(0)
  const showDate = (i) => {
    if (bypass(i)) return true
    if (xOf(i) - previousX < 84 || xOf(lastIdx) - xOf(i) < 84) return false
    previousX = xOf(i)
    return true
  }
  const labels = pts
    .map((_, i) => (showDate(i)
      ? `<text class="axis" x="${xOf(i)}" y="${H - 8}" text-anchor="${anchorOf(i)}">${dayText(points[i].date, i)}</text>`
      : ''))
    .join('')

  return `<svg viewBox="0 0 ${W} ${H}">${grid}${goalLine}${avg}<polyline class="series" points="${line}"/>${dots}${vals}${labels}</svg>`
}

function calSvg(days, values) {
  const budgets = days.map((date, i) => dailyBalance(date, values[i]).budget)
  const W = 700, H = 190, pl = 44, pr = 16, pt = 16, pb = 26
  const top = Math.max(...budgets, ...values, 1) * 1.15
  const Y = (v) => pt + (1 - v / top) * (H - pt - pb)
  const slot = (W - pl - pr) / days.length
  const barW = slot * 0.52

  let bars = ''
  days.forEach((k, i) => {
    const v = values[i]
    if (v == null) return
    const x = pl + slot * i + (slot - barW) / 2
    const y = Y(v)
    const cls = budgetStatus(k, v, budgets[i])
    bars += `<rect class="bar-c ${cls}" x="${x}" y="${y}" width="${barW}" height="${H - pb - y}" rx="2"><title>${k} · 摄入 ${fmt(v)} kcal / 预算 ${budgets[i] == null ? '未知' : fmt(budgets[i]) + ' kcal'}</title></rect>`
  })

  // 柱子太密时不标数值，免得叠成一团
  let vals = ''
  const dense = days.length <= 16
  if (dense) {
    days.forEach((k, i) => {
      const v = values[i]
      if (v == null) return
      vals += `<text class="bar-val" x="${pl + slot * i + slot / 2}" y="${Y(v) - 5}" text-anchor="middle">${fmt(v)}</text>`
    })
  }

  // 横轴日期：首尾一定标并靠内对齐，中间等间隔；最后一个日期也补上，右边不再缺
  const lastI = days.length - 1
  const step = dense ? 1 : Math.max(1, Math.ceil(days.length / 8))
  const anchorOf = (i) => (i === 0 ? 'start' : i === lastI ? 'end' : 'middle')
  let labels = ''
  days.forEach((k, i) => {
    if (i !== 0 && i !== lastI && (i % step || (!dense && slot * Math.min(i, lastI - i) < 84))) return
    const text = dense || (i !== 0 && i !== lastI) ? k.slice(5) : k
    labels += `<text class="axis" x="${pl + slot * i + (i === 0 ? 0 : i === lastI ? slot : slot / 2)}" y="${H - 8}" text-anchor="${anchorOf(i)}">${text}</text>`
  })

  let grid = ''
  for (let i = 0; i <= 2; i++) {
    const val = (top * i) / 2
    const y = Y(val)
    grid += `<line class="grid-line" x1="${pl}" y1="${y}" x2="${W - pr}" y2="${y}"/>`
    grid += `<text class="axis" x="${pl - 8}" y="${y + 3}" text-anchor="end">${Math.round(val)}</text>`
  }

  // 未知目标留空，既不当成零，也不跨过未知日期连线。
  let line = ''
  budgets.forEach((budget, i) => {
    if (budget == null) return
    const cmd = budgets[i - 1] == null ? 'M' : 'L'
    line += `${cmd}${pl + slot * i},${Y(budget)}H${pl + slot * (i + 1)}`
  })
  const tline = line ? `<path class="target-line" fill="none" d="${line}"/>` : ''

  return `<svg viewBox="0 0 ${W} ${H}">${grid}${bars}${tline}${vals}${labels}</svg>`
}

/* ---------------- settings ---------------- */

function renderSettings() {
  const p = state.profile
  $('sSex').value = p.sex
  $('sAge').value = p.age
  $('sHeight').value = p.height
  $('sActivity').value = String(p.activity)

  $('bmrOut').textContent = `${fmt(bmr())} kcal`
  $('tdeeOut').textContent = `${fmt(tdee())} kcal`
  $('allowOut').textContent = `${fmt(allowanceBase())} kcal`
  $('tdeeNote').textContent = `${fmtKg(bodyWeight())} kg · ${p.sex === 'male' ? '男' : '女'} ${p.age} 岁`

  $('sTdee').value = tdee()
  $('sDeficit').value = p.deficit
  $('sCredit').value = p.exerciseCredit
  $('tdeeSub').textContent = p.tdeeOverride == null
    ? `按公式自动计算（${fmt(autoTdee())}）`
    : `已手动设定（公式值 ${fmt(autoTdee())}）`

  $('sProTarget').value = proTarget()
  $('sCarbTarget').value = p.carbTarget
  $('sCarbRange').value = p.carbRange
  $('sKcalFloat').value = calorieFuzz()
  $('calLow').value = calorieLow()
  $('sTargetWeight').value = p.targetWeight ?? ''

  renderCustomFoods()
  renderCustomExercises()
  renderFavList()
  renderFeed()
}

function renderCustomFoods() {
  const box = $('customList')
  $('customCount').textContent = `${state.customFoods.length} 个`
  if (!state.customFoods.length) {
    box.innerHTML = '<div class="empty" style="padding:10px 0 14px">还没有自己加的食物。点「+ 新增」加一个，记饮食时就能直接搜到。</div>'
    return
  }
  box.innerHTML = ''
  for (const f of [...state.customFoods].sort((a, b) => (b.uses || 0) - (a.uses || 0))) {
    const row = document.createElement('div')
    row.className = 'food-row editable'
    row.title = '点击编辑'
    row.innerHTML = `<span class="fn">${f.photo ? '<img class="shot">' : ''}${escapeHtml(f.n)}</span>
      <span class="fm">${f.k} kcal · 碳 ${f.c || 0} · 脂 ${f.f || 0} · 蛋 ${f.p ?? 0}</span>
      <button class="del" title="删除">×</button>`
    if (f.photo) {
      const im = row.querySelector('img.shot')
      attachShotIcon(im, f.photo)
      im.onclick = (e) => { e.stopPropagation(); openLightbox(f.photo) }
    }
    row.querySelector('.del').onclick = (e) => {
      e.stopPropagation()
      removed(e,'customFoods',f.id)
      dropPhoto(f.photo)
      state.customFoods = state.customFoods.filter((x) => x !== f)
      save()
      renderCustomFoods()
    }
    row.onclick = () => openCustomFood(f)
    box.appendChild(row)
  }
}

function openCustomFood(item) {
  editingCustomFood = item || null
  $('cfTitle').textContent = item ? '编辑食物' : '新增食物'
  $('cfName').value = item ? item.n : ''
  $('cfK').value = item ? item.k : ''
  $('cfC').value = item ? item.c || 0 : ''
  $('cfF').value = item ? item.f || 0 : ''
  $('cfP').value = item ? item.p || 0 : ''
  $('cfGrams').value = item && item.g ? item.g : ''
  if (item) {
    $('cfK').dataset.origin = String(item.k || 0)
    $('cfC').dataset.origin = String(item.c || 0)
    $('cfF').dataset.origin = String(item.f || 0)
    $('cfP').dataset.origin = String(item.p || 0)
  } else {
    for (const id of ['cfK', 'cfC', 'cfF', 'cfP']) delete $(id).dataset.origin
  }
  $('cfDelete').style.display = item ? '' : 'none'
  resetPhotos('cf', item && item.photo ? [item.photo] : [])
  if (item && item.photo) { draftPhotos = [item.photo]; renderThumbs() }
  updateCfHint()
  $('cfModal').classList.add('on')
  focusWhenOpen('cfName',60)
}

// 三大营养素留空时按热量反推：蛋白质吃够目标的比例、碳水目标占比、剩下给脂肪
function fillMacros(kcal) {
  const p = state.profile
  const proCap = Math.max(1, p.proTarget || 100)
  const idealProtein = Math.min(kcal * 0.3, 0.9 * proCap) / 4
  const idealCarb = Math.min(kcal * 0.45, p.carbTarget || 150) / 4
  const idealFat = Math.max(0, (kcal - idealProtein * 4 - idealCarb * 4) / 9)
  const total = idealProtein * 4 + idealCarb * 4 + idealFat * 9 || 1
  const f = kcal / total
  const r1 = (x) => Math.round(x * 10) / 10
  return { c: r1(idealCarb * f), f: r1(idealFat * f), p: r1(idealProtein * f) }
}

function numericField(id, blank = NaN) {
  const field = $(id)
  if (field.validity?.badInput) return NaN
  const value = field.value.trim()
  return value === '' ? blank : Number(value)
}

function validAmount(value) {
  return Number.isFinite(value) && value >= 0 && value <= Number.MAX_SAFE_INTEGER
}

function cfRaw(id) {
  const v = $(id).value.trim()
  if (v === '') return null
  const n = Number(v)
  return Number.isFinite(n) && n >= 0 ? n : null
}

/** 编辑时留空的营养素输入框回退到原值，避免把已存的数字清成 0 */
function cfOrigin(id, fallback) {
  const v = Number($(id).dataset.origin)
  return Number.isFinite(v) ? v : fallback
}

function cfMacros() {
  const kRaw = cfRaw('cfK')
  const kcal = kRaw === null ? 0 : Math.round(kRaw)
  const orig = editingCustomFood || null
  let c = cfRaw('cfC'), f = cfRaw('cfF'), p = cfRaw('cfP')
  if (c === null && orig) c = cfOrigin('cfC', orig.c)
  if (f === null && orig) f = cfOrigin('cfF', orig.f)
  if (p === null && orig) p = cfOrigin('cfP', orig.p)
  // A name, photo or gram edit must not normalize an existing recipe.
  if (orig && kRaw === orig.k && c === (orig.c ?? 0) && f === (orig.f ?? 0) && p === (orig.p ?? 0))
    return { kcal: kRaw, c, f, p, auto: false, unchanged: true }
  const sum = 4 * (c || 0) + 9 * (f || 0) + 4 * (p || 0)
  const auto = c === null && f === null && p === null
  if (auto) {
    const g = fillMacros(kcal)
    c = g.c; f = g.f; p = g.p
  } else if (sum > 0 && kcal > 0 && Math.abs(sum - kcal) > Math.max(40, 0.2 * kcal)) {
    const f2 = kcal / sum
    c = Math.round((c || 0) * f2 * 10) / 10
    f = Math.round((f || 0) * f2 * 10) / 10
    p = Math.round((p || 0) * f2 * 10) / 10
  }
  return { kcal, c: c || 0, f: f || 0, p: p || 0, auto }
}

function updateCfHint() {
  const hint = $('cfHint')
  if (!hint) return
  const m = cfMacros()
  if (!m.kcal) {
    hint.textContent = '碳水/脂肪/蛋白可以只填其中几项，留空的会按热量自动补'
    return
  }
  const sum = 4 * m.c + 9 * m.f + 4 * m.p
  hint.innerHTML = `按这个数字：碳水 <b>${m.c}</b> g · 脂肪 <b>${m.f}</b> g · 蛋白 <b>${m.p}</b> g` +
    `（合计 ${Math.round(sum)} kcal${m.auto ? '，自动分配' : ''}）`
}

function saveCustomFood() {
  if (editingCustomFood && !state.customFoods.includes(editingCustomFood)) return toast('原模板已变化，请重新打开')
  const n = $('cfName').value.trim()
  const k = Number($('cfK').value)
  if (!n) return toast('先填名称')
  if (!Number.isFinite(k) || k < 0 || $('cfK').value === '') return toast('热量要填数字')
  if (!validAmount(k) || !['cfC', 'cfF', 'cfP'].every(id => validAmount(numericField(id, 0))))
    return toast('热量和营养素请填写非负数字')
  const m = cfMacros()
  if (![m.c, m.f, m.p].every(validAmount)) return toast('请检查营养素数值')
  const prev = editingCustomFood || null
  const grams = numericField('cfGrams', prev?.g || 100)
  if (!validAmount(grams) || grams <= 0) return toast('每份克重应大于 0')
  if(prev && state.customFoods.some(x=>x!==prev && x.n===n))return toast('已有同名自建食物，请换个名称。')
  if(favoriteBindings().some(x=>x.key===n && x.id!==prev?.id))return toast('这个名称已关联其他常吃食物，请换个名称。')
  bindFavoriteKeys()
  const data = prev ? { ...prev, n } : { id: uid(), n, uses: 0 }
  if (!m.unchanged) Object.assign(data, { k: m.kcal, c: m.c, f: m.f, p: m.p })
  if (!prev || ($('cfGrams').value.trim() && grams !== prev.g)) data.g = Math.max(1, Math.round(grams))
  if (!prev || draftPhotos[0] || prev.photo) data.photo = draftPhotos[0] || ''
  if (editingCustomFood) {
    const i = state.customFoods.indexOf(editingCustomFood)
    if (i >= 0) state.customFoods[i] = data
  } else {
    const dup = state.customFoods.find((x) => x.n === n)
    if (dup) state.customFoods[state.customFoods.indexOf(dup)] = { ...data, id: dup.id, uses: dup.uses || 0 }
    else state.customFoods.push(data)
  }
  cleanupRemovedOriginals()
  save()
  resetPhotos('cf')
  $('cfModal').classList.remove('on')
  renderCustomFoods()
  renderFavList();renderFavs()
  editingCustomFood = null
}

function deleteCustomFood(event) {
  if (editingCustomFood && !state.customFoods.includes(editingCustomFood)) return toast('原模板已变化，请重新打开')
  if (!editingCustomFood) return
  removed(event,'customFoods',editingCustomFood.id)
  const n = editingCustomFood.n
  state.customFoods = state.customFoods.filter((x) => x !== editingCustomFood)
  dropPhoto(editingCustomFood.photo)
  save()
  $('cfModal').classList.remove('on')
  renderCustomFoods()
  editingCustomFood = null
}

function renderCustomExercises() {
  const box = $('customExList')
  $('customExCount').textContent = `${state.customExercises.length} 个`
  if (!state.customExercises.length) {
    box.innerHTML = '<div class="empty" style="padding:10px 0 14px">还没有自己加的运动。点「+ 新增」加一个，记运动时就能直接点。</div>'
    return
  }
  box.innerHTML = ''
  for (const e of state.customExercises) {
    const row = document.createElement('div')
    row.className = 'food-row editable'
    row.title = '点击编辑'
    row.innerHTML = `<span class="fn">${escapeHtml(e.n)}</span>
      <span class="fm">${isUnitEx(e) ? `${fmt(e.kcalPer)} kcal / ${e.per} ${e.unit}` : `${e.kcalPerHour} kcal / 小时`}</span>
      <button class="del" title="删除">×</button>`
    row.querySelector('.del').onclick = (ev) => {
      ev.stopPropagation()
      removed(ev,'customExercises',e.id)
      state.customExercises = state.customExercises.filter((x) => x !== e)
      save()
      renderCustomExercises()
    }
    row.onclick = () => openCustomEx(e)
    box.appendChild(row)
  }
}

function setCeMode(mode) {
  $('ceMode').querySelectorAll('button').forEach((b) => b.classList.toggle('on', b.dataset.mode === mode))
  $('ceTimeBox').style.display = mode === 'time' ? '' : 'none'
  $('ceUnitBox').style.display = mode === 'unit' ? '' : 'none'
}

function openCustomEx(item) {
  editingCustomEx = item || null
  $('ceTitle').textContent = item ? '编辑运动' : '新增运动'
  $('ceName').value = item ? item.n : ''
  const unitMode = isUnitEx(item)
  $('ceKcalH').value = item && !unitMode ? item.kcalPerHour || '' : ''
  $('cePer').value = unitMode ? item.per : 10
  $('ceUnit').value = unitMode ? item.unit : '次'
  $('ceKcalPer').value = unitMode ? item.kcalPer : ''
  setCeMode(unitMode ? 'unit' : 'time')
  $('ceDelete').style.display = item ? '' : 'none'
  $('ceModal').classList.add('on')
  focusWhenOpen('ceName',60)
}

function saveCustomExDef() {
  if (editingCustomEx && !state.customExercises.includes(editingCustomEx)) return toast('原模板已变化，请重新打开')
  const n = $('ceName').value.trim()
  if (!n) return toast('先填运动名称')
  const unitMode = $('ceMode').querySelector('button.on').dataset.mode === 'unit'
  const prev = editingCustomEx || null
  const keepId = (extra) => {
    const data = prev ? { ...prev, n } : { id: uid(), n }
    if (unitMode) delete data.kcalPerHour
    else { delete data.per; delete data.kcalPer; delete data.unit }
    return Object.assign(data, extra)
  }
  let data
  if (unitMode) {
    const per = numericField('cePer')
    if (!validAmount(per) || per <= 0) return toast('每份数量应大于 0')
    const kcalPerRaw = $('ceKcalPer').value.trim()
    const unit = ($('ceUnit').value || '').trim() || '次'
    // 编辑时把「消耗」清空 = 不改原来那次换算，保留旧值而不是报错
    const kcalPer = kcalPerRaw === '' && prev && isUnitEx(prev) ? prev.kcalPer : Number(kcalPerRaw)
    if ($('ceKcalPer').validity?.badInput || !validAmount(kcalPer) || kcalPer <= 0) return toast('填一下每多少个单位消耗多少大卡')
    data = keepId({ per, kcalPer, unit })
  } else {
    const perHourRaw = $('ceKcalH').value.trim()
    const keptHour = prev && !isUnitEx(prev) ? prev.kcalPerHour : NaN
    const perHour = perHourRaw === '' ? keptHour : Number(perHourRaw)
    if ($('ceKcalH').validity?.badInput || !validAmount(perHour) || Math.round(perHour) <= 0) return toast('请填写每小时消耗，四舍五入后应大于 0')
    data = keepId({ kcalPerHour: perHour === keptHour ? keptHour : Math.round(perHour) })
  }
  if (editingCustomEx) {
    const i = state.customExercises.indexOf(editingCustomEx)
    if (i >= 0) state.customExercises[i] = data
  } else {
    const dup = state.customExercises.find((x) => x.n === n)
    if (dup) state.customExercises[state.customExercises.indexOf(dup)] = { ...data, id: dup.id }
    else state.customExercises.push(data)
  }
  save()
  $('ceModal').classList.remove('on')
  renderCustomExercises()
  editingCustomEx = null
}

function deleteCustomEx(event) {
  if (editingCustomEx && !state.customExercises.includes(editingCustomEx)) return toast('原模板已变化，请重新打开')
  if (!editingCustomEx) return
  removed(event,'customExercises',editingCustomEx.id)
  const n = editingCustomEx.n
  state.customExercises = state.customExercises.filter((x) => x !== editingCustomEx)
  save()
  $('ceModal').classList.remove('on')
  renderCustomExercises()
  editingCustomEx = null
}

/* ---------------- food modal ---------------- */

function allFoods() {
  const custom = state.customFoods.map((f) => ({ ...f, custom: true }))
  // 同名时保留个人配方，删除自建项后才重新显示库内版本。
  const names = new Set(custom.map(f => f.n))
  const builtin = foods.filter(f => !names.has(f.n)).map(f => ({ ...f, custom: false }))
  return [...custom, ...builtin]
}


// 餐次选择：按钮组，对外仍暴露 .value，方便和其它下拉一样读写
function mealValue(el) {
  const on = el.querySelector('button.on')
  return on ? on.dataset.meal : (el.dataset.value || 'breakfast')
}
function setMeal(el, v) {
  el.dataset.value = v || 'breakfast'
  el.querySelectorAll('button').forEach((b) => b.classList.toggle('on', b.dataset.meal === el.dataset.value))
}
function initMealPick() {
  for (const id of ['dMeal', 'mMeal']) {
    const el = $(id)
    if (!el) continue
    el.querySelectorAll('button').forEach((b) => {
      b.onclick = () => setMeal(el, b.dataset.meal)
    })
    setMeal(el, mealValue(el))
  }
}

/* ---------------- 输入草稿：误关弹窗后原样恢复 ---------------- */
let DRAFT_KEY = 'lean.foodDraft.v1'
const DRAFT_FIELDS = ['mName', 'mKcal', 'mCarbs', 'mFat', 'mProtein']

/** 把搜索词和手填表单当前内容存成草稿（只存内存，不写数据文件） */
function saveDraft() {
  if (editingMeal != null) return // 编辑已有记录时不存草稿，避免下次新建时串味
  const d = {
    q: $('foodSearch').value || '',
    tab: (document.querySelector('#modal .tabs button.on') || {}).dataset ? document.querySelector('#modal .tabs button.on').dataset.tab : 'search',
    m: {}
  }
  for (const id of DRAFT_FIELDS) d.m[id] = $(id).value
  try { localStorage.setItem(DRAFT_KEY, JSON.stringify(d)) } catch {}
}

function loadDraft() {
  try {
    const raw = localStorage.getItem(DRAFT_KEY)
    return raw ? JSON.parse(raw) : null
  } catch { return null }
}

// 调试用：截图模式把测试图自动放进草稿，验证存图链路
;(function () {
  window.__autoDraftFromTest = async function () {
    if (!window.__testImg) return 'no-test-img'
    try {
      const res = await window.lean.addImage(window.__testImg)
      if (res && res.ok) { draftPhotos = [res.file]; renderThumbs() }
      return JSON.stringify(res)
    } catch (e) { return 'err:' + (e && e.message) }
  }
})()

function clearDraft() {
  try { localStorage.removeItem(DRAFT_KEY) } catch {}
}

/** 把草稿写回界面；没有草稿就保持默认空状态 */
function restoreDraft() {
  const d = loadDraft()
  if (!d) return
  if (d.q) {
    $('foodSearch').value = d.q
  }
  if (d.m) {
    for (const id of DRAFT_FIELDS) {
      if (typeof d.m[id] === 'string') $(id).value = d.m[id]
    }
  }
}

function openModal() {
  selectedFood = null
  editingMeal = null
  $('saveManual').textContent = '记下来'
  $('modal').classList.add('on')
  $('paneSearch').style.display = ''
  $('paneManual').style.display = 'none'
  $('paneDetail').style.display = 'none'
  setMeal($('dMeal'), defaultMeal())
  setMeal($('mMeal'), defaultMeal())
  $('foodSearch').value = ''
  $('mName').value = ''
  $('mKcal').value = ''
  $('mCarbs').value = ''
  $('mFat').value = ''
  $('mProtein').value = ''
  for (const id of ['mKcal', 'mCarbs', 'mFat', 'mProtein']) delete $(id).dataset.origin
  resetPhotos('m')
  document.querySelectorAll('#modal .tabs button').forEach((b) => b.classList.toggle('on', b.dataset.tab === 'search'))
  // 恢复上次没提交的输入
  restoreDraft()
  renderResults($('foodSearch').value || '')
  focusWhenOpen('foodSearch',50)
}

function openEdit(m) {
  openModal()
  editingMeal = m
  document.querySelectorAll('#modal .tabs button').forEach((b) => b.classList.toggle('on', b.dataset.tab === 'manual'))
  $('paneSearch').style.display = 'none'
  $('paneManual').style.display = ''
  resetPhotos('m', m.photo ? [m.photo] : [])
  if (m.photo) { draftPhotos = [m.photo]; renderThumbs() }
  $('mName').value = m.name
  $('mKcal').value = Math.round(m.kcal)
  $('mCarbs').value = m.carbs ? round1(m.carbs) : ''
  $('mFat').value = m.fat ? round1(m.fat) : ''
  $('mProtein').value = m.protein ? round1(m.protein) : ''
  setMeal($('mMeal'), m.meal)
  // 记住原始数值：留空的输入框不覆盖已有数据，按份记录的份数也按热量比例换算
  $('mKcal').dataset.origin = String(m.kcal || 0)
  $('mCarbs').dataset.origin = String(m.carbs || 0)
  $('mFat').dataset.origin = String(m.fat || 0)
  $('mProtein').dataset.origin = String(m.protein || 0)
  for (const id of ['mKcal','mCarbs','mFat','mProtein']) $(id).dataset.shown = $(id).value
  $('saveManual').textContent = '保存修改'
  focusWhenOpen('mKcal',80)
}

/**
 * 点遮罩关闭弹窗：必须「按下」和「抬起」都落在遮罩上才关。
 * 防止在输入框里按下、拖到外面松开（比如选文字）时误关。
 */
function initPhotoUI() {
  const pick = $('photoPick')
  $('mPhoto').onclick = () => { draftPhotoTarget = 'm'; pick.value = ''; pick.click() }
  $('ePhoto').onclick = () => { draftPhotoTarget = 'e'; pick.value = ''; pick.click() }
  $('cfPhoto').onclick = () => { draftPhotoTarget = 'cf'; pick.value = ''; pick.click() }
  pick.onchange = async () => {
    await attachPhotos(pick.files)
    pick.value = ''
  }
  $('lightbox').onclick = closeLightbox
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && $('lightbox').style.display === 'flex') closeLightbox()
  })
}

function dismissOnBackdrop(el, onClose) {
  let downOnSelf = false
  el.addEventListener('mousedown', (e) => { downOnSelf = e.target === el })
  el.addEventListener('mouseup', (e) => {
    const upOnSelf = e.target === el
    if (downOnSelf && upOnSelf) onClose()
    downOnSelf = false
  })
}

function closeModal() {
  // 正在选某个食物（详情页）时关掉，算「选了没记」，不存草稿：
  // 下次打开就是从零开始，而不是半截搜索词还挂在那。
  // 只有「填了一半没选东西就关掉」才恢复草稿。
  const inDetail = selectedFood && $('paneDetail').style.display !== 'none'
  if (editingMeal == null) {
    if (inDetail) clearDraft()
    else saveDraft()
  }
  editingMeal = null
  selectedFood = null
  $('modal').classList.remove('on')
}

/** 最近吃过的食物名字 → 最近一次吃的时间。记录越久越有用，避免每次都重新搜 */
function recentFoodMap() {
  const map = new Map()
  for (const m of state.meals) {
    // Old hand-entered meals have a ledger date but no creation time.
    const t = Number.isFinite(m.ts) && m.ts > 0 ? m.ts : Date.parse(m.date + 'T00:00:00+08:00') || 0
    const key = foodName(m.name)
    const old = map.get(key)
    if (old === undefined || t > old) map.set(key, t)
  }
  return map
}

/**
 * 搜索框下面那条「最近记录」：不管是不是手填的，只要记录过就列出来。
 * 按最近一次吃的时间倒序，最多 8 条，点一下直接进详情。
 */
function renderRecentStrip() {
  const box = $('recentStrip')
  if (!box) return
  const byName = new Map()
  for (const f of allFoods()) byName.set(f.n, f)
  const recent = recentFoodMap()
  const rows = [...recent.entries()]
    .sort((a, b) => b[1] - a[1])
    .map(([name, t]) => ({ f: byName.get(name), name, t }))
    .filter((r) => r.f)
    .slice(0, 8)
  box.innerHTML = ''
  if (!rows.length) {
    box.style.display = 'none'
    return
  }
  const label = document.createElement('div')
  label.className = 'recent-strip-label'
  label.textContent = '最近记录'
  box.appendChild(label)
  const wrap = document.createElement('div')
  wrap.className = 'recent-strip-items'
  for (const r of rows) {
    const chip = document.createElement('button')
    chip.type = 'button'
    chip.className = 'recent-chip'
    chip.textContent = r.name
    chip.title = `上次记录：${fmtDate(r.t)}`
    chip.onclick = () => selectFood(r.f)
    wrap.appendChild(chip)
  }
  box.appendChild(wrap)
  box.style.display = ''
}

function foodKey(text) {
  return text.toLowerCase().replace(/kcoffee|肯悦咖啡/g,'肯悦').replace(/kfc|肯记|肯爷爷/g,'肯德基')
    .replace(/mcdonalds?|mcd|m记|麦记|麦当当/g,'麦当劳').replace(/[\s（）()·®]/g,'')
}
function renderResults(q, limit = 50) {
  const box = $('foodResults')
  const term = foodKey(q)
  const pool = allFoods()
  const recent = recentFoodMap()
  const hit = (f) => recent.get(f.n)
  renderRecentStrip()
  let list
  if (term) {
    const tokens = q.trim().split(/\s+/).map(foodKey).filter(Boolean)
    const ranks = new Map()
    list = pool.filter(f => {
      const name = foodKey(f.n)
      const bare = f.brand && name.startsWith(f.brand) ? name.slice(f.brand.length) : name
      const words = [name, bare, ...(f.alias || []).map(foodKey)]
      if (f.brand) {
        words.push(foodKey(f.brand), foodKey(f.cat || ''))
        if (f.cat === '肯悦咖啡') words.push('肯悦', 'kcoffee', '咖啡')
        if (/帕尼尼|烧饼|麦满分|粥|油条|贝果/.test(name)) words.push('早餐')
        if (name.includes('奶铁')) words.push(bare.replace('奶铁','拿铁'))
        if (name.includes('kpro')) words.push('肯律')
        if (name.includes('鸡翅') || name.includes('烤翅')) words.push('鸡翅')
      }
      const brand = foodKey(f.brand || '')
      const matches = t => words.some(w => w.includes(t)) ||
        [brand, f.cat === '肯悦咖啡' ? '肯悦' : ''].some(p => p && t.startsWith(p) && words.some(w => w.includes(t.slice(p.length))))
      if (!matches(term) && !tokens.every(matches)) return false
      ranks.set(f, name === term ? 0 : bare === term || name.startsWith(term) ? 1 : bare.startsWith(term) ? 2 : name.includes(term) ? 3 : 4)
      return true
    })
    const rank = f => ranks.get(f)
    // 名字匹配程度优先，同档里最近吃过的排前面
    list.sort((a, b) => rank(a) - rank(b) || (hit(b) || 0) - (hit(a) || 0) || a.n.length - b.n.length || a.n.localeCompare(b.n))
  } else {
    // 空搜索时：自定义 + 常吃的排前面，其余按原有顺序补足
    const eaten = pool.filter((f) => hit(f)).sort((a, b) => hit(b) - hit(a))
    const rest = pool.filter((f) => !hit(f) && !f.custom)
    list = [...eaten, ...pool.filter((f) => f.custom && !hit(f)), ...rest].slice(0, 14 + eaten.length)
    list = [...new Set(list)]
  }
  const total = term ? list.length : 0
  list = list.slice(0, limit)

  box.innerHTML = ''
  if (!list.length) {
    box.innerHTML = '<div class="empty">没找到。切到「手填」填一次，下次就能直接搜到。</div>'
    return
  }
  for (const f of list) {
    const row = document.createElement('div')
    row.className = 'result'
    const per = f.custom
      ? (f.g > 0 ? `· 1份≈${f.g}g` : '/ 份')
      : f.per
        ? (f.g > 0 ? `· 1${f.u || '份'}≈${f.g}g` : `· 1${f.u || '份'}`)
        : (f.u && f.u !== 'g' && f.g ? `· 1${f.u}≈${f.g}g` : '/ 100g')
    const tags = `${f.level ? `<span class="badge eatenb">${escapeHtml(f.level)}</span>` : ""}${f.custom ? '<span class="badge mineb">我的</span>' : ''}${isFav(f.n) ? '<span class="badge favb">常吃</span>' : ''}${!f.custom && hit(f) ? '<span class="badge eatenb">吃过</span>' : ''}`
    row.innerHTML = `<span>${escapeHtml(f.n)}${tags}</span>
      <span class="r-k">${f.k} kcal · 碳 ${f.c || 0} · 脂 ${f.f || 0} · 蛋 ${f.p ?? 0} ${per}</span>`
    row.onclick = () => selectFood(f)
    box.appendChild(row)
  }
  if (total > list.length) {
    const more = document.createElement('button')
    more.type = 'button'
    more.className = 'ghost-btn'
    more.style.padding = '10px 0 2px'
    more.textContent = '查看更多（剩余 ' + (total - list.length) + ' 条）'
    more.onclick = () => {
      const top = box.scrollTop
      renderResults(q, limit + 50)
      box.scrollTop = top
    }
    box.appendChild(more)
  }
}

function selectFood(f) {
  selectedFood = f
  $('paneSearch').style.display = 'none'
  $('paneDetail').style.display = ''
  $('dName').textContent = f.n
  $('favToggle').textContent = isFav(f.n) ? '★' : '☆'
  $('favToggle').title = isFav(f.n) ? '取消常吃' : '加入常吃'

  if (f.custom) {
    const gramNote = f.g > 0 ? `（1 份 ≈ ${f.g} g）` : ''
    $('dPer').textContent = `我的食物 · 每份${gramNote}：${f.k} kcal，碳水 ${f.c || 0} g，脂肪 ${f.f || 0} g，蛋白质 ${f.p ?? 0} g`
    $('dUnit').textContent = '份'
    $('dGrams').step = '0.01'
    $('dGrams').value = 1
  } else if (f.per) {
    const gramNote = f.g > 0 ? `（约 ${f.g} g）` : ''
    $('dPer').innerHTML = `每 1${f.u || '份'}${gramNote}：${f.k} kcal，碳水 ${f.c || 0} g，脂肪 ${f.f || 0} g，蛋白质 ${f.p ?? 0} g`
      + (f.src ? `<i class="srcline">${escapeHtml(f.src)}</i>` : '')
    $('dUnit').textContent = f.u || '份'
    $('dGrams').step = '0.01'
    $('dGrams').value = 1
  } else {
    $('dPer').innerHTML = `每 100g：${f.k} kcal，碳水 ${f.c || 0} g，脂肪 ${f.f || 0} g，蛋白质 ${f.p ?? 0} g`
      + (f.src ? `<i class="srcline">${escapeHtml(f.src)}</i>` : '')
    $('dUnit').textContent = 'g'
    $('dGrams').step = '1'
    $('dGrams').value = f.g || 100
  }

  const quick = $('dQuick')
  quick.innerHTML = ''
  const portion = f.g || 100
  const options = f.custom ? [0.5, 1, 2] : f.per ? [1, 2, 3] : [...new Set([100, portion, portion * 2])]
  for (const g of options) {
    const b = document.createElement('button')
    b.textContent = f.custom ? `${g}份` : f.per ? `${g}${f.u || '份'}` : f.u && f.u !== 'g' && g === portion ? `1${f.u} ${g}g` : `${g}g`
    b.onclick = () => { $('dGrams').value = g; updateDetailCalc() }
    quick.appendChild(b)
  }
  updateDetailCalc()
}

function foodEntryQuantity(food) {
  const value = $('dGrams').valueAsNumber
  if (!Number.isFinite(value) || value <= 0) return null
  return food.custom || food.per ? Math.max(0.01, round2(value)) : Math.max(1, Math.round(value))
}

function updateDetailCalc() {
  if (!selectedFood) return
  const q = foodEntryQuantity(selectedFood)
  const hint = $('foodQtyHint')
  $('confirmAdd').disabled = q === null
  $('dGrams').setAttribute('aria-invalid', String(q === null))
  hint.hidden = q !== null && q === $('dGrams').valueAsNumber
  hint.textContent = q === null ? '请输入大于 0 的份量' : hint.hidden ? '' : '按 ' + q + ' ' + $('dUnit').textContent + ' 计算'
  const ratio = foodRatio(selectedFood, q ?? 0)
  $('dKcal').textContent = fmt(selectedFood.k * ratio)
  $('dCarbs').textContent = `${round1((selectedFood.c || 0) * ratio)} g`
  $('dFat').textContent = `${round1((selectedFood.f || 0) * ratio)} g`
  $('dProtein').textContent = `${round1((selectedFood.p ?? 0) * ratio)} g`
}

function foodRatio(f, qty) {
  return (f.custom || f.per) ? qty : qty / 100
}

/**
 * 一条记录实际吃了多少克。
 * 按份 / 自建食物记的是「份数 × 每份克重」，没填克重就不写（不拿 0 或 undefined 冒充）。
 */
function gramsOf(f, qty) {
  if (f.custom || f.per) return f.g > 0 ? round1(qty * f.g) : 0
  return qty
}

function addFoodEntry(f, qty, meal) {
  const ratio = foodRatio(f, qty)
  const entryMeal = meal || mealValue($('dMeal'))
  const perUnit = f.custom || f.per
  const newServings = perUnit ? qty : 0
  const newGrams = gramsOf(f, qty)
  const nutrients = {
    kcal: f.k * ratio, carbs: (f.c ?? 0) * ratio, fat: (f.f ?? 0) * ratio, protein: (f.p ?? 0) * ratio
  }
  if (qty <= 0 || ![qty, newGrams, ...Object.values(nutrients)].every(validAmount)) {
    toast('请检查食物的份量和营养素，未记入账本')
    return false
  }

  // 同一天、同一餐、同名、同计量方式 → 合并成一条，份数/克数累加。
  // 不同计量方式（一份 vs 100g）不合并，避免 ×2份 和 200g 混在一起算错。
  const same = state.meals.find(
    (m) =>
      m.date === viewDate &&
      m.meal === entryMeal &&
      m.name === f.n &&
      (newServings > 0 ? m.servings > 0 : !(m.servings > 0) && m.grams > 0)
  )
  if (same) {
    const totals = {}
    for (const [key, value] of Object.entries(nutrients)) {
      totals[key] = (same[key] ?? 0) + value
    }
    if (same.servings > 0) totals.servings = round2(same.servings + newServings)
    if (same.grams > 0 && newGrams > 0) totals.grams = same.grams + newGrams
    if (!Object.values(totals).every(validAmount)) {
      toast('合并后的份量或营养素无效，请核对原记录')
      return false
    }
    Object.assign(same, totals, { ts: Date.now() })
    save()
    return true
  }

  state.meals.push({
    id: uid(),
    date: viewDate,
    ts: Date.now(),
    meal: entryMeal,
    name: f.n,
    grams: newGrams,
    servings: newServings,
    unit: f.custom ? '份' : f.per ? f.u || '份' : '',
    ...nutrients
  })
  save()
  return true
}

/**
 * 应用内的小输入弹窗。
 * Electron 不支持 window.prompt，用它改份数在打包版里点了没反应。
 */
let promptOnOk = null

function openPrompt(opts) {
  promptOnOk = opts.onOk || null
  $('promptTitle').textContent = opts.title || ''
  $('promptMsg').textContent = opts.message || ''
  $('promptInput').value = opts.value == null ? '' : String(opts.value)
  $('promptInput').step = opts.step || '0.1'
  $('promptModal').classList.add('on')
  focusWhenOpen('promptInput',40,true)
}

function closePrompt() {
  $('promptModal').classList.remove('on')
  promptOnOk = null
}

function submitPrompt() {
  const fn = promptOnOk
  if (!fn) return closePrompt()
  // 回调返回 false 表示输入不合法，弹窗留着让用户改
  if (fn($('promptInput').value) === false) return
  closePrompt()
}

/**
 * 在今日页直接改一条记录的份数（只对按份计量的记录有效）。
 * 输入 2 就变成 ×2份，热量和三大营养素按比例同步缩放。
 */
/**
 * 多条同名食物被合并成 ×N 份时，行内加减一份。
 * 和「改份数」用同一套换算：N → N±1，热量与三大营养素按比例缩放。
 * @param {number} delta 加几份（=1 加一份，=-1 减一份）
 * @param {number} [mult] 给定时按倍率缩放（×2 / ÷2），忽略 delta 的加减含义
 */
function stepServings(m, delta, mult) {
  // 手填的记录没有份数也没有克数，本来就等于「一份」：从 1 开始加
  const base = m.servings > 0 ? m.servings : (m.grams > 0 ? 0 : 1)
  if (!(base > 0)) return
  const next = (mult !== undefined && mult !== null)
    ? Math.round(base * mult * 100) / 100
    : round2(base + delta)
  if (next <= 0) return
  const scaledKeys=['servings','grams','kcal','carbs','fat','protein']
  const before=Object.fromEntries(scaledKeys.filter(key=>Object.hasOwn(m,key)).map(key=>[key,m[key]]))
  const k = next / base
  m.servings = next
  if (m.grams > 0) m.grams = Math.max(1, Math.round(m.grams * k))
  if (Number.isFinite(m.kcal)) m.kcal *= k
  if (Number.isFinite(m.carbs)) m.carbs *= k
  if (Number.isFinite(m.fat)) m.fat *= k
  if (Number.isFinite(m.protein)) m.protein *= k
  const after = scaledKeys.map(key => m[key])
  save()
  renderToday()
  renderStats()
  toast(
    (mult !== undefined && mult !== null)
      ? (mult > 1
        ? `「${m.name}」翻倍，现在 ×${next} 份`
        : `「${m.name}」减半，现在 ×${next} 份`)
      : (delta > 0
        ? `「${m.name}」又加了一份，现在 ×${next} 份`
        : `「${m.name}」删掉一份，还剩 ×${next} 份`),
    {
      action: {
        run: () => {
          // A sync refresh may have replaced the row object during the toast.
          const current = state.meals.includes(m) ? m : m.id && state.meals.find(row => row.id === m.id)
          if (!current || scaledKeys.some((key,i) => current[key] !== after[i])) return
          for (const key of scaledKeys) if (!Object.prototype.hasOwnProperty.call(before,key)) delete current[key]
          Object.assign(current, before)
          save()
          renderToday()
          renderStats()
        }
      }
    }
  )
}

function editServings(m) {
  if (!(m.servings > 0)) {
    toast('这条是按克记的，点名字改克数')
    return
  }
  const cur = round2(m.servings)
  openPrompt({
    title: '改份数', step: '0.01',
    message: `「${m.name}」现在是 ×${cur} 份，改成几份？`,
    value: cur,
    onOk: (input) => {
      const next = round2(Number(input))
      if (!Number.isFinite(next) || next <= 0) {
        toast('份数至少为 0.01')
        return false
      }
      if (next === m.servings) return true
      const k = next / m.servings
      m.servings = next
      if (m.grams > 0) m.grams = Math.max(1, Math.round(m.grams * k))
      if (Number.isFinite(m.kcal)) m.kcal *= k
      if (Number.isFinite(m.carbs)) m.carbs *= k
      if (Number.isFinite(m.fat)) m.fat *= k
      if (Number.isFinite(m.protein)) m.protein *= k
      save()
      renderToday()
      renderStats()
      return true
    }
  })
}

function confirmAdd() {
  if (!selectedFood) return
  const food = selectedFood
  const q = foodEntryQuantity(food)
  if (q === null) {
    updateDetailCalc()
    $('dGrams').focus()
    return
  }
  if (!addFoodEntry(food, q)) return
  // 已经记下来了，搜索词就不该再留着；只有「没选就关掉」才恢复
  $('foodSearch').value = ''
  clearDraft()
  closeModal()
  renderToday()
  renderStats()
}

function rememberFood(name, kcal, carbs, fat, protein) {
  const clean = name.trim()
  if (!clean) return
  if (foods.some(f => f.n === clean) && !state.customFoods.some(f => f.n === clean)) return
  const existing = state.customFoods.find((f) => f.n === clean)
  if (existing) {
    Object.assign(existing, { k: Math.round(kcal), c: round1(carbs), f: round1(fat), p: round1(protein) })
    existing.uses = (existing.uses || 0) + 1
  } else {
    state.customFoods.push({
      id: uid(), n: clean, k: Math.round(kcal),
      c: round1(carbs), f: round1(fat), p: round1(protein), uses: 1
    })
  }
}

/* ---------------- exercise modal ---------------- */

function openExModal() {
  selectedEx = null
  document.querySelectorAll('#exModal .tabs button').forEach((b) => b.classList.toggle('on', b.dataset.extab === 'lib'))
  $('exModal').classList.add('on')
  $('exSearch').value = ''
  $('paneExLib').style.display = ''
  $('paneExCustom').style.display = 'none'
  $('paneExDetail').style.display = 'none'
  $('eName').value = ''
  $('eKcalH').value = ''
  $('eMinutes').value = '60'
  $('ePer').value = '10'
  $('eUnit').value = '次'
  $('eKcalPer').value = ''
  $('eQty').value = ''
  resetPhotos('e')
  setExMode('time')
  renderExResults('')
  focusWhenOpen('exSearch',50)
}

function setExMode(mode) {
  $('eMode').querySelectorAll('button').forEach((b) => b.classList.toggle('on', b.dataset.mode === mode))
  $('eTimeBox').style.display = mode === 'time' ? '' : 'none'
  $('eUnitBox').style.display = mode === 'unit' ? '' : 'none'
  updateCustomExCalc()
}

function exMode() {
  const on = $('eMode').querySelector('button.on')
  return on ? on.dataset.mode : 'time'
}

function isUnitEx(item) {
  return !!(item && item.unit && Number(item.kcalPer) > 0)
}

function closeExModal() {
  selectedEx = null
  $('exModal').classList.remove('on')
}

function allExercises() {
  const custom = state.customExercises.map((e) => ({ ...e, custom: true, met: null }))
  const builtin = exerciseLib.map((e) => ({ ...e, custom: false }))
  return [...custom, ...builtin]
}

function kcalPerHour(item) {
  if (item.custom) return item.kcalPerHour
  return Math.round(item.met * bodyWeight() * 1.05)
}

function renderExResults(q) {
  const box = $('exResults')
  const term = q.trim().toLowerCase()
  const pool = allExercises()
  let list
  if (term) {
    list = pool.filter((e) => e.n.toLowerCase().includes(term))
  } else {
    list = [...pool.filter((e) => e.custom), ...pool.filter((e) => !e.custom).slice(0, 14)]
  }
  list = list.slice(0, 40)

  box.innerHTML = ''
  if (!list.length) {
    box.innerHTML = '<div class="empty">没找到。切到「自定义」自己填。</div>'
    return
  }
  for (const e of list) {
    const row = document.createElement('div')
    row.className = 'result'
    const right = isUnitEx(e)
      ? `${fmt(e.kcalPer)} kcal / ${e.per} ${e.unit}`
      : `${fmt(kcalPerHour(e))} kcal / 小时`
    row.innerHTML = `<span>${escapeHtml(e.n)}</span>
      <span class="r-k">${right}</span>`
    row.onclick = () => selectEx(e)
    box.appendChild(row)
  }
}

function selectEx(item) {
  selectedEx = item
  $('paneExLib').style.display = 'none'
  $('paneExCustom').style.display = 'none'
  $('paneExDetail').style.display = ''
  $('eName2').textContent = item.n
  const unitMode = isUnitEx(item)
  if (unitMode) {
    $('ePerText').textContent = `${item.per} ${item.unit} = ${fmt(item.kcalPer)} kcal · 每次 ${round1(item.kcalPer / item.per)} kcal`
  } else {
    $('ePerText').textContent = item.custom
      ? `每份设定：${fmt(kcalPerHour(item))} kcal / 小时`
      : `MET ${item.met} · 按 ${fmtKg(bodyWeight())} kg 估算`
  }
  $('eAmountLabel').textContent = unitMode ? '数量' : '时长'
  $('eAmountUnit').textContent = unitMode ? item.unit : '分钟'
  $('eRateLabel').textContent = unitMode ? '每次' : '每小时'
  $('eDur').value = unitMode ? item.per : 60

  const quick = $('eQuick')
  quick.innerHTML = ''
  const presets = unitMode ? [10, 20, 50, 100] : [15, 30, 45, 60, 90]
  for (const m of presets) {
    const b = document.createElement('button')
    b.textContent = unitMode ? `${m} ${item.unit}` : `${m} 分钟`
    b.onclick = () => { $('eDur').value = m; updateExCalc(true) }
    quick.appendChild(b)
  }
  updateExCalc(true)
}

function updateExCalc(resetKcal) {
  if (!selectedEx) return
  const unitMode = isUnitEx(selectedEx)
  const amount = numericField('eDur')
  if (!validAmount(amount) || amount <= 0) {
    if (resetKcal) $('eKcal').value = ''
    $('eCredit').textContent = $('ePerHour').textContent = '—'
    return
  }
  if (resetKcal) {
    $('eKcal').value = unitMode
      ? Math.round((selectedEx.kcalPer / selectedEx.per) * amount)
      : Math.round((kcalPerHour(selectedEx) * amount) / 60)
  }
  const kcal = numericField('eKcal')
  if (!validAmount(kcal)) {
    $('eCredit').textContent = $('ePerHour').textContent = '—'
    return
  }
  $('eCredit').textContent = creditText(viewDate, kcal, true)
  $('ePerHour').textContent = unitMode
    ? `${round1(kcal / amount)} kcal`
    : `${fmt(kcalPerHour(selectedEx))} kcal/小时`
}

function confirmEx() {
  if (!selectedEx) return
  const unitMode = isUnitEx(selectedEx)
  const amount = numericField('eDur')
  if (!validAmount(amount) || amount <= 0) return toast(unitMode ? '完成数量应大于 0' : '运动时长应大于 0')
  const kcal = numericField('eKcal')
  if (!validAmount(kcal)) return toast('消耗请填写非负数字')
  const rec = { id: uid(), date: viewDate, name: selectedEx.n, kcal, photo: draftPhotos[0] || '' }
  if (unitMode) {
    rec.qty = amount
    rec.unit = selectedEx.unit
  } else {
    rec.minutes = amount
    rec.unit = '分钟'
  }
  state.exercises.push(rec)
  save()
  closeExModal()
  renderToday()
  renderStats()
}

function rememberExercise(name, kcalPerHour) {
  const clean = name.trim()
  if (!clean) return
  const existing = state.customExercises.find((e) => e.n === clean)
  if (existing) {
    existing.kcalPerHour = Math.round(kcalPerHour)
    delete existing.unit
    delete existing.per
    delete existing.kcalPer
  } else state.customExercises.push({ id: uid(), n: clean, kcalPerHour: Math.round(kcalPerHour) })
}

function rememberUnitExercise(name, per, kcalPer, unit) {
  const clean = name.trim()
  if (!clean) return
  const existing = state.customExercises.find((e) => e.n === clean)
  if (existing) {
    Object.assign(existing, { n: clean, per, kcalPer, unit })
    delete existing.kcalPerHour
  } else state.customExercises.push({ id: uid(), n: clean, per, kcalPer, unit })
}

/* ---------------- bindings ---------------- */

function activateView(name) {
  const accountShortcut = name === 'sync'
  if (accountShortcut) name = 'settings'
  document.querySelector('main').scrollTop = 0
  if (name !== 'weight' && !$('goalForm').hidden) editWeightGoal(false)
  closeModal()
  closeExModal()
  $('datePop').classList.remove('on')
  $('datePop').hidden = true
  $('journalToolbar').hidden = name !== 'today'
  document.querySelectorAll('.nav button[data-view]').forEach((b) => {
    const active = b.dataset.view === name
    b.classList.toggle('active', active)
    if (active) b.setAttribute('aria-current', 'page')
    else b.removeAttribute('aria-current')
  })
  document.querySelectorAll('.view').forEach((v) => v.classList.toggle('active', v.id === `view-${name}`))
  if (name === 'today') renderToday()
  if (name === 'feed') renderFeed()
  if (name === 'stats') renderStats()
  if (name === 'weight') renderWeight()
  if (name === 'settings') {
    renderSettings()
    window.LeanSettingsView.open(accountShortcut ? '5' : null, {focus:accountShortcut})
  } else window.LeanAccount?.routeChanged(false)
}

function bind() {
  window.LeanSettingsView.bind((isConflict) => window.LeanAccount?.routeChanged(isConflict))
  $('syncAttention').onclick = () => {
    if ($('syncAttention').hidden || $('syncControls').hidden) return
    activateView('settings')
    window.LeanSettingsView.open('4', {focus: true})
  }
  document.querySelectorAll('.nav button').forEach((btn) => {
    btn.onclick = () => activateView(btn.dataset.view)
  })

  document.querySelectorAll('#statPeriod button').forEach((btn) => {
    btn.onclick = () => {
      statsPeriod = btn.dataset.period
      document.querySelectorAll('#statPeriod button').forEach((b) => b.classList.toggle('on', b === btn))
      renderStats()
    }
  })

  document.querySelectorAll('#weightRange button').forEach((btn) => {
    btn.onclick = () => {
      weightRange = Number(btn.dataset.range)
      document.querySelectorAll('#weightRange button').forEach((b) => b.classList.toggle('on', b === btn))
      renderStats()
    }
  })

  const wy = $('weightYear')
  if (wy) {
    wy.onchange = () => {
      weightYear = wy.value
      weightLimit = 60
      renderWeightHistory()
    }
  }

  document.querySelectorAll('#calRange button').forEach((btn) => {
    btn.onclick = () => {
      calRange = Number(btn.dataset.range)
      document.querySelectorAll('#calRange button').forEach((b) => b.classList.toggle('on', b === btn))
      renderStats()
    }
  })

  // 顶部切日期：今日、统计、体重三处都要跟着走
  function onDateShifted() {
    $('weightDate').value = viewDate
    renderToday()
    renderStats()
    renderWeight()
  }
  $('prevDay').onclick = () => { viewDate = shiftDay(viewDate, -1); onDateShifted() }
  $('nextDay').onclick = () => {
    const next = shiftDay(viewDate, 1)
    if (next > todayKey()) return
    viewDate = next
    onDateShifted()
  }

  // ---- 日期弹层：可选年/月，直接跳 ----
  let popMode = 'view'
  let popYear = 0
  let popMonth = 0

  function syncPop() {
    const ys = []
    const thisYear = Number(todayKey().slice(0, 4))
    const allYears = [
      ...state.meals.map((m) => Number(m.date.slice(0, 4))),
      ...state.weights.map((w) => Number(w.date.slice(0, 4))),
      popYear,
      thisYear
    ]
    const minY = Math.min(...allYears)
    for (let y = minY; y <= thisYear; y++) ys.push(y)
    $('dpYear').innerHTML = ys.map((y) => `<option value="${y}"${y === popYear ? ' selected' : ''}>${y} 年</option>`).join('')
    $('dpMonth').innerHTML = [...Array(12)].map((_, i) =>
      `<option value="${i}"${i === popMonth ? ' selected' : ''}>${i + 1} 月</option>`).join('')
  }

  function renderPop() {
    syncPop()
    const selKey = popMode === 'view' ? viewDate : ($('weightDate').value || todayKey())
    const first = new Date(popYear, popMonth, 1)
    const days = new Date(popYear, popMonth + 1, 0).getDate()
    const lead = first.getDay()
    const today = todayKey()
    const marks = new Set([
      ...state.meals.map((m) => m.date),
      ...state.weights.map((w) => w.date),
      ...state.exercises.map((e) => e.date)
    ])
    let html = ''
    for (let i = 0; i < lead; i++) html += '<span class="dp-pad"></span>'
    for (let d = 1; d <= days; d++) {
      const key = dayKeyOf(new Date(popYear, popMonth, d))
      const cls = ['dp-day']
      if (key === selKey) cls.push('sel')
      if (key === today) cls.push('today')
      if (key > today) cls.push('off')
      if (marks.has(key)) cls.push('has')
      html += `<button class="${cls.join(' ')}" data-key="${key}"${key > today ? ' disabled' : ''}>${d}</button>`
    }
    $('dpGrid').innerHTML = html
  }

  function openPop(anchor, mode) {
    popMode = mode
    const key = mode === 'view' ? viewDate : ($('weightDate').value || todayKey())
    const d = parseDay(key)
    popYear = d.getFullYear()
    popMonth = d.getMonth()
    const r = anchor.getBoundingClientRect()
    const pop = $('datePop')
    pop.style.left = Math.max(8, Math.min(r.left - 12, window.innerWidth - 292)) + 'px'
    pop.style.top = r.bottom + 8 + 'px'
    pop.hidden = false
    // 先渲染再触发过渡，避免同一帧内 display 变化导致动画被跳过
    void pop.offsetWidth
    pop.classList.add('on')
    renderPop()
  }

  function closePop() {
    const pop = $('datePop')
    pop.classList.remove('on')
    setTimeout(() => { if (!pop.classList.contains('on')) pop.hidden = true }, 200)
  }

  function pickDate(key) {
    if (popMode === 'view') {
      viewDate = key
      onDateShifted()
    } else {
      $('weightDate').value = key
      // 选体重日期时也让顶部日期跟过去，两处永远指向同一天
      viewDate = key
      renderToday()
      renderStats()
      renderWeight()
    }
    closePop()
  }

  $('dateLabel').onclick = (e) => {
    e.stopPropagation()
    if ($('datePop').hidden) openPop($('dateLabel'), 'view')
    else closePop()
  }
  $('weightDateBtn').onclick = (e) => {
    e.stopPropagation()
    if ($('datePop').hidden) openPop($('weightDateBtn'), 'weight')
    else closePop()
  }
  $('dpGrid').onclick = (e) => {
    const b = e.target.closest('.dp-day')
    if (b && !b.disabled) pickDate(b.dataset.key)
  }
  $('dpYear').onchange = () => { popYear = Number($('dpYear').value); renderPop() }
  $('dpMonth').onchange = () => { popMonth = Number($('dpMonth').value); renderPop() }
  $('dpToday').onclick = () => pickDate(todayKey())
  $('datePop').onclick = (e) => e.stopPropagation()
  document.addEventListener('click', () => closePop())
  $('saveBtn').onclick = () => saveNow(false)
  $('saveText').onclick = () => { if ($('saveText').classList.contains('err')) saveNow(false) }

  // food modal
  $('addFood').onclick = openModal
  $('closeModal').onclick = closeModal
  dismissOnBackdrop($('modal'), closeModal)
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') { closePrompt(); closeModal(); closeExModal(); $('cfModal').classList.remove('on'); $('ceModal').classList.remove('on') }
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') { e.preventDefault(); openModal() }
  })

  document.querySelectorAll('#modal .tabs button').forEach((btn) => {
    btn.onclick = () => {
      document.querySelectorAll('#modal .tabs button').forEach((b) => b.classList.remove('on'))
      btn.classList.add('on')
      const tab = btn.dataset.tab
      $('paneSearch').style.display = tab === 'search' ? '' : 'none'
      $('paneManual').style.display = tab === 'manual' ? '' : 'none'
      $('paneDetail').style.display = 'none'
      if (tab === 'manual') focusWhenOpen('mName',50)
    }
  })

  $('foodSearch').oninput = (e) => { renderResults(e.target.value); saveDraft() }
  $('foodSearch').onkeydown = (e) => {
    if (e.key === 'Enter') {
      const first = $('foodResults').querySelector('.result')
      if (first) first.click()
    }
  }
  for (const id of DRAFT_FIELDS) {
    const el = $(id)
    if (el) el.addEventListener('input', saveDraft)
  }
  $('dGrams').oninput = updateDetailCalc
  $('confirmAdd').onclick = confirmAdd
  $('editGoal').onclick = () => editWeightGoal(true)
  $('cancelGoal').onclick = () => editWeightGoal(false)
  $('goalForm').onkeydown = (event) => {
    if (event.key === 'Escape') { event.stopPropagation(); editWeightGoal(false) }
  }
  $('goalForm').onsubmit = (event) => {
    event.preventDefault()
    const target = $('planTarget').valueAsNumber
    const deficit = $('planDeficit').valueAsNumber
    if(!event.isTrusted||!Number.isFinite(deficit))return
    editWeightGoal(false)
    void settingDrafts.edit({targetWeight:Number.isFinite(target)?round2(target):null,deficit:Math.round(deficit)},event)
  }
  $('favToggle').onclick = (event) => {
    if (!selectedFood) return
    toggleFav(selectedFood.n,event)
    $('favToggle').textContent = isFav(selectedFood.n) ? '★' : '☆'
    $('favToggle').title = isFav(selectedFood.n) ? '取消常吃' : '加入常吃'
    renderResults($('foodSearch').value || '')
  }
  $('backToSearch').onclick = () => {
    // 返回按钮 = 放弃这次选择，搜索框跟着清空
    $('paneDetail').style.display = 'none'
    $('paneSearch').style.display = ''
    selectedFood = null
    $('foodSearch').value = ''
    clearDraft()
    renderResults('')
    focusWhenOpen('foodSearch',30)
  }

  $('saveManual').onclick = () => {
    const name = $('mName').value.trim()
    const field = $('mKcal')
    const kcal = editingMeal && field.value === field.dataset.shown ? Number(field.dataset.origin) : Number(field.value)
    if (!name || $('mKcal').value.trim() === '' || !validAmount(kcal)) return toast('名称和热量都要填')
    // 修改已有记录时，留空的营养素输入框保留原值，不写成 0
    const edited = state.meals.includes(editingMeal) ? editingMeal : null
    if (editingMeal != null && !edited) return toast('原记录已变化，请重新打开')
    // The editor displays rounded numbers. A rename or photo change must
    // not round the stored energy, nutrient values or rescale the quantity.
    const pick = (id, fallback) => edited && $(id).value === $(id).dataset.shown
      ? fallback ?? 0 : numericField(id, fallback ?? 0)
    const origin = (id, fallback) => {
      const v = Number($(id).dataset.origin)
      return Number.isFinite(v) ? v : fallback
    }
    const carbs = pick('mCarbs', edited ? origin('mCarbs', edited.carbs) : 0)
    const fat = pick('mFat', edited ? origin('mFat', edited.fat) : 0)
    const protein = pick('mProtein', edited ? origin('mProtein', edited.protein) : 0)
    if (![carbs, fat, protein].every(validAmount)) return toast('碳水、脂肪和蛋白质请填写非负数字')
    const meal = mealValue($('mMeal'))

    if (edited) {
      const prevKcal = origin('mKcal', edited.kcal)
      const scaled = {}
      if (edited.servings > 0 && prevKcal > 0 && kcal > 0 && kcal !== prevKcal)
        scaled.servings = Math.max(0.01, round2(edited.servings * kcal / prevKcal))
      if (edited.grams > 0 && prevKcal > 0 && kcal > 0 && kcal !== prevKcal)
        scaled.grams = Math.max(1, Math.round((edited.grams * kcal) / prevKcal))
      if (!Object.values(scaled).every(validAmount)) return toast('换算后的份量过大，请检查热量')
      Object.assign(edited, scaled, { name, kcal, meal })
      // A blank or unchanged field is not an explicit zero in a sparse row.
      for (const [id, key, value] of [['mCarbs','carbs',carbs], ['mFat','fat',fat], ['mProtein','protein',protein]]) {
        if ($(id).value.trim() && $(id).value !== $(id).dataset.shown) edited[key] = value
      }
      if (draftPhotos[0] || edited.photo) edited.photo = draftPhotos[0] || ''
      cleanupRemovedOriginals()
    } else {
      state.meals.push({ id: uid(), date: viewDate, ts: Date.now(), meal, name, grams: 0, servings: 0, kcal, carbs, fat, protein, photo: draftPhotos[0] || '' })
      // 记成功就清掉草稿，下次开弹窗是干净的。
      // 注意顺序：必须先清空输入框再 closeModal()，否则 closeModal 里的
      // saveDraft() 会把还没清空的表单又存回草稿，出现「记完内容还在」。
      clearDraft()
      for (const id of DRAFT_FIELDS) $(id).value = ''
      resetPhotos('m')
      rememberFood(name, kcal, carbs, fat, protein)
    }
    closeModal()
    save(true)
    renderToday()
    if($('view-stats').classList.contains('active'))renderStats()
  }

  // exercise modal
  $('addExercise').onclick = openExModal
  $('closeEx').onclick = closeExModal
  dismissOnBackdrop($('exModal'), closeExModal)

  document.querySelectorAll('#exModal .tabs button').forEach((btn) => {
    btn.onclick = () => {
      document.querySelectorAll('#exModal .tabs button').forEach((b) => b.classList.remove('on'))
      btn.classList.add('on')
      const tab = btn.dataset.extab
      $('paneExLib').style.display = tab === 'lib' ? '' : 'none'
      $('paneExCustom').style.display = tab === 'custom' ? '' : 'none'
      $('paneExDetail').style.display = 'none'
      if (tab === 'custom') focusWhenOpen('eName',50)
      if (tab === 'custom') updateCustomExCalc()
    }
  })

  $('exSearch').oninput = (e) => renderExResults(e.target.value)
  $('exSearch').onkeydown = (e) => {
    if (e.key === 'Enter') {
      const first = $('exResults').querySelector('.result')
      if (first) first.click()
    }
  }
  $('eDur').oninput = () => updateExCalc(true)
  $('eKcal').oninput = () => updateExCalc(false)
  initPhotoUI()
  // No startup photo sweep during the original-profile upgrade.
  $('confirmEx').onclick = confirmEx
  $('backToEx').onclick = () => {
    $('paneExDetail').style.display = 'none'
    $('paneExLib').style.display = ''
    focusWhenOpen('exSearch',30)
  }

  const updateCustomEx = () => updateCustomExCalc()
  $('eName').oninput = updateCustomEx
  $('eKcalH').oninput = updateCustomEx
  $('eMinutes').oninput = updateCustomEx
  $('ePer').oninput = updateCustomEx
  $('eUnit').oninput = updateCustomEx
  $('eKcalPer').oninput = updateCustomEx
  $('eQty').oninput = updateCustomEx
  $('eMode').querySelectorAll('button').forEach((b) => {
    b.onclick = () => setExMode(b.dataset.mode)
  })

  $('saveCustomEx').onclick = () => {
    const name = $('eName').value.trim()
    if (!name) return toast('先填运动名称')
    const entry = customExerciseInput()
    if (entry.error) return toast(entry.error)
    const { kcal, unit, qty, per, kcalPer, minutes, perHour } = entry
    const amount = minutes === undefined ? { qty, unit } : { minutes, unit: '分钟' }
    state.exercises.push({ id: uid(), date: viewDate, name, ...amount, kcal, photo: draftPhotos[0] || '' })
    if (minutes === undefined) rememberUnitExercise(name, per, kcalPer, unit)
    else rememberExercise(name, perHour)
    save()
    closeExModal()
    renderToday()
    renderStats()
  }

  // weight
  $('weightDate').value = todayKey()
  $('weightDate').onchange = renderWeight
  $('saveWeight').onclick = () => {
    const key = $('weightDate').value || todayKey()
    const kg = Number($('weightInput').value)
    if (!Number.isFinite(kg) || kg < 20 || kg > 400) return toast('体重填得不太对')
    const exist = state.weights.find((w) => w.date === key)
    if (exist) exist.kg = round2(kg)
    else {
      if(removedWeights.has(key))removalClicks.push({table:'weights',id:key,undo:true})
      const id=removedWeights.has(key)?removedWeights.get(key):uid()
      state.weights.push({ ...(id==null?{}:{id}), date:key, kg:round2(kg) })
      removedWeights.delete(key)
    }
    save()
    renderWeight()
    renderStats()
    renderToday()
    renderSettings()
  }

  $('newPost').onclick = openPost
  $('postClose').onclick = () => $('postModal').classList.remove('on')
  $('postFile').onchange = async (e) => {
    const f = e.target.files && e.target.files[0]
    if (!f) return
    postImg = await compressImage(f)
    $('postPreview').innerHTML = `<img src="${postImg}" alt="">`
  }
  $('postSend').onclick = async () => {
    if ($('postSend').disabled) return
    const text = $('postText').value.trim()
    if (!text && !postImg) return
    $('postSend').disabled = true
    try {
      // 图片走和饮食照片同一套存储：文件放 images/，data.json 里只留文件名
      let imgFile = ''
      if (postImg) {
        const res = await window.lean.addImage(postImg)
        if (!res || !res.ok) return toast((res && res.error) || '图片保存失败')
        imgFile = res.file
      }
      state.feed = state.feed || []
      state.feed.unshift({
        id: uid(),
        ts: Date.now(),
        text,
        img: imgFile,
        kg: latestKg(),
      })
      postImg = null
      $('postModal').classList.remove('on')
      save()
      renderFeed()
    } finally {
      $('postSend').disabled = false
    }
  }
  $('tipNext').onclick = () => {
    if (!state.tipByDate) state.tipByDate = {}
    const cur = state.tipByDate[viewDate]
    const base = Number.isInteger(cur) ? cur : defaultTipIndex(viewDate)
    state.tipByDate[viewDate] = (base + 1) % TIPS.length
    save()
    renderTip()
  }
  $('weightInput').onkeydown = (e) => { if (e.key === 'Enter') $('saveWeight').click() }

  // Settings enter a separate explicitly authored local outbox.
  const set=(e,values)=>settingDrafts.edit(values,e)
  $('sSex').onchange=e=>set(e,{sex:e.target.value})
  $('sAge').onchange=e=>set(e,{age:e.target.value.trim()===''?25:Number(e.target.value)})
  $('sHeight').onchange=e=>set(e,{height:Number(e.target.value)||175})
  $('sActivity').onchange=e=>set(e,{activity:Number(e.target.value)})
  $('sTdee').onchange=e=>{
    const v=Number(e.target.value)
    return set(e,{tdeeOverride:v>0&&Math.abs(v-autoTdee())>.5?Math.round(v):null})
  }
  $('sDeficit').onchange=e=>set(e,{deficit:Math.round(Number(e.target.value)||0)})
  $('sCredit').onchange=e=>{
    const v=Number(e.target.value)
    return set(e,{exerciseCredit:Number.isFinite(v)&&v>=0&&v<=1?v:.8})
  }
  $('sProTarget').onchange=e=>{
    const v=Number(e.target.value)
    return set(e,{proTarget:v>0?Math.round(v):null})
  }
  $('sCarbTarget').onchange=e=>set(e,{carbTarget:Math.max(0,Number(e.target.value)||0)})
  $('sCarbRange').onchange=e=>set(e,{carbRange:Math.max(0,Number(e.target.value)||0)})
  $('sKcalFloat').onchange=e=>set(e,{kcalFuzz:Math.max(0,Number(e.target.value)||0)})
  $('calPrev').onclick=()=>shiftCalMonth(-1)
  $('calNext').onclick=()=>shiftCalMonth(1)
  $('calLow').onchange=e=>set(e,{kcalLow:Math.min(100,Math.max(0,Math.round(Number(e.target.value)||0)))})
  $('sTargetWeight').onchange=e=>{
    const v=Number(e.target.value)
    return set(e,{targetWeight:v>0?round1(v):null})
  }
  $('resetAuto').onclick=e=>set(e,{tdeeOverride:null,proTarget:null,deficit:500})

  $('openData').onclick = async () => {
    try { $('dataLocation').textContent = await window.lean.dataPath() }
    catch (e) { toast(e.message || '无法读取数据文件位置') }
  }

  $('exportBackup').onclick = async () => {
    const button = $('exportBackup')
    button.disabled = true
    try {
      if (!await saveNow(true)) return toast('当前修改未保存，请先重试')
      const result = await window.lean.exportBackup()
      if (!result.canceled && !result.ok) toast(result.error || '导出失败')
    } catch (err) {
      toast(err.message || '导出失败')
    } finally {
      button.disabled = false
    }
  }

  $('exportCsv').onclick = async () => {
    try { await window.lean.exportCsv(buildCsv(), `lean-${todayKey()}.csv`) }
    catch (e) { toast(e.message || '导出失败') }
  }

  // 备份到云盘
  $('chooseBackupDir').onclick = async () => {
    if (typeof window.lean.chooseBackupDir !== 'function') return toast('这个版本还没有备份功能')
    const r = await window.lean.chooseBackupDir()
    if (r.canceled) return
    if (!r.ok) return toast(r.error || '选择失败')
    refreshBackupInfo()
  }

  $('backupNow').onclick = async () => {
    if (typeof window.lean.backupNow !== 'function') return toast('这个版本还没有备份功能')
    if (!await saveNow(true)) return
    const r = await window.lean.backupNow()
    if (!r.ok) toast(r.error || '备份失败')
    refreshBackupInfo()
  }

  $('restoreBackup').onclick = openBackups

  // 小输入弹窗（改份数）
  $('promptOk').onclick = submitPrompt
  $('promptClose').onclick = closePrompt
  $('promptCancel').onclick = closePrompt
  dismissOnBackdrop($('promptModal'), closePrompt)
  $('promptInput').onkeydown = (e) => {
    if (e.key === 'Enter') { e.preventDefault(); submitPrompt() }
  }

  refreshBackupInfo()

  // 我的食物 / 我的运动：独立增删改
  $('addCustomFood').onclick = () => openCustomFood(null)
  $('closeCf').onclick = () => { $('cfModal').classList.remove('on'); editingCustomFood = null }
  $('cfSave').onclick = saveCustomFood
  for (const id of ['cfK', 'cfC', 'cfF', 'cfP']) document.getElementById(id).addEventListener('input', updateCfHint)
  $('cfDelete').onclick = deleteCustomFood
  $('addCustomEx').onclick = () => openCustomEx(null)
  $('closeCe').onclick = () => { $('ceModal').classList.remove('on'); editingCustomEx = null }
  $('ceSave').onclick = saveCustomExDef
  $('ceDelete').onclick = deleteCustomEx
  $('ceMode').querySelectorAll('button').forEach((b) => {
    b.onclick = () => setCeMode(b.dataset.mode)
  })

}

async function openBackups() {
  const list = $('restoreList')
  list.replaceChildren()
  $('restoreModal').classList.add('on')
  $('closeRestore').onclick = () => $('restoreModal').classList.remove('on')
  $('pickRestore').onclick = async () => {
    const file = await window.lean.pickBackup()
    if (file) await restoreFile(file)
  }
  const { files } = await window.lean.listBackups()
  for (const f of files) {
    const row = document.createElement('button')
    row.className = 'restore-row'
    const label = f.label || (f.local ? '本地快照' : '备份文件夹')
    const display = f.name.startsWith('data-before-') && f.mtime
      ? new Date(f.mtime).toLocaleString('zh-CN') + ' · ' + f.name.slice(-13,-5)
      : f.name
    row.textContent = label + ' · ' + display
    row.title = f.path
    row.onclick = () => restoreFile(f.path)
    list.appendChild(row)
  }
  if (!files.length) list.textContent = '没有找到备份。可从文件夹打开以前保存的 JSON 文件。'
}

let restoring = false
async function restoreFile(file) {
  if (restoring) return
  const b = await window.lean.inspectBackup(file)
  if (!b.ok) return toast(b.error)
  if (!b.records) return toast('这份备份没有饮食、运动、体重或动态记录，未恢复')
  if (b.incomplete || (!bootOk && b.missing)) return toast('缺少 ' + b.missing + ' 张附图，请选择完整备份或先找回 images 文件夹')
  const warning = b.repair ? '\n常吃列表格式异常。原列表将保留在 legacyFavorites 中，界面暂不显示。' : ''
  if (!confirm('恢复这份备份？\n记录 ' + b.records + ' 条，引用附图 ' + b.photos + ' 张，缺失 ' + b.missing + ' 张。' + warning + '\n先另存原件，再用所选内容替换当前记录，不会合并。')) return
  if (bootOk && !await saveNow(true)) return toast('当前修改未保存，请先重试')
  restoring = true
  try {
    const res = await window.lean.restoreBackup(file, b.digest)
    if (!res.ok) { restoring = false; return toast(res.error) }
    location.reload()
  } catch {
    toast('请关闭后重新打开 Lean，核对恢复结果')
  }
}

window.prepareLeanClose = async () => {
  if (!bootOk || restoring || (syncDiskReady&&!writing&&!saveTimer)) return { ready: true }
  return await saveNow(true) ? { ready: true } : { ready: false, data: snapshotForSave() }
}

function customExerciseInput() {
  const positive = n => validAmount(n) && n > 0
  let result
  if (exMode() === 'unit') {
    const per = numericField('ePer'), kcalPer = numericField('eKcalPer')
    const qty = numericField('eQty'), unit = $('eUnit').value.trim() || '次'
    if (!positive(per) || !positive(kcalPer)) return { error: '每份数量和消耗都应大于 0' }
    if (!positive(qty)) return { error: '完成数量应大于 0' }
    result = { per, kcalPer, qty, unit, kcal: Math.round((kcalPer / per) * qty) }
  } else {
    const perHour = numericField('eKcalH'), minutes = numericField('eMinutes')
    if (!positive(perHour) || Math.round(perHour) <= 0) return { error: '请填写每小时消耗，四舍五入后应大于 0' }
    if (!positive(minutes)) return { error: '运动时长应大于 0' }
    result = { perHour, minutes, kcal: Math.round((perHour * minutes) / 60) }
  }
  return validAmount(result.kcal) ? result : { error: '请检查运动数量和消耗' }
}

function updateCustomExCalc() {
  const { error, per, unit, kcalPer, qty, kcal } = customExerciseInput()
  if (exMode() === 'unit') {
    $('eUnitHint').textContent = error ||
      `${per} ${unit} = ${kcalPer} 大卡（每次 ${round1(kcalPer / per)} 大卡），${qty} ${unit} 记 ${fmt(kcal)} 大卡`
  }
  $('eCustomKcal').textContent = error ? '—' : `${fmt(kcal)} kcal`
  $('eCustomCredit').textContent = error ? '—' : creditText(viewDate, kcal, true)
}


/* ---------------- csv ---------------- */

function buildCsv() {
  const rows = [['类型', '日期', '餐次', '名称', '份量', '数量(分钟/次/个/组)', '热量(kcal)', '碳水(g)', '脂肪(g)', '蛋白质(g)', '体重(kg)']]
  const meals = [...state.meals].sort((a, b) => a.date.localeCompare(b.date))
  for (const m of meals) {
    rows.push(['饮食', m.date, MEAL_LABELS[m.meal] || m.meal, m.name,
      amountLabel(m), '', round1(m.kcal), round1(m.carbs || 0), round1(m.fat || 0), round1(m.protein), ''])
  }
  const ex = [...state.exercises].sort((a, b) => a.date.localeCompare(b.date))
  for (const e of ex) {
    const amount = e.unit && e.unit !== '分钟' ? `${e.qty} ${e.unit}` : `${e.minutes ?? e.qty} 分钟`
    rows.push(['运动', e.date, '', e.name, '', amount, round1(e.kcal), '', '', '', ''])
  }
  const weights = [...state.weights].sort((a, b) => a.date.localeCompare(b.date))
  for (const w of weights) {
    rows.push(['体重', w.date, '', '', '', '', '', '', '', '', w.kg])
  }
  return rows.map((row) => row.map((cell) => {
    const s = String(cell)
    return /[",\r\n]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s
  }).join(',')).join('\r\n')
}

/* ---------------- boot ---------------- */

const DATA_ARRAYS = ['meals', 'weights', 'exercises', 'customFoods', 'customExercises', 'favorites', 'feed']

/**
 * 把磁盘上的数据补成当前结构。只做「加字段 / 换算」两件事，
 * 永远不会删掉用户已有的记录；不认识的字段原样带回去。
 * @param {object|null} loaded 读到的 JSON
 * @returns {object} 可以直接渲染的 state
 */
function migrateData(loaded) {
  if (!loaded || typeof loaded !== 'object' || Array.isArray(loaded)) return null
  const from = Number(loaded.version) || 1
  const next = { ...structuredClone(DEFAULT_DATA), ...loaded, version: DATA_VERSION }
  next.profile = { ...DEFAULT_DATA.profile, ...(loaded.profile && typeof loaded.profile === 'object' ? loaded.profile : {}) }
  const birth = next.profile.birthday
  if (!Object.hasOwn(loaded.profile || {}, 'age') && typeof birth === 'string' &&
      /^\d{4}-\d{2}-\d{2}$/.test(birth) && birth >= '1900-01-01' && birth <= todayKey() &&
      Number.isFinite(Date.parse(birth)) && new Date(birth).toISOString().startsWith(birth)) {
    const today = todayKey()
    next.profile.age = Number(today.slice(0,4)) - Number(birth.slice(0,4)) - Number(today.slice(5) < birth.slice(5))
  }
  for (const key of DATA_ARRAYS) next[key] = Array.isArray(loaded[key]) ? loaded[key] : []

  // v1 只存「热量上限」，换算成目标缺口
  const target = next.profile.calTarget
  if (typeof target === 'number' && Number.isFinite(target) && target > 0) {
    const deficit = Math.round(tdeeFromProfile(next.profile, next.weights) - target)
    if (Number.isSafeInteger(deficit)) {
      next.profile.deficit = deficit
      delete next.profile.calTarget
    }
  }

  // v2 → v3：冷知识从全局偏移改成「每天锁定一条」，老偏移并到当天
  if (!next.tipByDate || typeof next.tipByDate !== 'object') next.tipByDate = {}
  if (typeof next.tipOffset === 'number' && next.tipOffset) {
    const key = todayKey()
    if (next.tipByDate[key] === undefined) next.tipByDate[key] = ((next.tipOffset % TIPS.length) + TIPS.length) % TIPS.length
    delete next.tipOffset
  }

  if (from < DATA_VERSION) console.info(`[Lean] 数据从 v${from} 升级到 v${DATA_VERSION}（记录 0 丢失）`)
  return next
}

/** 用某份 profile 算自动消耗（迁移时 state 还没换过来） */
function tdeeFromProfile(p, weights) {
  if (Number.isSafeInteger(p.tdeeOverride) && p.tdeeOverride > 0 && p.tdeeOverride <= 100000)
    return p.tdeeOverride
  return Math.round(bmr(p, latestWeight(weights) ?? 70) * p.activity)
}

/**
 * 老版本把动态图片以 data URL 直接存在 feed 里，数据文件会越存越大。
 * 启动时逐张搬到 images/，只留文件名；搬不动的保持原样，显示不受影响。
 */
async function migrateInlineFeedImages() {
  const posts = (state.feed || []).filter((p) => typeof p.img === 'string' && p.img.startsWith('data:image/'))
  if (!posts.length) return
  let moved = 0
  for (const p of posts) {
    try {
      const res = await window.lean.addImage(p.img)
      if (res && res.ok) { p.img = res.file; moved++ }
    } catch { /* 单张失败就留着内嵌，下次再试 */ }
  }
  if (!moved) return
  save()
  renderFeed()
  console.info(`[Lean] 已把 ${moved} 张动态图片移出 data.json`)
}

let bootOk = false

async function boot() {
  viewDate = todayKey()
  foods = await window.lean.loadFoods()
  foodNames = null
  exerciseLib = await window.lean.loadExercises()
  const loaded = await window.lean.loadData()
  if(typeof window.lean.dataPath==='function'&&/[\\/]offline-v1[\\/]data\.json$/i.test(await window.lean.dataPath()))
    DRAFT_KEY+='-guest'
  if (loaded?.backupFailed) {
    document.querySelector('.app').hidden = true
    $('recoveryPanel').hidden = false
    $('recoveryHeading').textContent = '旧记录尚未备份，升级已暂停'
    $('recoveryMessage').textContent = '原记录未改动。请检查磁盘空间和记录目录的写入权限后重启 Lean。'
    $('recoverRecords').hidden = true
    return
  }
  if (loaded?.upgradeRequired || loaded?.recoveryRequired) {
    document.querySelector('.app').hidden = true
    $('recoveryPanel').hidden = false
    if (loaded.upgradeRequired) {
      $('recoveryHeading').textContent = '请升级 Lean 后打开'
      $('recoveryMessage').textContent = '这份记录使用数据格式 v' + loaded.dataVersion + '。请用创建它的版本或更新版本打开，记录和备份均已保留。'
      $('recoverRecords').hidden = true
    } else {
      $('recoveryMessage').textContent = (loaded.reason || '无法确认哪份记录有效。') +
        ' 已暂停自动保存，关窗不会覆盖文件。建议先复制整个数据文件夹，再选择备份并核对条数。'
      const locationLabel = $('recoveryLocation')
      locationLabel.textContent = '数据文件：' + await window.lean.dataPath()
      locationLabel.hidden = false
      $('recoverRecords').onclick = openBackups
      if (loaded.allowEmpty) {
        const button = $('keepEmpty')
        button.hidden = false
        button.onclick = async () => {
          if (!confirm('确认保持空白？不会恢复已删除的记录。原件会保留，可稍后从设置中恢复。')) return
          button.disabled = true
          try {
            const result = await window.lean.keepEmpty()
            if (result.ok) location.reload()
            else toast(result.error)
          } catch { toast('无法保留原件，请检查文件权限和磁盘空间') }
          finally { button.disabled = false }
        }
      }
    }
    return
  }
  const migrated = migrateData(loaded)
  persistedSettings=captureRawSettings(loaded, migrated)
  if (migrated) state = migrated
  bindFavoriteKeys()
  // A healthy V3 journal just read from main is already committed. This is
  // not a save or a recovery permission; pending local edits, goal writes and
  // any newer IO still clear this flag through the ordinary save pipeline.
  syncDiskReady=loaded===null||!!migrated&&loaded?.version===DATA_VERSION

  bind()
  initMealPick()
  renderToday()
  renderWeight()
  renderStats()
  renderSettings()
  setSaveStatus('saved')
  bootOk = true
  window.LeanAccount?.init({
    flush:() => !restoring && bootOk && (syncDiskReady&&!writing&&!saveTimer?true:saveNow(true)),
    writing:() => writing!==0,
    isSaved:() => syncDiskReady && !restoring && bootOk,
    async refresh(fromDisk) {
      const loaded=fromDisk??await window.lean.loadData()
      const journal=!loaded?.recoveryRequired&&!loaded?.upgradeRequired&&!loaded?.backupFailed&&migrateData(loaded)
      if(!journal)throw Error('同步后重新打开记录失败')
      // Retain handlers on untouched groups only for byte-identical rows.
      // A different date, order, exercise or edit forces a full view render.
      let appended
      if(fromDisk&&journal.meals.length===state.meals.length+1&&
         JSON.stringify(journal.meals.slice(0,-1))===JSON.stringify(state.meals)&&
         JSON.stringify(journal.exercises)===JSON.stringify(state.exercises)){
        appended=journal.meals.at(-1)
        journal.meals=state.meals.concat(appended)
        journal.exercises=state.exercises
      }
      state=journal
      for(const [date,id] of removedWeights){
        const row=journal.weights.find(w=>w.date===date)
        if(row&&row.id!==id)removedWeights.delete(date)
      }
      persistedSettings=captureRawSettings(loaded, journal)
      projectSettingsView(false)
      bindFavoriteKeys()
      syncDiskReady=true
      // Each view refreshes on entry. The current one must render immediately
      // from the authoritative post-apply reload, not a speculative event.
      const active=document.querySelector('.nav button.active')?.dataset.view
      if(active==='weight')renderWeight()
      else if(active==='feed')renderFeed()
      else if(active==='stats')renderStats()
      else if(active==='settings')renderSettings()
      else renderToday(appended)
      setSaveStatus('saved')
    },
    home:() => activateView('today'),
    enter:() => activateView('sync'),
    route:name=>activateView(name),
    reload:() => { restoring = true; clearTimeout(saveTimer); location.reload() }
  })
  settingDrafts.bind()
  // Read only on explicit request. No GPT settings, prompts or replies in snapshots.
  window.LeanGPT?.init({
    date: () => viewDate, today: todayKey,
    summarize: options => window.LeanSummary.build(state, options),
    period: () => statsPeriod === 'month' ? 30 : 7
  })
  // 后台把老数据里的内嵌动态图搬成文件；失败了也不影响正常使用
  migrateInlineFeedImages().catch((err) => console.error('[Lean] 动态图片迁移失败', err))

  const params = new URLSearchParams(location.search)
  const view = params.get('view')
  if (view) activateView(view)

  let shownDay = todayKey()
  const checkDay = () => {
    const now = todayKey()
    if (now === shownDay) return
    const previous = shownDay
    shownDay = now
    projectSettingsView(false)
    if (viewDate === previous || viewDate > now) viewDate = now
    if ($('weightDate').value === previous) $('weightDate').value = now
    void settingDrafts.pump()
    renderToday()
    renderWeight()
    renderStats()
    renderSettings()
  }
  setInterval(checkDay, 60000)
  document.addEventListener('visibilitychange', () => { if (!document.hidden) checkDay() })
  window.addEventListener('focus', checkDay)
}

/* 启动兜底：任何异常都显示在页面上，不留下一个看不出来的空白窗口 */
function showFatal(err) {
  const msg = (err && (err.stack || err.message)) || String(err)
  try {
    const box = document.getElementById('toast') || document.body
    box.innerHTML = ''
    const panel = document.createElement('pre')
    panel.style.cssText =
      'position:fixed;inset:0;margin:0;padding:24px;overflow:auto;background:#fff;color:#b00020;' +
      'font:13px/1.6 ui-monospace,Consolas,monospace;white-space:pre-wrap;z-index:99999'
    panel.textContent = 'Lean 启动失败\n\n' + msg
    box.appendChild(panel)
  } catch {
    document.body.textContent = 'Lean 启动失败：' + msg
  }
}

if (typeof window.addEventListener === 'function') {
  // 启动阶段的异常才值得整页报错；跑起来之后出错只记日志，别把界面盖掉
  window.addEventListener('error', (e) => {
    if (!bootOk) return showFatal(e.error || e.message)
    console.error('[Lean] 运行时错误', e.error || e.message)
  })
  window.addEventListener('unhandledrejection', (e) => {
    if (!bootOk) return showFatal(e.reason)
    console.error('[Lean] 未处理的 Promise 拒绝', e.reason)
  })
}

boot().catch(showFatal)
