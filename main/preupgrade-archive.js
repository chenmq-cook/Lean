'use strict'
// Local-only, pre-upgrade byte backup. Never opens external configured
// directories, credentials, Chromium cache or a different account profile.
const fs=require('node:fs'),path=require('node:path')
const {createHash,randomUUID}=require('node:crypto')
const targetName='lean-upgrade-1.5.19-original' // historical name; never reused or altered
const prefix='lean-upgrade-v2-'
const bootPrefix='lean-upgrade-boot-v2-'
const versionOK=v=>typeof v==='string'&&(/^[0-9]+\.[0-9]+\.[0-9]+(?:[-.][0-9A-Za-z.-]{1,32})?$/.test(v)||v==='legacy-unversioned')
const shaOK=v=>typeof v==='string'&&/^[0-9a-f]{64}$/.test(v)
const basenameOK=v=>typeof v==='string'&&/^lean-upgrade-v2-[0-9a-f-]{36}$/.test(v)
function flushDirectory(dir){
 // Node cannot open directories for fsync on supported Windows runtimes.
 // All regular files are flushed first; the completed publication is then
 // independently re-opened and verified before the app is allowed to write.
 let fd
 try{fd=fs.openSync(dir,'r');fs.fsyncSync(fd)}
 catch(e){if(process.platform!=='win32'||!['EACCES','EPERM','EISDIR','EINVAL','ENOTSUP'].includes(e.code))throw e}
 finally{if(fd!==undefined)fs.closeSync(fd)}
}
const knownDirs=new Set(['images','auto-backup'])
const allowedRoot=/^(?:data\.json(?:$|\.[\w.-]{1,80}$)|data-before-(?:v3|restore)-[\w-]+\.json$|backup\.json$)/
const safeComponent=s=>typeof s==='string'&&s.length>0&&s!=='..'&&s!=='.'&&!/[\/\\\0:]/.test(s)
const stat=(f)=>{
 const s=fs.lstatSync(f)
 if(s.isSymbolicLink()||(!s.isDirectory()&&!s.isFile()))throw Error('记录目录包含链接或特殊对象')
 return s
}
const exists=f=>{try{fs.lstatSync(f);return true}catch(e){if(e.code==='ENOENT')return false;throw e}}
const syncWrite=(f,buffer)=>{
 const fd=fs.openSync(f,'wx',0o600)
 try{fs.writeFileSync(fd,buffer);fs.fsyncSync(fd)}finally{fs.closeSync(fd)}
}
function digest(bytes){return createHash('sha256').update(bytes).digest('hex')}
function fileDigest(src,dst) {
 const before=stat(src)
 if(!before.isFile())throw Error('需要可读取的原始记录文件')
 const input=fs.openSync(src,'r'),buffer=Buffer.alloc(1024*1024),hash=createHash('sha256')
 let output,bytes=0
 try{
  const opened=fs.fstatSync(input)
  if(opened.ino!==before.ino||opened.dev!==before.dev)throw Error('原始记录已移动')
  if(dst)output=fs.openSync(dst,'wx',0o600)
  for(let read;(read=fs.readSync(input,buffer,0,buffer.length,null))>0;){
   hash.update(buffer.subarray(0,read));bytes+=read
   if(output!==undefined){
    for(let offset=0;offset<read;){const n=fs.writeSync(output,buffer,offset,read-offset);if(n<=0)throw Error('备份写入不完整');offset+=n}
   }
  }
  const after=fs.fstatSync(input),atPath=stat(src)
  if(bytes!==before.size||before.size!==after.size||before.mtimeMs!==after.mtimeMs||
     before.ctimeMs!==after.ctimeMs||atPath.ino!==after.ino||atPath.dev!==after.dev||
     atPath.mtimeMs!==after.mtimeMs||atPath.ctimeMs!==after.ctimeMs)throw Error('原始记录正在改变')
  if(output!==undefined)fs.fsyncSync(output)
  return {sha256:hash.digest('hex'),bytes}
 }finally {
  fs.closeSync(input)
  if(output!==undefined)fs.closeSync(output)
 }
}
function inventory(root,archive=false){
 const files=[],dirs=[]
 function walk(folder,segments){
  for(const item of fs.readdirSync(folder).sort()){
   if(!safeComponent(item))throw Error('无法验证记录名称')
   if(!archive&&!segments.length&&!knownDirs.has(item)&&!allowedRoot.test(item))continue
   const key=[...segments,item],full=path.join(folder,item),info=stat(full)
   if(info.isDirectory()){
    if(!segments.length&&!knownDirs.has(item))throw Error('记录文件不是普通文件')
    dirs.push(key.join('/'));walk(full,key)
   }else{
    if(!segments.length&&knownDirs.has(item))throw Error('图片或快照目录不存在')
    files.push(key.join('/'))
   }
  }
 }
 if(exists(root)){
  if(!stat(root).isDirectory())throw Error('记录路径不是目录')
  walk(root,[])
 }
 return {files:files.sort(),dirs:dirs.sort()}
}
const toPath=(base,rel)=>path.join(base,...rel.split('/'))
function exact(a,b){return JSON.stringify(a)===JSON.stringify(b)}
function verifyArchive(folder,checkBytes=true){
 const rawFile=path.join(folder,'manifest.json'),marker=path.join(folder,'complete')
 const data=path.join(folder,'records')
 if(!stat(folder).isDirectory()||!stat(rawFile).isFile()||!stat(marker).isFile()||!stat(data).isDirectory())throw Error('升级备份不完整')
 const doc=fs.readFileSync(rawFile),stamp=fs.readFileSync(marker,'utf8')
 if(stamp!==digest(doc)+'\n')throw Error('升级备份清单已损坏')
 const parsed=JSON.parse(doc)
 if(![1,2].includes(parsed.version)||!Array.isArray(parsed.dirs)||!Array.isArray(parsed.files))throw Error('升级备份清单无效')
 const {files,dirs}=inventory(data,true)
 for(const ent of parsed.files)if(!ent||typeof ent.path!=='string'||!ent.path.split('/').every(safeComponent)||!shaOK(ent.sha256)||!Number.isSafeInteger(ent.bytes)||ent.bytes<0)
  throw Error('升级备份路径或摘要无效')
 if(!exact(files,parsed.files.map(f=>f.path))||!exact(dirs,parsed.dirs))throw Error('升级备份缺少文件')
 if(parsed.version===2&&(!versionOK(parsed.sourceVersion)||!versionOK(parsed.targetVersion)||
    parsed.sourceHash!==snapshotHash(parsed.dirs,parsed.files)))throw Error('升级备份来源无效')
 if(checkBytes)for(const {path:key,bytes,sha256} of parsed.files){
  const actual=fileDigest(toPath(data,key))
  if(actual.bytes!==bytes||actual.sha256!==sha256)throw Error('升级备份与清单不符')
 }
 return parsed
}
const snapshotHash=(dirs,files)=>digest(JSON.stringify([dirs,files]))
function protect(root,{sourceVersion='legacy-unversioned',targetVersion='legacy-unversioned',checkpoint=()=>{}}={}){
 if(!versionOK(sourceVersion)||!versionOK(targetVersion))throw Error('升级版本无效')
 const source=inventory(root)
 if(source.files.length===0&&!source.dirs.length)return {skipped:true}
 const expected=source.files.map(key=>({path:key,...fileDigest(toPath(root,key))}))
 const sourceHash=snapshotHash(source.dirs,expected)
 const assertUnchanged=()=>{
  if(!exact(inventory(root),source))throw Error('升级期间记录清单已改变')
  for(const entry of expected){
   const actual=fileDigest(toPath(root,entry.path))
   if(actual.bytes!==entry.bytes||actual.sha256!==entry.sha256)throw Error('升级期间记录已被改动')
  }
 }
 // Retry after an interruption may reuse only complete exact bytes from the
 // same transition. Neither a legacy name nor a mismatched hash is proof.
 for(const name of fs.readdirSync(root).filter(basenameOK)){
  let m
  try{m=verifyArchive(path.join(root,name))}catch{continue}
  if(m.version===2&&m.sourceVersion===sourceVersion&&m.targetVersion===targetVersion&&m.sourceHash===sourceHash){
   checkpoint()
   assertUnchanged()
   return {skipped:false,reused:true,archive:name,sourceHash,files:m.files.length}
  }
 }
 const name=prefix+randomUUID(),target=path.join(root,name)
 const stage=path.join(root,'.'+name+'.tmp')
 fs.mkdirSync(stage,{mode:0o700})
 const dest=path.join(stage,'records')
 fs.mkdirSync(dest,{mode:0o700})
 for(const d of source.dirs)fs.mkdirSync(toPath(dest,d),{mode:0o700})
 for(const entry of expected){
  const copy=fileDigest(toPath(root,entry.path),toPath(dest,entry.path))
  if(copy.bytes!==entry.bytes||copy.sha256!==entry.sha256)throw Error('升级期间记录已被改动')
 }
 checkpoint()
 assertUnchanged()
 const manifest=Buffer.from(JSON.stringify({version:2,sourceVersion,targetVersion,sourceHash,dirs:source.dirs,files:expected},null,2)+'\n')
 syncWrite(path.join(stage,'manifest.json'),manifest)
 syncWrite(path.join(stage,'complete'),digest(manifest)+'\n')
 for(const dir of [...source.dirs].reverse())flushDirectory(toPath(dest,dir))
 flushDirectory(dest)
 flushDirectory(stage)
 verifyArchive(stage)
 if(exists(target))throw Error('另一备份已存在，未覆盖')
 require('./atomic-publish')(stage,target)
 flushDirectory(root)
 verifyArchive(target)
 return {skipped:false,reused:false,archive:name,sourceHash,files:expected.length}
}
function bootReceipts(root){
 if(!exists(root))return []
 if(!stat(root).isDirectory())throw Error('记录路径不是目录')
 const valid=[]
 for(const name of fs.readdirSync(root).filter(x=>/^lean-upgrade-boot-v2-[0-9a-f-]{36}\.json$/.test(x))){
  try{
   const file=path.join(root,name),info=stat(file)
   if(!info.isFile()||info.size>2048)continue
   const {value,sha256}=JSON.parse(fs.readFileSync(file,'utf8'))
   if(!value||!versionOK(value.appVersion)||!Number.isFinite(value.createdAt)||
      digest(JSON.stringify(value))!==sha256)continue
   valid.push(value)
  }catch{} // A damaged prior receipt never replaces or blocks live bytes.
 }
 return valid.sort((a,b)=>b.createdAt-a.createdAt)
}
function protectStartup(root,appVersion,{checkpoint=()=>{}}={}){
 if(!versionOK(appVersion))throw Error('升级版本无效')
 const boots=bootReceipts(root),latest=boots[0]
 if(latest?.appVersion===appVersion){
  if(latest.archive===null&&latest.sourceHash===null)return {skipped:true,alreadyStarted:true}
  try{
   if(basenameOK(latest.archive)&&shaOK(latest.sourceHash)){
    const m=verifyArchive(path.join(root,latest.archive))
    if(m.version===2&&m.targetVersion===appVersion&&m.sourceHash===latest.sourceHash)
     return {skipped:false,reused:true,alreadyStarted:true,archive:latest.archive,sourceHash:latest.sourceHash,files:m.files.length}
   }
  }catch{} // Retain the bad archive. Snapshot the exact current bytes instead.
 }
 const result=protect(root,{sourceVersion:latest?.appVersion||'legacy-unversioned',targetVersion:appVersion,checkpoint})
 if(!exists(root))return result
 const value={appVersion,createdAt:Math.max(Date.now(),(latest?.createdAt??0)+1),archive:result.archive??null,sourceHash:result.sourceHash??null}
 const name=bootPrefix+randomUUID()+'.json',tmp=path.join(root,'.'+name+'.tmp'),dest=path.join(root,name)
 syncWrite(tmp,Buffer.from(JSON.stringify({value,sha256:digest(JSON.stringify(value))})))
 if(exists(dest))throw Error('另一升级状态已存在，未覆盖')
 require('./atomic-publish')(tmp,dest)
 flushDirectory(root)
 return result
}
module.exports={protect,protectStartup,verifyArchive,targetName}
