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
    favoriteLocalPresentation: () => call('favoriteLocalPresentation'),
    canAutoSaveGoals: () => !restored && call('canAutoSaveGoals'),
    saveData: async (data,actions=[]) => {
      if (restored) throw Error('请等待重新载入')
      const done=call('saveData',data,actions)
      if(window.leanSyncSaved)window.leanSyncSaved()
      return done
    },
    sync: Object.freeze({
      status: () => request('syncStatus'),
      cloudAreaInfo: () => call('cloudAreaInfo'),
      cloudAreaSwitch: () => request('cloudAreaSwitch'),
      login: () => request('syncLogin'),
      foregroundRendererReady: () => call('foregroundRendererReady'),
      acceptForeground: offerId => call('acceptForeground',offerId),
      read: automatic => request('syncRead',automatic),
      prepare: (ticket,resolved,put,projection,input,removed,candidate) => request('syncPrepare',ticket,resolved,put,projection,input,removed,candidate),
      finish: (ticket,candidate,apply) => call('syncFinish',ticket,candidate,apply),
      cancel: () => call('syncCancel'),
      logout: () => request('syncSignOut'),
      deleteRecord: (table,label,id) => request('deleteRecord',table,label,id),
      deleteExercise: (day,id) => request('deleteExercise',day,id),
      openMealDeletion: (day,id) => request('openMealDeletion',day,id),
      mealDeletionStatus: () => call('mealDeletionStatus'),
      acceptMealDeletions: () => call('acceptMealDeletions'),
      openFixtureMealEditor: (date,id=null) => request('openFixtureMealEditor',date,id),
      openFixtureSettingsEditor: kind => request('openFixtureSettingsEditor',kind),
      mealShortcutBegin: (locator,slot) => call('mealShortcutBegin',locator,slot),
      quickMealStatus: () => call('quickMealStatus'),
      openQuickReview: (day,id) => request('openQuickReview',day,id),
      scopedDeleteReviewRows: () => call('scopedDeleteReviewRows'),
      openScopedDeleteReview: (table,id) => request('openScopedDeleteReview',table,id),
      acceptScopedDeleteReview: token => call('acceptScopedDeleteReview',token),
      acceptQuickReview: token => call('acceptQuickReview',token),
      mealShortcutTap: token => call('mealShortcutTap',token),
      catalogMealTap: token => call('catalogMealTap',token),
      openQuickMealForm: locator => request('openQuickMealForm',locator),
      openFixtureRecordEditor: (kind,date,selectionId=null) => request('openFixtureRecordEditor',kind,date,selectionId),
      security: () => request('syncSecurity'),
      events: () => request('syncEvents'),
      restartEvents: () => request('syncRestartEvents'),
      favoriteHeaderLayout: (serial,index,slot,wantsFocus) => request('favoriteHeaderLayout',serial,index,slot,wantsFocus)
    }),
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
      if (typeof window.leanSyncBeforeRestore!=='function' || !window.leanSyncBeforeRestore())
        return {ok:false,error:'暂时无法清除本机冲突选择，请关闭 Lean 后重试。'}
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
