/* Android equivalent of the original Electron preload contract. No external network. */
;(() => {
  'use strict'
  if (!window.structuredClone) window.structuredClone = value => JSON.parse(JSON.stringify(value))
  if (window.lean || !window.LeanAndroid) return
  const native = window.LeanAndroid
  const waiting = new Map()
  let seq = 0
  function unpack(r) {
    if (!r.ok) throw Error(r.error || '操作未完成')
    return r.value
  }
  function call(op, ...args) {
    return unpack(JSON.parse(native.call(op, JSON.stringify(args))))
  }
  function request(op, ...args) {
    const key=++seq
    return new Promise((resolve,reject) => {
      waiting.set(key,{resolve,reject})
      try { native.request(key, op, JSON.stringify(args)) }
      catch (e) { waiting.delete(key); reject(e) }
    })
  }
  window.leanResult = (key,r) => {
    const job=waiting.get(key)
    if (!job) return
    waiting.delete(key)
    try { job.resolve(unpack(r)) } catch(e) { job.reject(e) }
  }
  const guarded = fn => async (...args) => {
    try { return await fn(...args) }
    catch(e) { return {ok:false,error:e.message,files:[]} }
  }
  let restored=false
  const api = {
    get reloaded() { return restored },
    loadData: async () => call('loadData'),
    canAutoSaveGoals: () => !restored && call('canAutoSaveGoals'),
    saveData: async data => !restored && call('saveData',data),
    loadFoods: async () => call('loadFoods'),
    loadExercises: async () => call('loadExercises'),
    dataPath: async () => '记录保存在 Lean 私有目录，可在「设置 → 数据备份」导出',
    exportCsv: (csv,name) => request('exportCsv',csv,name),
    backupInfo: guarded(() => request('backupInfo')),
    chooseBackupDir: guarded(() => request('chooseBackupDir')),
    backupNow: guarded(() => request('backupNow')),
    listBackups: guarded(() => request('listBackups')),
    pickBackup: () => request('pickBackup'),
    inspectBackup: guarded(file => request('inspectBackup',file)),
    restoreBackup: guarded(async file => {
      const result = await request('restoreBackup',file)
      restored = !!result.ok
      return result
    }),
    addImage: guarded(url => call('addImage',url)),
    readImage: async file => { try { return call('readImage',file) } catch { return null } },
    deleteImage: async file => call('deleteImage',file),
    collectImages: guarded(files => request('collectImages',files)),
    about: () => call('about')
  }
  Object.defineProperty(window, 'lean', { value: Object.freeze(api) })
})()
