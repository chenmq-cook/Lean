const { app, BrowserWindow, ipcMain, dialog, shell } = require('electron')
const path = require('path')
const fs = require('fs')

// 测试/截图时用独立的数据目录，避免和正在运行的那一份抢单实例锁
if (app.isPackaged === false && !process.env.LEAN_USER_DATA && !process.env.LEAN_DATA_FILE) {
  const devDir = path.join(app.getPath('appData'), 'Lean-Dev')
  fs.mkdirSync(devDir, { recursive: true })
  app.setPath('userData', devDir)
}
if (process.env.LEAN_USER_DATA) {
  try {
    fs.mkdirSync(process.env.LEAN_USER_DATA, { recursive: true })
    app.setPath('userData', process.env.LEAN_USER_DATA)
  } catch {}
}

const dataFile = () =>
  process.env.LEAN_DATA_FILE || path.join(app.getPath('userData'), 'data.json')

const WINDOWS_APP_ID = 'Lean.Desktop.Journal'
const appIcon = path.join(__dirname, 'assets', 'lean-avocado.ico')

function alignWindowsShortcuts() {
  const roaming = app.getPath('appData')
  const links = [
    path.join(app.getPath('desktop'), 'Lean.lnk'),
    path.join(roaming, 'Microsoft', 'Windows', 'Start Menu', 'Programs', 'Lean', 'Lean.lnk'),
    path.join(roaming, 'Microsoft', 'Internet Explorer', 'Quick Launch', 'User Pinned', 'TaskBar', 'Lean.lnk')
  ]
  for (const link of links) {
    if (!fs.existsSync(link)) continue
    try {
      const current = shell.readShortcutLink(link)
      if (path.resolve(current.target).toLowerCase() !== process.execPath.toLowerCase()) continue
      if (current.appUserModelId === WINDOWS_APP_ID && path.normalize(current.icon || '').toLowerCase() === appIcon.toLowerCase() && current.iconIndex === 0) continue
      shell.writeShortcutLink(link, 'update', { target: current.target, icon: appIcon, iconIndex: 0, appUserModelId: WINDOWS_APP_ID })
    } catch (err) { console.warn('[Lean] 无法更新快捷方式图标', err.message) }
  }
}

const RENDERER_INDEX = path.join(__dirname, 'renderer', 'index.html')
const rendererFile = (...parts) => path.join(__dirname, ...parts)

/**
 * 截图模式：窗口放到屏幕外，跑完一组界面场景截图再退出。
 * 只有设置了 LEAN_SHOT / LEAN_SHOT_DIR 时才会走到这里，正常使用不加载场景表。
 */
function runShots(win) {
  const shot = process.env.LEAN_SHOT
  const shotDir = process.env.LEAN_SHOT_DIR
  const wait = (ms) => new Promise((r) => setTimeout(r, ms))
  const list = (process.env.LEAN_SHOT_LIST || 'today').split(',').filter(Boolean)
  const { shotFor } = require('./main/shot-scenes')

  const grab = async () => {
    try {
      const dbg = win.webContents.debugger
      if (!dbg.isAttached()) dbg.attach('1.3')
      const res = await dbg.sendCommand('Page.captureScreenshot', { format: 'png' })
      return Buffer.from(res.data, 'base64')
    } catch (err) {
      console.error('cdp capture failed:', err.message)
      try {
        return (await win.webContents.capturePage()).toPNG()
      } catch (err2) {
        console.error('capturePage failed:', err2.message)
        return null
      }
    }
  }

  win.webContents.once('did-finish-load', async () => {
    // 截图模式专用：把测试图片塞进页面，方便验证「加图」链路
    if (process.env.LEAN_TEST_IMAGE) {
      try {
        const b64 = fs.readFileSync(process.env.LEAN_TEST_IMAGE).toString('base64')
        await win.webContents.executeJavaScript(
          `window.__testImg = 'data:image/png;base64,${b64}'`
        )
      } catch (err) {
        console.error('test image load failed:', err.message)
      }
      win.webContents.on('console-message', (_e, level, message) => {
        console.log('[renderer]', message)
      })
      // 截图后把页面标记信息一并写出来，方便排查
      setTimeout(async () => {
        try {
          const dbg = await win.webContents.executeJavaScript(
            "document.body.getAttribute('data-dbg') || '(无)'"
          )
          fs.writeFileSync(path.join(shotDir, '_debug.txt'), String(dbg), 'utf8')
        } catch {}
      }, 2200)
    }
    await wait(Number(process.env.LEAN_SHOT_DELAY || 1500))
    if (shotDir) {
      for (const name of list) {
        try {
          await win.webContents.executeJavaScript(shotFor(name))
        } catch (err) {
          console.error('view switch failed:', err.message)
        }
        await wait(650)
        const buf = await grab()
        if (buf) fs.writeFileSync(path.join(shotDir, `${name}.png`), buf)
      }
    } else {
      const buf = await grab()
      if (buf) fs.writeFileSync(shot, buf)
    }
    app.quit()
  })
}

// Restrict only the new GPT IPC routes to this app's top-level page.
// Keep the journal/backup lifecycle and storage schema unchanged.
let gptWindow = null
function wireGPT() {
  const engine = require(path.join(__dirname, 'main', 'gpt.js'))
  const { fileURLToPath } = require('node:url')
  let inDialog = false
  const commands = engine.handlers({
    getWindow: () => gptWindow,
    async exclusiveDialog(fn) {
      if (inDialog || !gptWindow || gptWindow.isDestroyed()) throw Error('busy')
      inDialog = true
      try { return await fn() } finally { inDialog = false }
    }
  })
  for (const [name, fn] of Object.entries({status: commands.gptStatus, run: commands.gptRun, cancel: commands.gptCancel})) {
    ipcMain.handle('lean-gpt:' + name, async (e, arg) => {
      try {
        const wc = gptWindow?.webContents
        if (!wc || wc.isDestroyed() || e.sender !== wc || e.senderFrame !== wc.mainFrame ||
            fileURLToPath(e.senderFrame.url) !== RENDERER_INDEX) return {ok:false}
        return {ok:true,value:await fn(arg)}
      } catch (error) {
        return {ok:false,message:error?.constructor?.name === 'UserError' ? error.message : 'GPT 助手暂不可用，请重试。'}
      }
    })
  }
  app.on('will-quit',() => engine.cancel())
}

function createWindow() {
  const quiet = process.env.LEAN_QUIET === '1'
  const shooting = !!(process.env.LEAN_SHOT_DIR || process.env.LEAN_SHOT)
  const offscreen = shooting || quiet
  const win = new BrowserWindow({
    width: 1160,
    height: 800,
    minWidth: 940,
    minHeight: 660,
    backgroundColor: '#f7f7f8',
    frame: false,
    title: 'Lean',
    icon: appIcon,
    autoHideMenuBar: true,
    show: true,
    x: offscreen ? -4000 : undefined,
    y: offscreen ? -4000 : undefined,
    skipTaskbar: offscreen,
    focusable: !offscreen,
    webPreferences: {
      preload: rendererFile('preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      backgroundThrottling: false
    }
  })

  gptWindow = win
  const cancelGpt = () => require(path.join(__dirname, 'main', 'gpt.js')).cancel()
  win.webContents.setWindowOpenHandler(() => ({ action: 'deny' }))
  win.webContents.on('will-navigate', e => e.preventDefault())
  win.webContents.on('did-start-navigation', cancelGpt)
  win.webContents.on('render-process-gone', cancelGpt)
  win.on('close', cancelGpt)
  win.on('closed', () => { if (gptWindow === win) gptWindow = null })
  win.on('maximize', () => win.webContents.send('win:maxState', true))
  win.on('unmaximize', () => win.webContents.send('win:maxState', false))

  if (process.platform === 'win32' && app.isPackaged) {
    win.setAppDetails({
      appId: WINDOWS_APP_ID,
      appIconPath: appIcon,
      appIconIndex: 0,
      relaunchCommand: '"' + process.execPath + '"',
      relaunchDisplayName: 'Lean'
    })
  }

  // 主进程只负责界面开关；页面里的业务逻辑都在 renderer/app.js
  const view = process.env.LEAN_VIEW
  const modal = process.env.LEAN_MODAL
  const query = {}
  if (view) query.view = view
  if (modal) query.modal = modal
  win.loadFile(RENDERER_INDEX, Object.keys(query).length ? { query } : undefined)

  // 关窗口前先让界面把没写的改动落盘，最多等 1.2 秒
  if (!shooting) {
    let pending = false
    let generation = 0
    win.on('close', async (event) => {
      if (!win.webContents || win.webContents.isDestroyed()) return
      event.preventDefault()
      if (pending) return
      pending = true
      const token = ++generation
      const timeout = setTimeout(() => {
        if (generation !== token || !pending || win.isDestroyed()) return
        generation++
        pending = false
        dialog.showMessageBox(win, { type: 'warning', message: '保存尚未确认，窗口已保留。请稍后重试。' })
      }, 8000)
      try {
        const result = await win.webContents.executeJavaScript('window.prepareLeanClose ? window.prepareLeanClose() : ({ ready: true })')
        if (generation !== token || win.isDestroyed()) return
        clearTimeout(timeout)
        if (result.ready) { win.destroy(); return }
        const choice = await dialog.showMessageBox(win, {
          type: 'warning', message: '最新修改尚未保存',
          detail: '可以留在窗口重试，或将当前记录和附图另存到其他位置。',
          buttons: ['留在窗口重试', '另存副本', '放弃修改并退出'], defaultId: 0, cancelId: 0
        })
        if (choice.response === 2) win.destroy()
        if (choice.response === 1) {
          const dest = await dialog.showSaveDialog(win, { defaultPath: 'Lean-恢复副本.json', filters: [{ name: 'Lean 备份', extensions: ['json'] }] })
          if (!dest.canceled && dest.filePath) {
            if ([dataFile(), dataFile() + '.bak'].some(p => path.resolve(p).toLowerCase() === path.resolve(dest.filePath).toLowerCase())) throw Error('请选择其他文件名保存副本')
            writeBundle(dest.filePath, result.data)
            dialog.showMessageBox(win, { message: '副本已保存，可以继续编辑或退出。' })
          }
        }
      } catch (err) {
        if (!win.isDestroyed()) dialog.showMessageBox(win, { type: 'error', message: '窗口已保留', detail: String(err.message || err) })
      } finally {
        clearTimeout(timeout)
        if (generation === token) pending = false
      }
    })
  }

  if (shooting) runShots(win)
}

let storageMode = 'loading'
class NewerDataVersion extends Error {
  constructor(version) {
    super('数据格式 v' + version + ' 需要更新版本的 Lean')
    this.version = version
  }
}

function checkedData(value) {
  if (Number(value?.version) > 3) throw new NewerDataVersion(value.version)
  if (!value || typeof value !== 'object' || Array.isArray(value) ||
      !['meals', 'weights', 'exercises', 'profile'].some(k => Object.hasOwn(value, k))) throw Error('无法识别记录格式')
  for (const k of ['meals','weights','exercises','feed','customFoods','customExercises']) {
    if (value[k] !== undefined && (!Array.isArray(value[k]) || value[k].some(row => !row || typeof row !== 'object' || Array.isArray(row)))) throw Error('记录格式异常：' + k)
  }
  if (value.favorites !== undefined && !Array.isArray(value.favorites)) throw Error('常吃列表格式异常')
  return value
}

function loadData() {
  const errors = []
  for (const [i, file] of [dataFile(), dataFile() + '.bak'].entries()) {
    try {
      const raw = fs.readFileSync(file)
      const data = checkedData(JSON.parse(raw.toString('utf8')))
      if ((Number(data.version) || 1) < 3) {
        // 以原始字节留档，重复启动不覆盖旧备份。1.3.2 的图片内嵌在 JSON 中。
        try {
          const hash = require('node:crypto').createHash('sha256').update(raw).digest('hex')
          const backup = path.join(path.dirname(file), 'data-before-v3-' + hash + '.json')
          if (!fs.existsSync(backup)) fs.writeFileSync(backup, raw, { flag: 'wx' })
          if (!fs.readFileSync(backup).equals(raw)) throw Error('升级备份校验失败')
        } catch (err) {
          storageMode = 'recovery'
          console.error('升级前备份失败', err.message)
          return { backupFailed: true }
        }
      }
      storageMode = i ? 'fallback' : 'ready'
      return data
    } catch (err) {
      if (err instanceof NewerDataVersion) {
        storageMode = 'upgrade'
        return { upgradeRequired: true, dataVersion: err.version }
      }
      if (err.code === 'ENOENT') continue
      errors.push(err.message)
      if (err.code) break
    }
  }
  storageMode = errors.length ? 'recovery' : 'ready'
  return errors.length ? { recoveryRequired: true } : null
}

function saveData(data, restoring = false) {
  if (storageMode === 'upgrade') throw Error('请先升级 Lean')
  if (!restoring && !['ready', 'fallback'].includes(storageMode)) throw Error('记录处于恢复模式')
  checkedData(data)
  const file = dataFile()
  fs.mkdirSync(path.dirname(file), { recursive: true })
  const tmp = file + '.tmp'
  fs.writeFileSync(tmp, JSON.stringify(data, null, 2), 'utf8')
  try {
    if (storageMode === 'ready' && fs.existsSync(file)) fs.copyFileSync(file, file + '.bak')
  } catch {
    /* 备份尽力而为，坏了还有主文件 */
  }
  fs.renameSync(tmp, file)
  storageMode = 'ready'
  return true
}

const loadJson = (rel) => {
  try {
    return JSON.parse(fs.readFileSync(path.join(__dirname, rel), 'utf8'))
  } catch {
    return []
  }
}

/**
 * 本地自动快照：每天第一次保存数据时，在数据文件旁边留一份副本，
 * 保留最近 30 份。不依赖用户记着点备份，也不依赖网盘开没开。
 */
function autoSnapshot() {
  try {
    const file = dataFile()
    if (!fs.existsSync(file)) return
    const day = new Date()
    const ymd = `${day.getFullYear()}${String(day.getMonth() + 1).padStart(2, '0')}${String(day.getDate()).padStart(2, '0')}`
    const dir = path.join(path.dirname(file), 'auto-backup')
    fs.mkdirSync(dir, { recursive: true })
    const target = path.join(dir, `data-${ymd}.json`)
    if (!fs.existsSync(target)) fs.copyFileSync(file, target)
    // 清理放到最后且每次都跑：即使今天已经有快照，也顺手把过期的删掉
    const list = fs.readdirSync(dir)
      .filter((n) => /^data-\d{8}\.json$/.test(n))
      .sort()
    while (list.length > 30) {
      try { fs.unlinkSync(path.join(dir, list.shift())) } catch { /* 删不掉就算了 */ }
    }
  } catch {
    /* 自动快照失败不能影响正常保存 */
  }
}

ipcMain.handle('data:load', () => loadData())
ipcMain.handle('data:save', (_event, data) => {
  if (storageMode === 'ready') autoSnapshot()
  return saveData(data)
})
ipcMain.handle('foods:load', () => loadJson('data/foods.json'))
ipcMain.handle('exercises:load', () => loadJson('data/exercises.json'))
ipcMain.handle('app:dataPath', () => dataFile())
ipcMain.handle('win:minimize', (event) => { const w = BrowserWindow.fromWebContents(event.sender); if (w) w.minimize() })
ipcMain.handle('win:toggleMaximize', (event) => { const w = BrowserWindow.fromWebContents(event.sender); if (!w) return false; if (w.isMaximized()) w.unmaximize(); else w.maximize(); return w.isMaximized() })
ipcMain.handle('win:close', (event) => { const w = BrowserWindow.fromWebContents(event.sender); if (w) w.close() })
ipcMain.handle('win:isMaximized', (event) => { const w = BrowserWindow.fromWebContents(event.sender); return !!(w && w.isMaximized()) })

// ---- 记录附图：图片单独存文件，data.json 里只记文件名 ----
// 图片就放在数据文件旁边：备份、搬家时数据和图一起走
// 以前是 app.getPath('userData')/images，和实际 data.json 位置不是同一个目录，图会「存了找不到」。
const imagesDir = () => path.join(path.dirname(dataFile()), 'images')
// 老版本把图存在 userData 根下的 images/，升级后检查一次，有就搬过来
function migrateOldImages() {
  try {
    const oldDir = path.join(app.getPath('userData'), 'images')
    const newDir = imagesDir()
    if (path.resolve(oldDir) === path.resolve(newDir)) return 0
    if (!fs.existsSync(oldDir)) return 0
    fs.mkdirSync(newDir, { recursive: true })
    let moved = 0
    for (const f of fs.readdirSync(oldDir)) {
      const src = path.join(oldDir, f)
      const dst = path.join(newDir, f)
      if (!fs.existsSync(dst)) { fs.copyFileSync(src, dst); moved++ }
      fs.unlinkSync(src)
    }
    try { fs.rmdirSync(oldDir) } catch {}
    return moved
  } catch {
    return 0
  }
}

ipcMain.handle('images:add', async (_event, dataUrl) => {
  migrateOldImages()
  const m = new RegExp('^data:image/(png|jpeg|webp);base64,(.+)$').exec(String(dataUrl || ''))
  if (!m) return { ok: false, error: '只支持 png / jpg / webp' }
  const ext = m[1] === 'jpeg' ? 'jpg' : m[1]
  const buf = Buffer.from(m[2], 'base64')
  if (buf.length > 12 * 1024 * 1024) return { ok: false, error: '图片太大' }
  try {
    fs.mkdirSync(imagesDir(), { recursive: true })
    const name = Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8) + '.' + ext
    fs.writeFileSync(path.join(imagesDir(), name), buf)
    return { ok: true, file: name }
  } catch (e) {
    return { ok: false, error: String(e && e.message ? e.message : e) }
  }
})

ipcMain.handle('images:read', (_event, file) => {
  try {
    const safe = path.basename(String(file || ''))
    if (!safe) return null
    const full = path.join(imagesDir(), safe)
    if (!fs.existsSync(full)) return null
    const ext = path.extname(safe).slice(1).toLowerCase()
    const mime = ext === 'jpg' ? 'image/jpeg' : 'image/' + ext
    return 'data:' + mime + ';base64,' + fs.readFileSync(full).toString('base64')
  } catch {
    return null
  }
})

function retainedImages() {
  const file = dataFile()
  const dir = path.dirname(file)
  const snapshots = path.join(dir, 'auto-backup')
  const documents = [file, file + '.bak']
  if (fs.existsSync(snapshots)) documents.push(...fs.readdirSync(snapshots).filter(n => /^data-\d{8}[.]json$/.test(n)).map(n => path.join(snapshots,n)))
  if (fs.existsSync(dir)) documents.push(...fs.readdirSync(dir).filter(n => /^data-before-restore-.*[.]json$/.test(n)).map(n => path.join(dir,n)))
  const retained = new Set()
  for (const doc of documents) {
    if (!fs.existsSync(doc)) continue
    for (const name of photoNames(checkedData(JSON.parse(fs.readFileSync(doc, 'utf8'))))) retained.add(name)
  }
  return retained
}

ipcMain.handle('images:delete', (_event, file) => {
  try {
    const safe = path.basename(String(file || ''))
    if (!safe || storageMode !== 'ready' || retainedImages().has(safe)) return false
    const full = path.join(imagesDir(), safe)
    if (fs.existsSync(full)) fs.unlinkSync(full)
    return true
  } catch {
    return false
  }
})

ipcMain.handle('images:open', async (_event, file) => {
  const safe = path.basename(String(file || ''))
  const full = path.join(imagesDir(), safe)
  if (!fs.existsSync(full)) return false
  await shell.openPath(full)
  return true
})

ipcMain.handle('images:collect', (_event, files) => {
  if (storageMode !== 'ready') return { ok: false, removed: 0 }
  const list = Array.isArray(files) ? files.map((f) => path.basename(String(f || ''))) : []
  try {
    fs.mkdirSync(imagesDir(), { recursive: true })
    const retained = retainedImages()
    const exist = fs.readdirSync(imagesDir())
    let removed = 0
    const now = Date.now()
    for (const f of exist) {
      if (list.includes(f) || retained.has(f)) continue
      // 刚加进来还没来得及保存的图先留着，1 小时后再清
      try {
        const full = path.join(imagesDir(), f)
        if (now - fs.statSync(full).mtimeMs < 3600e3) continue
        fs.unlinkSync(full)
        removed++
      } catch {}
    }
    return { ok: true, removed }
  } catch (e) {
    return { ok: false, error: String(e && e.message ? e.message : e) }
  }
})

ipcMain.handle('data:export', async (_event, csv, suggested) => {
  const forced = process.env.LEAN_EXPORT_TO
  if (forced) {
    fs.writeFileSync(forced, '\ufeff' + csv, 'utf8')
    return forced
  }
  const { canceled, filePath } = await dialog.showSaveDialog({
    title: '导出 CSV',
    defaultPath: suggested || 'lean-export.csv',
    filters: [{ name: 'CSV 文件', extensions: ['csv'] }]
  })
  if (canceled || !filePath) return null
  fs.writeFileSync(filePath, '\ufeff' + csv, 'utf8')
  return filePath
})

/** 备份设置：单独一个小文件，和 data.json 放一起，不污染业务数据 */
function backupCfgFile() {
  return path.join(app.getPath('userData'), 'backup.json')
}

function readBackupCfg() {
  try {
    const cfg = JSON.parse(fs.readFileSync(backupCfgFile(), 'utf8'))
    return { dir: typeof cfg.dir === 'string' ? cfg.dir : '' }
  } catch {
    return { dir: '' }
  }
}

function writeBackupCfg(cfg) {
  fs.writeFileSync(backupCfgFile(), JSON.stringify(cfg, null, 2), 'utf8')
}

/** 只允许绝对路径，避免把备份写到奇怪的地方 */
function validDir(dir) {
  if (!dir || typeof dir !== 'string') return false
  try {
    return path.isAbsolute(dir) && fs.statSync(dir).isDirectory()
  } catch {
    return false
  }
}

const BACKUP_RE = /^lean-backup-\d{4}-\d{2}-\d{2}\.json$/

function photoNames(data) {
  const photos = new Set()
  for (const [table, key] of [['meals','photo'], ['exercises','photo'], ['customFoods','photo'], ['feed','img']]) {
    for (const record of data[table] || []) {
      const name = record[key]
      if (!name || String(name).startsWith('data:image/')) continue
      if (typeof name !== 'string' || !/^[a-zA-Z0-9_-]+[.](?:png|jpe?g|webp)$/i.test(name)) throw Error('记录中的附图名称无效')
      photos.add(name)
    }
  }
  return [...photos]
}

function writeBundle(target, data) {
  const photos = {}
  for (const name of photoNames(data)) {
    const file = path.join(imagesDir(), name)
    if (!fs.existsSync(file)) throw Error('缺少附图，备份未写入：' + name)
    photos[name] = fs.readFileSync(file).toString('base64')
  }
  const tmp = target + '.tmp'
  fs.writeFileSync(tmp, JSON.stringify({ format: 'Lean-backup-1', data, photos }), 'utf8')
  fs.renameSync(tmp, target)
}

function doBackup(dir) {
  try {
    const data = checkedData(JSON.parse(fs.readFileSync(dataFile(), 'utf8')))
    const day = new Date()
    const ymd = [day.getFullYear(), String(day.getMonth()+1).padStart(2,'0'), String(day.getDate()).padStart(2,'0')].join('-')
    const target = path.join(dir, 'lean-backup-' + ymd + '.json')
    writeBundle(target, data)
    return { ok: true, path: target }
  } catch (err) { return { ok: false, error: err.message } }
}

/** 列出备份目录里的备份文件，按日期倒序 */
function listBackupFiles(dir) {
  try {
    return fs.readdirSync(dir)
      .filter((n) => BACKUP_RE.test(n))
      .sort()
      .reverse()
      .map((n) => {
        const full = path.join(dir, n)
        const st = fs.statSync(full)
        return { name: n, path: full, size: st.size, mtime: st.mtime.toISOString() }
      })
  } catch {
    return []
  }
}

ipcMain.handle('backup:info', () => {
  const cfg = readBackupCfg()
  return { dir: cfg.dir, valid: validDir(cfg.dir) }
})

ipcMain.handle('backup:chooseDir', async () => {
  const { canceled, filePaths } = await dialog.showOpenDialog({
    title: '选择网盘的同步文件夹',
    properties: ['openDirectory', 'createDirectory']
  })
  if (canceled || !filePaths.length) return { ok: false, canceled: true }
  const dir = filePaths[0]
  writeBackupCfg({ dir })
  return { ok: true, dir }
})

// 独立导出不改动云盘目录，也不参与按日覆盖的备份列表。
ipcMain.handle('backup:export', async (event) => {
  try {
    const win = BrowserWindow.fromWebContents(event.sender)
    const day = new Date()
    const ymd = [day.getFullYear(), String(day.getMonth()+1).padStart(2,'0'), String(day.getDate()).padStart(2,'0')].join('-')
    const { canceled, filePath } = await dialog.showSaveDialog(win, {
      title: '导出完整备份（含照片）',
      defaultPath: 'Lean-full-' + ymd + '.json',
      filters: [{ name: 'Lean 完整备份', extensions: ['json'] }],
      properties: ['showOverwriteConfirmation']
    })
    if (canceled || !filePath) return { canceled: true }
    // 保护正在使用的记录、上一版和备份设置，包括符号链接或路径大小写差异。
    const canonical = p => (fs.existsSync(p) ? fs.realpathSync.native(p) : path.resolve(p)).toLowerCase()
    const target = canonical(filePath)
    if ([dataFile(), dataFile() + '.bak', backupCfgFile()].some(p => canonical(p) === target))
      throw Error('不能覆盖当前记录或备份设置，请另选位置')
    if (!/[.]json$/i.test(filePath)) throw Error('请使用 .json 文件名')
    if (fs.lstatSync(filePath + '.tmp', { throwIfNoEntry: false })) throw Error('同名临时文件已存在，请换一个文件名')
    const data = checkedData(JSON.parse(fs.readFileSync(dataFile(), 'utf8')))
    writeBundle(filePath, data)
    return { ok: true, path: filePath }
  } catch (err) { return { ok: false, error: err.message } }
})

ipcMain.handle('backup:now', () => {
  const cfg = readBackupCfg()
  if (!validDir(cfg.dir)) return { ok: false, error: '还没选文件夹，或者那个文件夹不见了' }
  try {
    return { ok: true, dir: cfg.dir, ...doBackup(cfg.dir) }
  } catch (err) {
    return { ok: false, error: err.message }
  }
})

function availableBackups() {
  const cfg = readBackupCfg()
  const cloud = validDir(cfg.dir) ? listBackupFiles(cfg.dir) : []
  const dir = path.join(path.dirname(dataFile()), 'auto-backup')
  let local = []
  if (fs.existsSync(dir)) local = fs.readdirSync(dir).filter(n => /^data-\d{8}[.]json$/.test(n)).sort().reverse()
    .map(name => ({ name, path: path.join(dir, name), size: fs.statSync(path.join(dir,name)).size, local: true }))
  return [...cloud, ...local]
}

let pickedBackup = ''
ipcMain.handle('backup:pick', async () => {
  const choice = await dialog.showOpenDialog({ title: '打开 Lean 备份', filters: [{name:'Lean 备份', extensions:['json']}], properties:['openFile'] })
  pickedBackup = choice.canceled ? '' : choice.filePaths[0]
  return pickedBackup
})
ipcMain.handle('backup:list', () => ({ ok: true, files: availableBackups() }))

function readBackup(file) {
  if (!file || (file !== pickedBackup && !availableBackups().some(b => b.path === file))) throw Error('请从备份列表或文件窗口选择文件')
  const raw = JSON.parse(fs.readFileSync(file, 'utf8'))
  const bundled = raw?.format === 'Lean-backup-1'
  const data = checkedData(bundled ? raw.data : raw)
  const names = photoNames(data)
  const photos = bundled ? raw.photos : null
  const missing = names.filter(n => bundled ? !photos || typeof photos[n] !== 'string' || !photos[n].length : !fs.existsSync(path.join(imagesDir(), n)))
  const records = ['meals','weights','exercises','feed'].reduce((sum,k) => sum + (data[k]?.length || 0), 0)
  return { data, photos, names, missing, records, bundled }
}

ipcMain.handle('backup:inspect', (_e, file) => {
  try {
    const b = readBackup(file)
    return { ok: true, records: b.records, photos: b.names.length, missing: b.missing.length, incomplete: b.bundled && b.missing.length > 0 }
  } catch (err) { return { ok: false, error: err.message } }
})

ipcMain.handle('backup:restore', (_e, file) => {
  if (storageMode === 'upgrade') return { ok: false, error: '请先升级 Lean' }
  try {
    const b = readBackup(file)
    if (b.bundled && b.missing.length) throw Error('备份内附图不完整')
    if (b.bundled) {
      fs.mkdirSync(imagesDir(), { recursive: true })
      for (const name of b.names) {
        const bytes = Buffer.from(b.photos[name], 'base64')
        if (!bytes.length || bytes.length > 12 * 1024 * 1024 || bytes.toString('base64') !== b.photos[name]) throw Error('附图内容无效：' + name)
        const dst = path.join(imagesDir(), name)
        if (fs.existsSync(dst)) {
          if (!fs.readFileSync(dst).equals(bytes)) throw Error('已有同名附图内容不同：' + name)
          continue
        }
        fs.writeFileSync(dst + '.tmp', bytes)
        fs.renameSync(dst + '.tmp', dst)
      }
    }
    if (fs.existsSync(dataFile())) fs.copyFileSync(dataFile(), path.join(path.dirname(dataFile()), 'data-before-restore-' + Date.now() + '.json'))
    saveData(b.data, true)
    return { ok: true }
  } catch (err) { return { ok: false, error: err.message } }
})

const gotLock = app.requestSingleInstanceLock()
if (!gotLock) {
  app.quit()
} else {
  app.on('second-instance', () => {
    const win = BrowserWindow.getAllWindows()[0]
    if (win) {
      if (win.isMinimized()) win.restore()
      win.focus()
    }
  })

  if (process.platform === 'win32' && app.isPackaged) app.setAppUserModelId(WINDOWS_APP_ID)
  app.whenReady().then(() => {
    wireGPT()
    if (process.platform === 'win32' && app.isPackaged && !process.env.LEAN_USER_DATA) alignWindowsShortcuts()
    createWindow()
    app.on('activate', () => {
      if (BrowserWindow.getAllWindows().length === 0) createWindow()
    })
  })
}

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') app.quit()
})
