const { contextBridge, ipcRenderer } = require('electron')

async function gpt(action,arg) {
  const result = await ipcRenderer.invoke('lean-gpt:' + action,arg)
  if (!result?.ok) throw Error(result?.message || 'GPT 助手暂不可用。')
  return result.value
}

contextBridge.exposeInMainWorld('lean', {
  gptStatus: (choose=false) => gpt('status',choose === true),
  gptRun: ({model,effort,text}) => gpt('run',{model,effort,text}),
  gptCancel: () => gpt('cancel'),
  loadData: () => ipcRenderer.invoke('data:load'),
  saveData: (data) => ipcRenderer.invoke('data:save', data),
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
