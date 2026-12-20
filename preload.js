const { contextBridge, ipcRenderer } = require('electron')

async function gpt(action,arg) {
  const result = await ipcRenderer.invoke('lean-gpt:' + action,arg)
  if (!result?.ok) throw Error(result?.message || 'GPT 助手暂不可用。')
  return result.value
}

contextBridge.exposeInMainWorld('lean', {
  sync: Object.freeze({
    onSignal: fn => {
      if(typeof fn !== 'function')return
      const handler=(_e,value)=>fn(value)
      ipcRenderer.on('lean-sync:signal',handler)
      return ()=>ipcRenderer.removeListener('lean-sync:signal',handler)
    },
    probe: () => ipcRenderer.invoke('lean-sync:probe','resume'),
    status: () => ipcRenderer.invoke('lean-sync:status'),
    login: arg => ipcRenderer.invoke('lean-sync:login', arg),
    resume: () => ipcRenderer.invoke('lean-sync:resume'),
    claim: id => ipcRenderer.invoke('lean-sync:claim',id),
    declineClaim: () => ipcRenderer.invoke('lean-sync:declineClaim'),
    capabilities: () => ipcRenderer.invoke('lean-sync:capabilities'),
    recoveryRequest: arg => ipcRenderer.invoke('lean-sync:recoveryRequest',arg),
    recoveryReset: arg => ipcRenderer.invoke('lean-sync:recoveryReset',arg),
    changePassword: arg => ipcRenderer.invoke('lean-sync:changePassword',arg),
    logout: () => ipcRenderer.invoke('lean-sync:logout'),
    sessions: () => ipcRenderer.invoke('lean-sync:sessions'),
    revokeDevice: id => ipcRenderer.invoke('lean-sync:revokeDevice',id),
    preview: trigger => ipcRenderer.invoke('lean-sync:preview',['local','wake','manual','inbound-records','inbound-exercises'].includes(trigger)?trigger:undefined),
    saveConflictDraft: arg => ipcRenderer.invoke('lean-sync:saveConflictDraft', arg),
    settingsStatus: () => ipcRenderer.invoke('lean-sync:settingsStatus'),
    stageSettings: arg => ipcRenderer.invoke('lean-sync:stageSettings',arg),
    syncSettings: () => ipcRenderer.invoke('lean-sync:syncSettings'),
    reviewSettings: () => ipcRenderer.invoke('lean-sync:reviewSettings'),
    archiveSettings: id => ipcRenderer.invoke('lean-sync:archiveSettings',id),
    resolve: (id,choices) => ipcRenderer.invoke('lean-sync:resolve', {id,choices}),
    cancel: () => ipcRenderer.invoke('lean-sync:cancel'),
    confirm: id => ipcRenderer.invoke('lean-sync:confirm', id),
    apply: id => ipcRenderer.invoke('lean-sync:apply', id)
  }),
  gptStatus: (choose=false) => gpt('status',choose === true),
  gptRun: ({model,effort,text}) => gpt('run',{model,effort,text}),
  gptCancel: () => gpt('cancel'),
  loadData: () => ipcRenderer.invoke('data:load'),
  saveData: (data, actions=[], epoch) => ipcRenderer.invoke('data:save', data, actions, epoch),
  loadFoods: () => ipcRenderer.invoke('foods:load'),
  loadExercises: () => ipcRenderer.invoke('exercises:load'),
  dataPath: () => ipcRenderer.invoke('app:dataPath'),
  exportCsv: (csv, name) => ipcRenderer.invoke('data:export', csv, name),
  backupInfo: () => ipcRenderer.invoke('backup:info'),
  chooseBackupDir: () => ipcRenderer.invoke('backup:chooseDir'),
  exportBackup: () => ipcRenderer.invoke('backup:export'),
  backupNow: () => ipcRenderer.invoke('backup:now'),
  listBackups: () => ipcRenderer.invoke('backup:list'),
  pickBackup: () => ipcRenderer.invoke('backup:pick'),
  inspectBackup: (file) => ipcRenderer.invoke('backup:inspect', file),
  restoreBackup: (file, digest) => ipcRenderer.invoke('backup:restore', file, digest),
  keepEmpty: () => ipcRenderer.invoke('data:keepEmpty'),
  addImage: (dataUrl) => ipcRenderer.invoke('images:add', dataUrl),
  readImage: (file) => ipcRenderer.invoke('images:read', file),
  deleteImage: (file) => ipcRenderer.invoke('images:delete', file),
  openImage: (file) => ipcRenderer.invoke('images:open', file),
  collectImages: (files) => ipcRenderer.invoke('images:collect', files),
  windowCtl: {
    minimize: () => ipcRenderer.invoke('win:minimize'),
    toggleMaximize: () => ipcRenderer.invoke('win:toggleMaximize'),
    close: () => ipcRenderer.invoke('win:close'),
    isMaximized: () => ipcRenderer.invoke('win:isMaximized'),
    onMaxState: (cb) => ipcRenderer.on('win:maxState', (_e, v) => cb(!!v))
  }
})
