'use strict'
const fs=require('node:fs'),path=require('node:path'),{randomUUID}=require('node:crypto')
const valid=e=>e&&typeof e.token==='string'&&/^[A-Za-z0-9._~+/-]{16,4096}={0,2}$/.test(e.token)&&
  typeof e.ownerId==='string'&&/^[A-Za-z0-9._:-]{8,128}$/.test(e.ownerId)&&Number.isSafeInteger(e.expiresAt)
function leaseJournal(dir,keyring,{now=Date.now}={}){
 let volatile={session:null,revokes:[]}
 const file=path.join(dir,'session.sealed'), blocked=path.join(dir,'session.resume-disabled')
 const safe=()=>{try{return !!keyring?.isEncryptionAvailable()&&keyring.getSelectedStorageBackend?.()!=='basic_text'}catch{return false}}
 function inspect(f,kind) {
   const st=fs.lstatSync(f)
   if(st.isSymbolicLink()||!(kind==='folder'?st.isDirectory():st.isFile()))throw Error('safe session path invalid')
   return st
 }
 function read(){
  if(!safe())return volatile
  try{
   inspect(dir,'folder')
   const st=inspect(file,'file')
   if(st.size>128*1024)throw Error('safe session archive too large')
   const x=JSON.parse(keyring.decryptString(fs.readFileSync(file)))
   if(x.version!==1||!(x.session===null||valid(x.session))||!Array.isArray(x.revokes)||x.revokes.length>8||!x.revokes.every(valid))throw Error('invalid session archive')
   let inactive=false
   try{inspect(blocked,'file');inactive=true}catch(e){if(e.code!=='ENOENT')throw e}
   return {session:inactive?null:x.session,revokes:x.revokes}
  }catch(e){if(e.code==='ENOENT')return {session:null,revokes:[]};throw e}
 }
 function commit(next){
  if(!safe()){volatile=next;return false}
  fs.mkdirSync(dir,{recursive:true,mode:0o700});inspect(dir,'folder')
  try{inspect(file,'file')}catch(e){if(e.code!=='ENOENT')throw e}
  const tmp=file+'.'+randomUUID()+'.tmp'
  const sealed=keyring.encryptString(JSON.stringify({version:1,...next}))
  if(!Buffer.isBuffer(sealed)||!sealed.length||sealed.length>128*1024)throw Error('invalid encrypted session')
  const fd=fs.openSync(tmp,'wx',0o600);try{fs.writeFileSync(fd,sealed);fs.fsyncSync(fd)}finally{fs.closeSync(fd)}
  require('./atomic-publish')(tmp,file)
  return true
 }
 function remember(entry){
  if(!valid(entry))throw Error('invalid stable session')
  const current=read()
  if(current.revokes.some(x=>x.token===entry.token))throw Error('session has a pending revocation')
  const committed=commit({...current,session:{token:entry.token,ownerId:entry.ownerId,expiresAt:entry.expiresAt}})
  if(committed)try{inspect(blocked,'file');fs.unlinkSync(blocked)}catch(e){if(e.code!=='ENOENT')throw e}
  return committed
 }
 function consume({revoke}={}){
  const x=read()
  const old=revoke||x.session
  // Commit a non-secret resume inhibit before touching the sealed lease.
  // A partially failed logout must not restore the previous session on boot.
  let needBarrier=safe()
  try{inspect(dir,'folder');needBarrier=true}catch(e){if(e.code!=='ENOENT')throw e}
  if(needBarrier){
   fs.mkdirSync(dir,{recursive:true,mode:0o700});inspect(dir,'folder')
   try{
    const fd=fs.openSync(blocked,'wx',0o600)
    try{fs.writeFileSync(fd,'local session disabled\n');fs.fsyncSync(fd)}finally{fs.closeSync(fd)}
   }catch(e){if(e.code!=='EEXIST')throw e;inspect(blocked,'file')}
  }
  const queue=x.revokes.filter(e=>e.expiresAt>now()&&e.token!==old?.token)
  if(revoke&&valid(old)&&old.expiresAt>now())queue.push({token:old.token,ownerId:old.ownerId,expiresAt:old.expiresAt})
  if(queue.length>8)throw Error('安全注销队列已满')
  commit({session:null,revokes:queue})
 }
 return {remember,consume,read,safe,done(token){const x=read();commit({...x,revokes:x.revokes.filter(e=>e.token!==token)})}}
}
module.exports={leaseJournal}
