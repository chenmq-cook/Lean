const { contextBridge, ipcRenderer } = require('electron')

contextBridge.exposeInMainWorld('lean', {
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
  restoreBackup: (file) => ipcRenderer.invoke('backup:restore', file),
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
