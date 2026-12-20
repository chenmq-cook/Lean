'use strict'
const path=require('node:path'), fs=require('node:fs')
const {fileURLToPath}=require('node:url')
const {session,ledger,secrets,SyncError}=require('./sync-session')
function register({electron,index,window,root,mock,online,book}) {
  const {ipcMain,safeStorage,app}=electron
  const api=online||(!app.isPackaged && mock)||null
  const onSignal=value=>{
    const wc=window()?.webContents
    try {if(wc&&!wc.isDestroyed()&&fileURLToPath(wc.getURL())===index)wc.send('lean-sync:signal',value)}catch{}
  }
  const sync=api?session({onSignal,
    core:require('../renderer/lean-sync-core.js'),api,book,store:ledger(root),vault:secrets(safeStorage),
    leases:api.stableOwnership?require('./session-lease').leaseJournal(path.join(root,'keyring'),safeStorage):null,
    drafts:api.stableOwnership?require('./conflict-draft').store(root):null,
    settingsOutbox:api.stableOwnership?require('./settings-journal').store(root):null
  }):null
  for(const name of ['status','login','resume','claim','declineClaim','capabilities','recoveryRequest','recoveryReset','changePassword','logout','probe','sessions','revokeDevice','preview','saveConflictDraft','settingsStatus','stageSettings','syncSettings','reviewSettings','archiveSettings','resolve','confirm','cancel','apply']) {
    ipcMain.handle('lean-sync:'+name,async(e,arg)=>{
      try {
        const wc=window()?.webContents
        if(!wc || wc.isDestroyed() || e.sender!==wc || e.senderFrame!==wc.mainFrame ||
           fileURLToPath(e.senderFrame.url)!==index) return {ok:false}
        if(!sync) return name==='status'?{ok:true,mode:'unavailable',loggedIn:false}:{ok:false,message:'在线同步尚未开放。'}
        const result=await sync.invoke(name,arg)
        const status=sync.status()
        return {ok:true,...result,...status,...(name==='status'&&status.loggedIn?{journalOpen:true}:{})}
      } catch(error) {
        return {ok:false,...sync?.status(),message:error instanceof SyncError?error.message:'同步已暂停，请重新预览。'}
      }
    })
  }
  app.on('will-quit',()=>sync?.reset())
  return sync
}
function listSnapshots(root) {
  if(!root) return []
  try {
    return fs.readdirSync(root,{withFileTypes:true})
      .filter(f=>f.isFile() && /^before-sync-[0-9]+-[0-9a-f-]{36}\.json$/.test(f.name))
      .map(f=>({name:f.name,path:path.join(root,f.name),local:true,label:'合并前备份'}))
  } catch {return []}
}
module.exports={register,listSnapshots}
