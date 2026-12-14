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
let editingId = null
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
  const d = new Date()
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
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

function toast(msg, opts) {
  const el = $('toast')
  const act = (opts && opts.action) || null
  el.innerHTML = `<span class="toast-msg">${escapeHtml(msg)}</span>` + (act ? '<button class="toast-act">撤销</button>' : '')
  el.classList.add('on')
  clearTimeout(el._t)
  let undone = false
  if (act) {
    el.querySelector('.toast-act').onclick = () => {
      if (undone) return
      undone = true
      el.classList.remove('on')
      clearTimeout(el._t)
      act.run()
    }
  }
  el._t = setTimeout(() => el.classList.remove('on'), act ? 6000 : 1600)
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
    note.textContent = '未选文件夹时，每次备份可自行选择保存位置'
  }
}

function defaultMeal() {
  const h = new Date().getHours()
  if (h < 10) return 'breakfast'
  if (h < 15) return 'lunch'
  if (h < 21) return 'dinner'
  return 'snack'
}

/* ---------------- profile / targets ---------------- */

function latestWeight() {
  const today = todayKey()
  let latest = null
  for (const w of state.weights) {
    if (w.date <= today && Number(w.kg) > 0 && (!latest || w.date >= latest.date)) latest = w
  }
  return latest ? Number(latest.kg) : null
}

function bodyWeight() { return latestWeight() ?? 70 }

function bmr() {
  const p = state.profile
  const base = 10 * bodyWeight() + 6.25 * p.height - 5 * window.leanBirthday.age(p)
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
function rememberGoals() {
  return bootOk && !restoring && !window.lean.reloaded && window.LeanGoals.remember(state, todayKey(), currentGoal())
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
    el.textContent = `已保存 ${pad(d.getHours())}:${pad(d.getMinutes())}`
  }
  el.disabled = kind !== 'error'
  el.classList.toggle('err', kind === 'error')
  el.title = kind === 'error' ? '数据还没写进磁盘，点一下重试' : ''
}

/** 存盘前统一盖上当前结构版本号，老版本数据会被 migrateData 先补成新结构 */
function snapshotForSave() {
  rememberGoals()
  return { ...state, profile: { ...state.profile, age: window.leanBirthday.age(state.profile) }, version: DATA_VERSION }
}

function save() {
  rememberGoals() // 不能等到防抖定时器触发，午夜前最后一次更改可能晚于零点落盘。
  setSaveStatus('saving')
  clearTimeout(saveTimer)
  saveTimer = setTimeout(() => { saveNow(true) }, 150)
}

async function saveNow(silent) {
  clearTimeout(saveTimer)
  try {
    await window.lean.saveData(snapshotForSave())
    setSaveStatus('saved')
    if (!silent) toast('已保存')
    return true
  } catch (err) {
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
  return Math.floor(parseDay(key) / 864e5) % TIPS.length
}

/** 每天按日期挑一条；用户手动「换一条」后记进 state.tipByDate，回看这天仍是换过的那条 */
function renderTip() {
  if (typeof TIPS === 'undefined' || !TIPS.length) return
  const key = viewDate
  const saved = state.tipByDate && state.tipByDate[key]
  const idx = Number.isInteger(saved) ? saved : defaultTipIndex(key)
  $('tipText').textContent = TIPS[(idx + TIPS.length) % TIPS.length]
}

function renderToday() {
  const key = viewDate
  const dateText = labelOf(key)
  $('dateLabel').textContent = key.slice(0, 4) === todayKey().slice(0, 4) ? dateText.replace(/^\d{4}年/, '') : dateText
  $('dateLabel').setAttribute('aria-label', dateText)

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
  renderMealList(list)
  renderExerciseList(key)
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
      state.meals.push({ ...m, id: uid(), date: viewDate, meal: defaultMeal() })
      save()
      renderToday()
      toast(`又记了一次 ${m.name}`)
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

function favItem(name) {
  name = foodName(name)
  const own = state.customFoods.find(f => f.n === name)
  return own ? { ...own, custom: true } : foods.find(f => f.n === name) || null
}

function isFav(name) {
  return (state.favorites || []).some(n => foodName(n) === foodName(name))
}

function toggleFav(name) {
  if (!Array.isArray(state.favorites)) state.favorites = []
  const i = state.favorites.findIndex(n => foodName(n) === foodName(name))
  if (i >= 0) state.favorites = state.favorites.filter(n => foodName(n) !== foodName(name))
  else state.favorites.push(name)
  save()
  renderFavs()
  renderFavList()
  toast(i >= 0 ? `已取消常吃 ${name}` : `已加入常吃 ${name}`)
}

function addFavQuick(name) {
  const f = favItem(name)
  if (!f) { toast(`${name} 已经不在食物库里了`); return }
  const qty = f.custom || f.per ? 1 : (f.g || 100)
  addFoodEntry(f, qty, defaultMeal())
  renderToday()
  renderStats()
  toast(`已加 ${name}${f.custom ? ' 1份' : f.per ? ` 1${f.u || '份'}` : ` ${qty}g`}`)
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
    b.textContent = n + (f.custom ? ' · 1份' : f.per ? ` · 1${f.u || '份'}` : ` · ${f.g || 100}g`)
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
    row.innerHTML = `<span class="fn">${escapeHtml(n)}</span><span class="fm">${meta}</span><button class="del" title="移出常吃">×</button>`
    row.querySelector('.del').onclick = () => toggleFav(n)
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

function closeQuantityOptions(restoreFocus = false) {
  const active = document.querySelector('#mealList .qty-toggle[aria-expanded="true"]')
  if (!active) return false
  active.setAttribute('aria-expanded', 'false')
  active.nextElementSibling.hidden = true
  if (restoreFocus) active.focus()
  return true
}

document.addEventListener('click', event => {
  if (!event.target.closest('.qty-toggle')) closeQuantityOptions()
}, true)
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && closeQuantityOptions(true)) event.preventDefault()
}, true)

function renderMealList(list) {
  const box = $('mealList')
  $('mealHead').style.display = list.length ? '' : 'none'
  box.innerHTML = ''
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
    const items = list.filter((m) => m.meal === key)
    if (!items.length) continue
    const sum = totalsOf(items)
    const group = document.createElement('div')
    group.className = 'meal-group'

    const title = document.createElement('div')
    title.className = 'meal-title'
    title.innerHTML = `<span>${MEAL_LABELS[key]}</span><b>${fmt(sum.kcal)} kcal</b>`
    group.appendChild(title)

    for (const m of items) {
      const row = document.createElement('div')
      row.className = 'entry'
      row.innerHTML = `
        <span class="name" title="点击修改名称和热量">${escapeHtml(m.name)}<img class="shot" alt="附图"></span>
        <button type="button" class="qty-toggle" aria-expanded="false"><span>${escapeHtml(amountLabel(m) || '×1份')}</span></button>
        <div class="qty-options" role="group" aria-label="调整用量" hidden>
          ${m.servings > 0 ? '<button class="qty-step">自定义</button>' : '<button class="qty-step">编辑</button>'}
          ${m.servings > 1 ? '<button class="qty-adj minus-one" title="只删掉其中一份">−1份</button>' : ''}${(m.servings > 0 || !(m.grams > 0)) ? '<button class="qty-adj plus-one" title="再加一份">+1份</button>' : ''}${m.servings > 0 ? '<button class="qty-adj times-two" title="份数翻倍，热量和营养素一起翻倍">×2</button><button class="qty-adj div-two" title="份数减半，热量和营养素一起减半">÷2</button>' : ''}
        </div>
        <span class="num">${fmt(m.kcal)}</span>
        <span class="num c">${round1(m.carbs || 0)}</span>
        <span class="num f">${round1(m.fat || 0)}</span>
        <span class="num p">${round1(m.protein)}</span>
        <button class="del" title="删除整条">×</button>`
      const shotEl = row.querySelector('.shot')
      if (m.photo) {
        shotEl.title = '点击看大图'
        shotEl.onclick = (ev) => { ev.stopPropagation(); openLightbox(m.photo) }
        attachShotIcon(shotEl, m.photo)
      } else shotEl.remove()
      row.querySelector('.name').onclick = () => openEdit(m)
      const qtyEl = row.querySelector('.qty-step')
      const toggle = row.querySelector('.qty-toggle')
      const options = row.querySelector('.qty-options')
      toggle.onclick = () => {
        const opening = options.hidden
        closeQuantityOptions()
        if (opening) {
          toggle.setAttribute('aria-expanded', 'true')
          options.hidden = false
          options.scrollIntoView({ block: 'nearest' })
        }
      }
      qtyEl.onclick = () => m.servings > 0 ? editServings(m) : openEdit(m)
      const minusEl = row.querySelector('.minus-one')
      if (minusEl) minusEl.onclick = (ev) => { ev.stopPropagation(); stepServings(m, -1) }
      const plusEl = row.querySelector('.plus-one')
      if (plusEl) plusEl.onclick = (ev) => { ev.stopPropagation(); stepServings(m, 1) }
      const x2El = row.querySelector('.times-two')
      if (x2El) x2El.onclick = (ev) => { ev.stopPropagation(); stepServings(m, 0, 2) }
      const d2El = row.querySelector('.div-two')
      if (d2El) d2El.onclick = (ev) => { ev.stopPropagation(); stepServings(m, 0, 0.5) }
      row.querySelector('.del').onclick = () => {
        const backup = state.meals.slice()
        state.meals = state.meals.filter((x) => x.id !== m.id)
        dropPhoto(m.photo)
        save()
        renderToday()
        renderStats()
        toast(`已删除「${m.name}」`, {
          action: {
            run: () => {
              keepPhoto(m.photo)
              state.meals = backup
              save()
              renderToday()
              renderStats()
            }
          }
        })
      }
      group.appendChild(row)
    }
    box.appendChild(group)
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
    row.querySelector('.del').onclick = () => {
      const backup = state.exercises.slice()
      state.exercises = state.exercises.filter((x) => x.id !== e.id)
      dropPhoto(e.photo)
      save()
      renderToday()
      renderStats()
      toast(`已删除「${e.name}」`, {
        action: {
          run: () => {
            keepPhoto(e.photo)
            state.exercises = backup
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
  const d = new Date(ts)
  const t = new Date()
  if (d.toDateString() === t.toDateString()) return '今天'
  const y = new Date(t.getTime() - 86400000)
  if (d.toDateString() === y.toDateString()) return '昨天'
  return `${d.getMonth() + 1}月${d.getDate()}日`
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
    el.querySelector('.del').onclick = () => {
      state.feed = state.feed.filter((x) => x.id !== p.id)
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
}

function compressImage(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onerror = reject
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
      img.onerror = reject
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
    if (delBtn) delBtn.onclick = () => {
      const backup = state.weights.slice()
      state.weights = state.weights.filter((x) => x.date !== w.date)
      save()
      renderWeight()
      renderStats()
      renderToday()
      renderSettings()
      toast(`已删除 ${labelOf(w.date)} 的体重`, {
        action: {
          run: () => {
            state.weights = backup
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
  $('sAge').value = window.leanBirthday.render(p)
  $('sHeight').value = p.height
  $('sActivity').value = String(p.activity)
  window.leanPicker?.refresh()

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
      <span class="fm">${f.k} kcal · 碳 ${f.c || 0} · 脂 ${f.f || 0} · 蛋 ${f.p}</span>
      <button class="del" title="删除">×</button>`
    if (f.photo) {
      const im = row.querySelector('img.shot')
      attachShotIcon(im, f.photo)
      im.onclick = (e) => { e.stopPropagation(); openLightbox(f.photo) }
    }
    row.querySelector('.del').onclick = (e) => {
      e.stopPropagation()
      dropPhoto(f.photo)
      state.customFoods = state.customFoods.filter((x) => x.id !== f.id)
      save()
      renderCustomFoods()
      toast(`已删除 ${f.n}`)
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
  const n = $('cfName').value.trim()
  const k = Number($('cfK').value)
  if (!n) return toast('先填名称')
  if (!Number.isFinite(k) || k < 0 || $('cfK').value === '') return toast('热量要填数字')
  const m = cfMacros()
  const prev = editingCustomFood || null
  const data = {
    id: prev ? prev.id : uid(),
    n,
    k: m.kcal,
    c: m.c,
    f: m.f,
    p: m.p,
    // 自建食物按「份」记：默认一份 = 录入时的克重，改克重也不影响已记过的餐
    g: Math.max(1, Math.round(Number($('cfGrams').value) || 0)) || (prev && prev.g ? prev.g : 100),
    uses: prev ? prev.uses || 0 : 0,
    // 带张图存着，以后能对着看这个食物长什么样
    photo: draftPhotos[0] || ''
  }
  if (editingCustomFood) {
    const i = state.customFoods.findIndex((x) => x.id === editingCustomFood.id)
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
  toast(editingCustomFood ? '已更新' : `已添加 ${n}`)
  editingCustomFood = null
}

function deleteCustomFood() {
  if (!editingCustomFood) return
  const n = editingCustomFood.n
  state.customFoods = state.customFoods.filter((x) => x.id !== editingCustomFood.id)
  dropPhoto(editingCustomFood.photo)
  save()
  $('cfModal').classList.remove('on')
  renderCustomFoods()
  editingCustomFood = null
  toast(`已删除 ${n}`)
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
      state.customExercises = state.customExercises.filter((x) => x.id !== e.id)
      save()
      renderCustomExercises()
      toast(`已删除 ${e.n}`)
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
}

function saveCustomExDef() {
  const n = $('ceName').value.trim()
  if (!n) return toast('先填运动名称')
  const unitMode = $('ceMode').querySelector('button.on').dataset.mode === 'unit'
  const prev = editingCustomEx || null
  const keepId = (extra) => ({ id: prev ? prev.id : uid(), n, ...extra })
  let data
  if (unitMode) {
    const per = Math.max(1, Number($('cePer').value) || 10)
    const kcalPerRaw = $('ceKcalPer').value.trim()
    const unit = ($('ceUnit').value || '').trim() || '次'
    // 编辑时把「消耗」清空 = 不改原来那次换算，保留旧值而不是报错
    const kcalPer = kcalPerRaw === '' && prev && isUnitEx(prev) ? prev.kcalPer : Number(kcalPerRaw)
    if (!Number.isFinite(kcalPer) || kcalPer <= 0) return toast('填一下每多少个单位消耗多少大卡')
    data = keepId({ per, kcalPer, unit })
  } else {
    const perHourRaw = $('ceKcalH').value.trim()
    const keptHour = prev && !isUnitEx(prev) ? prev.kcalPerHour : NaN
    const perHour = perHourRaw === '' ? keptHour : Number(perHourRaw)
    if (!Number.isFinite(perHour) || perHour <= 0) return toast('填一下每小时消耗')
    data = keepId({ kcalPerHour: Math.round(perHour) })
  }
  if (editingCustomEx) {
    const i = state.customExercises.findIndex((x) => x.id === editingCustomEx.id)
    if (i >= 0) state.customExercises[i] = data
  } else {
    const dup = state.customExercises.find((x) => x.n === n)
    if (dup) state.customExercises[state.customExercises.indexOf(dup)] = { ...data, id: dup.id }
    else state.customExercises.push(data)
  }
  save()
  $('ceModal').classList.remove('on')
  renderCustomExercises()
  toast(editingCustomEx ? '已更新' : `已添加 ${n}`)
  editingCustomEx = null
}

function deleteCustomEx() {
  if (!editingCustomEx) return
  const n = editingCustomEx.n
  state.customExercises = state.customExercises.filter((x) => x.id !== editingCustomEx.id)
  save()
  $('ceModal').classList.remove('on')
  renderCustomExercises()
  editingCustomEx = null
  toast(`已删除 ${n}`)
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
const DRAFT_KEY = 'lean.foodDraft.v1'
const DRAFT_FIELDS = ['mName', 'mKcal', 'mCarbs', 'mFat', 'mProtein']

/** 把搜索词和手填表单当前内容存成草稿（只存内存，不写数据文件） */
function saveDraft() {
  if (editingId) return // 编辑已有记录时不存草稿，避免下次新建时串味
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
  editingId = null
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
}

function openEdit(m) {
  openModal()
  editingId = m.id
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
  $('saveManual').textContent = '保存修改'
}

/**
 * 点遮罩关闭弹窗：必须「按下」和「抬起」都落在遮罩上才关。
 * 防止在输入框里按下、拖到外面松开（比如选文字）时误关。
 */
// Android IMEs can dispatch Enter/Escape while accepting or cancelling a
// candidate. It is the IME's keystroke, not an instruction to save or leave.
function composingKey(e) { return e.isComposing || e.keyCode === 229 }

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
  if (editingId || inDetail) clearDraft()
  else saveDraft()
  editingId = null
  selectedFood = null
  $('modal').classList.remove('on')
}

/** 最近吃过的食物名字 → 最近一次吃的时间。记录越久越有用，避免每次都重新搜 */
function recentFoodMap() {
  const map = new Map()
  for (const m of state.meals) {
    const t = m.ts || 0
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
      <span class="r-k">${f.k} kcal · 碳 ${f.c || 0} · 脂 ${f.f || 0} · 蛋 ${f.p} ${per}</span>`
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
    $('dPer').textContent = `我的食物 · 每份${gramNote}：${f.k} kcal，碳水 ${f.c || 0} g，脂肪 ${f.f || 0} g，蛋白质 ${f.p} g`
    $('dUnit').textContent = '份'
    $('dGrams').step = '0.01'
    $('dGrams').value = 1
  } else if (f.per) {
    const gramNote = f.g > 0 ? `（约 ${f.g} g）` : ''
    $('dPer').innerHTML = `每 1${f.u || '份'}${gramNote}：${f.k} kcal，碳水 ${f.c || 0} g，脂肪 ${f.f || 0} g，蛋白质 ${f.p} g`
      + (f.src ? `<i class="srcline">${escapeHtml(f.src)}</i>` : '')
    $('dUnit').textContent = f.u || '份'
    $('dGrams').step = '0.01'
    $('dGrams').value = 1
  } else {
    $('dPer').innerHTML = `每 100g：${f.k} kcal，碳水 ${f.c || 0} g，脂肪 ${f.f || 0} g，蛋白质 ${f.p} g`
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
  $('dProtein').textContent = `${round1(selectedFood.p * ratio)} g`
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

  // 同一天、同一餐、同名、同计量方式 → 合并成一条，份数/克数累加。
  // 不同计量方式（一份 vs 100g）不合并，避免 ×2份 和 200g 混在一起算错。
  const same = state.meals.find(
    (m) =>
      m.date === viewDate &&
      m.meal === entryMeal &&
      m.name === f.n &&
      (m.servings > 0) === (newServings > 0)
  )
  if (same) {
    if (same.servings > 0) same.servings = round2(same.servings + newServings)
    if (same.grams > 0 && newGrams > 0) same.grams = same.grams + newGrams
    same.kcal += f.k * ratio
    same.carbs = (same.carbs || 0) + (f.c || 0) * ratio
    same.fat = (same.fat || 0) + (f.f || 0) * ratio
    same.protein = same.protein + f.p * ratio
    same.ts = Date.now()
    save()
    return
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
    kcal: f.k * ratio,
    carbs: (f.c || 0) * ratio,
    fat: (f.f || 0) * ratio,
    protein: f.p * ratio
  })
  save()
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
  const before = {
    servings: m.servings, grams: m.grams, kcal: m.kcal,
    carbs: m.carbs, fat: m.fat, protein: m.protein
  }
  const k = next / base
  m.servings = next
  if (m.grams > 0) m.grams = Math.max(1, Math.round(m.grams * k))
  m.kcal = m.kcal * k
  m.carbs = (m.carbs || 0) * k
  m.fat = (m.fat || 0) * k
  m.protein = m.protein * k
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
          Object.assign(m, before)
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
      m.kcal = m.kcal * k
      m.carbs = (m.carbs || 0) * k
      m.fat = (m.fat || 0) * k
      m.protein = m.protein * k
      save()
      renderToday()
      renderStats()
      toast(`「${m.name}」已改成 ×${m.servings}份`)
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
    $('dGrams').scrollIntoView({block:'nearest'})
    return
  }
  addFoodEntry(food, q)
  // 已经记下来了，搜索词就不该再留着；只有「没选就关掉」才恢复
  $('foodSearch').value = ''
  clearDraft()
  closeModal()
  renderToday()
  renderStats()
  toast(`已记录 ${food.n}`)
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
  const amount = Math.max(1, Number($('eDur').value) || (unitMode ? selectedEx.per : 60))
  if (resetKcal) {
    $('eKcal').value = unitMode
      ? Math.round((selectedEx.kcalPer / selectedEx.per) * amount)
      : Math.round((kcalPerHour(selectedEx) * amount) / 60)
  }
  const kcal = Math.max(0, Number($('eKcal').value) || 0)
  $('eCredit').textContent = creditText(viewDate, kcal, true)
  $('ePerHour').textContent = unitMode
    ? `${round1(kcal / amount)} kcal`
    : `${fmt(kcalPerHour(selectedEx))} kcal/小时`
}

function confirmEx() {
  if (!selectedEx) return
  const unitMode = isUnitEx(selectedEx)
  const amount = Math.max(1, Number($('eDur').value) || (unitMode ? selectedEx.per : 60))
  const kcal = Math.max(0, Number($('eKcal').value) || 0)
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
  toast(`已记录 ${rec.name}`)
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
  const item = { id: uid(), n: clean, per, kcalPer, unit }
  const existing = state.customExercises.find((e) => e.n === clean)
  if (existing) Object.assign(existing, item)
  else state.customExercises.push(item)
}

/* ---------------- bindings ---------------- */

function activateView(name) {
  document.querySelector('main').scrollTop = 0
  if (name !== 'weight' && !$('goalForm').hidden) editWeightGoal(false)
  closeModal()
  closeExModal()
  document.querySelectorAll('.nav button').forEach((b) => b.classList.toggle('active', b.dataset.view === name))
  document.querySelectorAll('.view').forEach((v) => v.classList.toggle('active', v.id === `view-${name}`))
  if (name === 'feed') renderFeed()
  if (name === 'stats') renderStats()
  if (name === 'weight') renderWeight()
  if (name === 'settings') renderSettings()
}

function bind() {
  const groupButtons = document.querySelectorAll('.settings-nav button')
  const groups = document.querySelectorAll('.settings-group')
  groupButtons.forEach(button => {
    button.onclick = () => {
      groupButtons.forEach(b => b.setAttribute('aria-pressed', String(b === button)))
      groups.forEach((group, i) => { group.hidden = i !== Number(button.dataset.group) })
    }
  })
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
    if (composingKey(e)) return
    if (e.key === 'Escape' && ($('lightbox').style.display === 'flex' || document.querySelector('.modal.on'))) {
      e.preventDefault()
      // Dismiss just the topmost overlay, exactly like Android Back.
      window.leanBack?.()
      return
    }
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
    }
  })

  $('foodSearch').oninput = (e) => { renderResults(e.target.value); saveDraft() }
  $('foodSearch').onkeydown = (e) => {
    if (composingKey(e)) return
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
    if (composingKey(event)) return
    if (event.key === 'Escape') { event.stopPropagation(); editWeightGoal(false) }
  }
  $('goalForm').onsubmit = (event) => {
    event.preventDefault()
    const target = $('planTarget').valueAsNumber
    state.profile.targetWeight = Number.isFinite(target) ? round2(target) : null
    state.profile.deficit = $('planDeficit').valueAsNumber
    editWeightGoal(false)
    renderWeightGoal()
    afterProfileChange()
  }
  $('favToggle').onclick = () => {
    if (!selectedFood) return
    toggleFav(selectedFood.n)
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
  }

  $('saveManual').onclick = () => {
    const name = $('mName').value.trim()
    const kcal = Number($('mKcal').value)
    if (!name || !Number.isFinite(kcal) || kcal <= 0) return toast('名称和热量都要填')
    // 修改已有记录时，留空的营养素输入框保留原值，不写成 0
    const edited = editingId ? state.meals.find((x) => x.id === editingId) : null
    const pick = (id, fallback) => {
      const raw = $(id).value.trim()
      return raw === '' ? fallback : (Number(raw) || 0)
    }
    const origin = (id, fallback) => {
      const v = Number($(id).dataset.origin)
      return Number.isFinite(v) ? v : fallback
    }
    const carbs = pick('mCarbs', edited ? origin('mCarbs', edited.carbs) : 0)
    const fat = pick('mFat', edited ? origin('mFat', edited.fat) : 0)
    const protein = pick('mProtein', edited ? origin('mProtein', edited.protein) : 0)
    const meal = mealValue($('mMeal'))

    if (edited) {
      const prevKcal = origin('mKcal', edited.kcal)
      if (edited.servings > 0 && prevKcal > 0) {
        edited.servings = Math.max(0.01, round2(edited.servings * kcal / prevKcal))
      }
      if (edited.grams > 0 && prevKcal > 0) {
        edited.grams = Math.max(1, Math.round((edited.grams * kcal) / prevKcal))
      }
      Object.assign(edited, { name, kcal, carbs, fat, protein, meal, photo: draftPhotos[0] || '' })
      cleanupRemovedOriginals()
      toast('已保存修改')
    } else {
      state.meals.push({ id: uid(), date: viewDate, meal, name, grams: 0, servings: 0, kcal, carbs, fat, protein, photo: draftPhotos[0] || '' })
      // 记成功就清掉草稿，下次开弹窗是干净的。
      // 注意顺序：必须先清空输入框再 closeModal()，否则 closeModal 里的
      // saveDraft() 会把还没清空的表单又存回草稿，出现「记完内容还在」。
      clearDraft()
      for (const id of DRAFT_FIELDS) $(id).value = ''
      resetPhotos('m')
      rememberFood(name, kcal, carbs, fat, protein)
      toast(`已记录 ${name}`)
    }
    editingId = null
    save()
    closeModal()
    renderToday()
    renderStats()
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
      if (tab === 'custom') updateCustomExCalc()
    }
  })

  $('exSearch').oninput = (e) => renderExResults(e.target.value)
  $('exSearch').onkeydown = (e) => {
    if (composingKey(e)) return
    if (e.key === 'Enter') {
      const first = $('exResults').querySelector('.result')
      if (first) first.click()
    }
  }
  $('eDur').oninput = () => updateExCalc(true)
  $('eKcal').oninput = () => updateExCalc(false)
  initPhotoUI()
  // 清掉没有任何记录引用的旧图片，避免 images 目录无限长大
  setTimeout(() => {
    const used = []
    for (const m of state.meals) if (m.photo) used.push(m.photo)
    for (const e of state.exercises) if (e.photo) used.push(e.photo)
    for (const f of state.customFoods) if (f.photo) used.push(f.photo)
    for (const p of state.feed || []) if (p.img && !String(p.img).startsWith('data:')) used.push(p.img)
    window.lean.collectImages(used).catch(() => {})
  }, 1500)
  $('confirmEx').onclick = confirmEx
  $('backToEx').onclick = () => {
    $('paneExDetail').style.display = 'none'
    $('paneExLib').style.display = ''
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
    if (exMode() === 'unit') {
      const per = Math.max(1, Number($('ePer').value) || 10)
      const kcalPer = Number($('eKcalPer').value)
      const unit = $('eUnit').value.trim() || '次'
      const qty = Math.max(1, Number($('eQty').value) || per)
      if (!Number.isFinite(kcalPer) || kcalPer <= 0) return toast('填一下每多少个单位消耗多少大卡')
      const kcal = Math.round((kcalPer / per) * qty)
      state.exercises.push({ id: uid(), date: viewDate, name, qty, unit, kcal, photo: draftPhotos[0] || '' })
      rememberUnitExercise(name, per, kcalPer, unit)
      save()
      closeExModal()
      renderToday()
      renderStats()
      return toast(`已记录 ${name}`)
    }
    const perHour = Number($('eKcalH').value)
    const minutes = Math.max(1, Number($('eMinutes').value) || 60)
    if (!Number.isFinite(perHour) || perHour <= 0) return toast('名称和每小时热量都要填')
    const kcal = Math.round((perHour * minutes) / 60)
    state.exercises.push({ id: uid(), date: viewDate, name, minutes, unit: '分钟', kcal, photo: draftPhotos[0] || '' })
    rememberExercise(name, perHour)
    save()
    closeExModal()
    renderToday()
    renderStats()
    toast(`已记录 ${name}`)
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
    else state.weights.push({ date: key, kg: round2(kg) })
    save()
    renderWeight()
    renderStats()
    renderToday()
    renderSettings()
    toast(`已记录 ${labelOf(key)} 的体重`)
  }

  $('newPost').onclick = openPost
  $('postClose').onclick = () => $('postModal').classList.remove('on')
  $('postFile').onchange = async (e) => {
    const f = e.target.files && e.target.files[0]
    if (!f) return
    try { postImg = await compressImage(f) } catch (e) { return toast('无法读取这张图片') }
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
        id: 'p' + Date.now(),
        ts: Date.now(),
        text,
        img: imgFile,
        kg: latestKg(),
      })
      postImg = null
      $('postModal').classList.remove('on')
      save()
      renderFeed()
      toast('已发布')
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
  $('weightInput').onkeydown = (e) => { if (!composingKey(e) && e.key === 'Enter') $('saveWeight').click() }

  // settings
  const p = () => state.profile
  $('sSex').onchange = () => { p().sex = $('sSex').value; afterProfileChange() }
  $('sBirthday').onclick = () => window.leanBirthday.show(p(), key => {
    // Explicit null distinguishes a cleared date from a new phone with default settings.
    p().birthday = key
    afterProfileChange()
  })
  $('sAge').onchange = () => {
    if ($('sAge').disabled) return
    p().age = Number($('sAge').value) || 25
    afterProfileChange()
  }
  $('sHeight').onchange = () => { p().height = Number($('sHeight').value) || 175; afterProfileChange() }
  $('sActivity').onchange = () => { p().activity = Number($('sActivity').value); afterProfileChange() }
  $('sTdee').onchange = () => {
    const v = Number($('sTdee').value)
    p().tdeeOverride = v > 0 && Math.abs(v - autoTdee()) > 0.5 ? Math.round(v) : null
    afterProfileChange()
  }
  $('sDeficit').onchange = () => { p().deficit = Math.round(Number($('sDeficit').value) || 0); afterProfileChange() }
  $('sCredit').onchange = () => {
    const v = Number($('sCredit').value)
    p().exerciseCredit = Number.isFinite(v) && v >= 0 && v <= 1 ? v : 0.8
    afterProfileChange()
  }
  $('sProTarget').onchange = () => {
    const v = Number($('sProTarget').value)
    p().proTarget = v > 0 ? Math.round(v) : null
    afterProfileChange()
  }
  $('sCarbTarget').onchange = () => { p().carbTarget = Math.max(0, Number($('sCarbTarget').value) || 0); afterProfileChange() }
  $('sCarbRange').onchange = () => { p().carbRange = Math.max(0, Number($('sCarbRange').value) || 0); afterProfileChange() }
  $('sKcalFloat').onchange = () => { p().kcalFuzz = Math.max(0, Number($('sKcalFloat').value) || 0); afterProfileChange() }
  $('calPrev').onclick = () => shiftCalMonth(-1)
  $('calNext').onclick = () => shiftCalMonth(1)
  $('calLow').onchange = () => {
    const v = Math.min(100, Math.max(0, Math.round(Number($('calLow').value) || 0)))
    $('calLow').value = v
    p().kcalLow = v
    renderStats()
    renderSettings()
    saveNow()
  }
  $('sTargetWeight').onchange = () => {
    const v = Number($('sTargetWeight').value)
    p().targetWeight = v > 0 ? round1(v) : null
    afterProfileChange()
  }
  $('resetAuto').onclick = () => {
    p().tdeeOverride = null
    p().proTarget = null
    p().deficit = 500
    afterProfileChange()
    toast('已按公式重算')
  }

  $('openData').onclick = async () => {
    const path = await window.lean.dataPath()
    toast(path)
  }

  $('exportCsv').onclick = async () => {
    let file
    try { file = await window.lean.exportCsv(buildCsv(), `lean-${todayKey()}.csv`) } catch (e) { return toast(e.message) }
    toast(file ? `已导出到 ${file}` : '已取消导出')
  }

  // 备份到云盘
  $('chooseBackupDir').onclick = async () => {
    if (typeof window.lean.chooseBackupDir !== 'function') return toast('这个版本还没有备份功能')
    const r = await window.lean.chooseBackupDir()
    if (r.canceled) return toast('已取消')
    if (!r.ok) return toast(r.error || '选择失败')
    toast(`已选好文件夹，可以备份或恢复`)
    refreshBackupInfo()
  }

  $('backupNow').onclick = async () => {
    if (typeof window.lean.backupNow !== 'function') return toast('这个版本还没有备份功能')
    if (!await saveNow(true)) return
    $('backupNow').disabled = true
    const r = await window.lean.backupNow()
    $('backupNow').disabled = false
    if (r.canceled) return toast('已取消')
    toast(r.ok ? '备份已保存' : r.error || '备份失败')
    refreshBackupInfo()
  }

  $('restoreBackup').onclick = openBackups

  // 小输入弹窗（改份数）
  $('promptOk').onclick = submitPrompt
  $('promptClose').onclick = closePrompt
  $('promptCancel').onclick = closePrompt
  dismissOnBackdrop($('promptModal'), closePrompt)
  $('promptInput').onkeydown = (e) => {
    if (composingKey(e)) return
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
  $('toast').classList.remove('on')
  $('restoreHeading').textContent = bootOk ? '合并备份' : '从备份恢复'
  $('restoreHint').textContent = bootOk
    ? '只补入缺少的记录。同一条记录有冲突时，以手机为准。'
    : '当前记录无法读取。将保留原文件并从备份恢复。'
  $('restoreError').hidden = true
  const list = $('restoreList')
  list.replaceChildren()
  $('restoreModal').classList.add('on')
  $('closeRestore').onclick = () => $('restoreModal').classList.remove('on')
  $('pickRestore').onclick = async () => {
    let file
    if (inspecting || restoring) return
    try { file = await window.lean.pickBackup() } catch (e) { return restoreProblem(e.message) }
    if (file) await restoreFile(file)
  }
  const { files } = await window.lean.listBackups()
  for (const f of files) {
    const row = document.createElement('button')
    row.className = 'restore-row'
    row.textContent = (f.local ? '本地快照 · ' : '文件备份 · ') + f.name
    row.onclick = () => restoreFile(f.path)
    list.appendChild(row)
  }
  if (!files.length) list.textContent = '没有找到备份。可从文件夹打开以前保存的 JSON 文件。'
}

let inspecting = false
let restoring = false
function restoreProblem(message) {
  const note = $('restoreError')
  note.textContent = message || '无法读取备份。请重新选择文件。'
  note.hidden = false
  note.scrollIntoView({ block: 'nearest' })
}
async function restoreFile(file) {
  if (inspecting || restoring || window.lean.reloaded) return
  inspecting = true
  $('restoreError').hidden = true
  try {
    // Flush edited local records before asking the native store to inspect a merge.
    if (bootOk && ($('saveText').textContent === '保存中…' || $('saveText').classList.contains('err')) &&
        !await saveNow(true)) return restoreProblem('当前修改未保存。请先保存，再合并备份。')
    const b = await window.lean.inspectBackup(file)
    if (!b.ok) return restoreProblem(b.error)
    if (b.incomplete) return restoreProblem('备份缺少 ' + b.missing + ' 张附图。请选择完整备份。')
    if (!$('restoreModal').classList.contains('on')) return
    const action = bootOk ? '合并这份备份？' : '从这份备份恢复？'
    const description = bootOk
      ? '保留手机记录，补入缺少的项目。同一条记录、同日体重有冲突时，以手机为准。写入前会保存快照。'
      : '原记录无法读取，不能合并。将保留原文件并从备份恢复。'
    const pictures = b.missing ? '，缺失 ' + b.missing + ' 张' : ''
    if (!confirm(action + '\n备份内有 ' + b.records + ' 条记录、' + b.photos + ' 张附图' + pictures + '。\n' + description)) return
    if (bootOk && !await saveNow(true)) return restoreProblem('当前修改未保存。请先保存，再合并备份。')
    restoring = true
    const res = await window.lean.restoreBackup(file)
    if (!res.ok) return restoreProblem(res.error)
    try { sessionStorage.setItem('lean.result', bootOk ? 'merged' : 'recovered') } catch (_) {}
    location.reload()
  } catch (e) {
    restoreProblem(e.message)
  } finally {
    inspecting = false
    if (!window.lean.reloaded) restoring = false
  }
}

window.prepareLeanClose = async () => {
  if (!bootOk || restoring || window.lean.reloaded) return { ready: true }
  return await saveNow(true) ? { ready: true } : { ready: false, data: snapshotForSave() }
}

function updateCustomExCalc() {
  if (exMode() === 'unit') {
    const per = Math.max(1, Number($('ePer').value) || 10)
    const kcalPer = Number($('eKcalPer').value) || 0
    const qty = Number($('eQty').value) || 0
    const unit = $('eUnit').value.trim() || '次'
    const each = kcalPer / per
    const kcal = Math.round(each * qty)
    $('eUnitHint').textContent = kcalPer > 0
      ? `${per} ${unit} = ${kcalPer} 大卡（每次 ${round1(each)} 大卡）${qty > 0 ? `，${qty} ${unit} 记 ${fmt(kcal)} 大卡` : ''}`
      : '填 10 次 = 3 大卡，再填这次做了 100 次'
    $('eCustomKcal').textContent = `${fmt(kcal)} kcal`
    $('eCustomCredit').textContent = creditText(viewDate, kcal, true)
    return
  }
  const perHour = Number($('eKcalH').value) || 0
  const minutes = Math.max(1, Number($('eMinutes').value) || 60)
  const kcal = Math.round((perHour * minutes) / 60)
  $('eCustomKcal').textContent = `${fmt(kcal)} kcal`
  $('eCustomCredit').textContent = creditText(viewDate, kcal, true)
}

function afterProfileChange() {
  save()
  renderSettings()
  renderToday()
  renderStats()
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
    const s = typeof cell === 'string' && /^[\s]*[=+@-]/.test(cell) ? "'" + cell : String(cell)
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
  for (const key of DATA_ARRAYS) next[key] = Array.isArray(loaded[key]) ? loaded[key] : []

  // v1 只存「热量上限」，换算成目标缺口
  if (next.profile.calTarget) {
    const computed = tdeeFromProfile(next.profile)
    next.profile.deficit = Math.max(0, Math.round(computed - next.profile.calTarget))
    delete next.profile.calTarget
  }

  // v2 → v3：冷知识从全局偏移改成「每天锁定一条」，老偏移并到当天
  if (!next.tipByDate || typeof next.tipByDate !== 'object') next.tipByDate = {}
  if (typeof next.tipOffset === 'number' && next.tipOffset) {
    const d = new Date()
    const key = `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
    if (next.tipByDate[key] === undefined) next.tipByDate[key] = ((next.tipOffset % TIPS.length) + TIPS.length) % TIPS.length
    delete next.tipOffset
  }

  if (from < DATA_VERSION) console.info(`[Lean] 数据从 v${from} 升级到 v${DATA_VERSION}（记录 0 丢失）`)
  return next
}

/** 用某份 profile 算自动消耗（迁移时 state 还没换过来） */
function tdeeFromProfile(p) {
  const weight = latestWeight() ?? 70
  const base = 10 * weight + 6.25 * Number(p.height) - 5 * Number(window.leanBirthday.age(p)) + (p.sex === 'male' ? 5 : -161)
  return Math.round(base * (Number(p.activity) || 1.375))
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
      $('recoverRecords').onclick = openBackups
    }
    return
  }
  const migrated = migrateData(loaded)
  if (migrated) state = migrated

  bind()
  initMealPick()
  renderToday()
  renderWeight()
  renderStats()
  renderSettings()
  setSaveStatus('saved')
  bootOk = true
  if (rememberGoals() && loaded && window.lean.canAutoSaveGoals()) save()
  try {
    const result = sessionStorage.getItem('lean.result')
    sessionStorage.removeItem('lean.result')
    if (result === 'merged') toast('备份已合并，手机记录已保留')
    if (result === 'recovered') toast('已从备份恢复')
  } catch (_) {}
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
    if (viewDate === previous || viewDate > now) viewDate = now
    if ($('weightDate').value === previous) $('weightDate').value = now
    if (rememberGoals() && window.lean.canAutoSaveGoals()) save()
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
    const box = document.body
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
