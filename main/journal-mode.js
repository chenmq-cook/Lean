'use strict'
const fs=require('node:fs'),path=require('node:path')
const {randomUUID}=require('node:crypto')
const publish=require('./atomic-publish')

// Preserve the installed owner's journal and sync history in place. Guest
// mode selects another folder. Never copy a snapshot between the folders.
function open(root,version){
  const marker=path.join(root,'journal-mode-v1')
  const offline=path.join(root,'offline-v1')
  const emptyOwner=()=>!fs.readdirSync(root).some(n=>/^(data\.json(?:\.|$)|data-before-|auto-backup$|images$)/i.test(n))
  let guest
  function prepare(dir){
    fs.mkdirSync(dir,{recursive:true})
    if(fs.lstatSync(dir).isSymbolicLink())throw Error('账本目录异常')
    require('./preupgrade-archive').protectStartup(dir,version)
  }
  function select(next){
    if(next===guest)return false
    const dir=next?offline:root
    prepare(dir)
    if(guest!==undefined&&fs.existsSync(path.join(dir,'data.json.restore-pending')))throw Error('账本恢复尚未完成')
    const tmp=marker+'.'+randomUUID()+'.tmp'
    const fd=fs.openSync(tmp,'wx',0o600)
    try{fs.writeFileSync(fd,next?'offline':'owner');fs.fsyncSync(fd)}finally{fs.closeSync(fd)}
    publish(tmp,marker)
    guest=next
    return true
  }
  fs.mkdirSync(root,{recursive:true})
  let mode
  try{mode=fs.readFileSync(marker,'utf8')}catch(e){if(e.code!=='ENOENT')throw e}
  if(mode!==undefined&&!['offline','owner'].includes(mode))throw Error('账本选择状态异常')
  if(mode===undefined&&emptyOwner()&&!fs.existsSync(path.join(root,'sync-stable-owner-v1','state.json')))select(true)
  else{
    guest=mode==='offline'
    prepare(guest?offline:root)
  }
  return {isGuest:()=>guest,dir:()=>guest?offline:root,emptyOwner,select}
}
module.exports={open}
