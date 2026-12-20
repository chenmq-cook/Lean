'use strict'
const fs=require('node:fs'),path=require('node:path'),{randomUUID}=require('node:crypto')
const fingerprint=v=>typeof v==='string'&&/^[a-f0-9]{64}$/.test(v)
const side=v=>v==='local'||v==='remote'
const plain=o=>o&&typeof o==='object'&&!Array.isArray(o)
const epoch=v=>typeof v==='string'&&/^[a-f0-9-]{36}$/i.test(v)
const CAP=2048
function store(root){
  const validScope=scope=>fingerprint(scope?.owner)&&epoch(scope.restoreEpoch)
  const slot=scope=>path.join(root,'conflict-draft-v1-'+scope.owner+'.json')
  function inspect(f,kind){
    const st=fs.lstatSync(f)
    if(st.isSymbolicLink()||!(kind==='dir'?st.isDirectory():st.isFile()))throw Error('invalid conflict draft path')
    return st
  }
  function read(scope){
    if(!validScope(scope))throw Error('unscoped conflict draft')
    const file=slot(scope)
    try{
      inspect(root,'dir')
      if(inspect(file,'file').size>256*1024)throw Error('oversize draft')
      const obj=JSON.parse(fs.readFileSync(file,'utf8'))
      if(!plain(obj)||obj.schema!==1||obj.owner!==scope.owner||!epoch(obj.restoreEpoch)||!plain(obj.choices)||
         Object.keys(obj.choices).length>CAP||Object.entries(obj.choices).some(([k,v])=>!fingerprint(k)||!side(v)))
        throw Error('invalid local conflict draft')
      return obj
    }catch(e){if(e.code==='ENOENT')return null;throw e}
  }
  function restore(scope,eligible){
    const obj=read(scope)
    if(!obj||obj.restoreEpoch!==scope.restoreEpoch)return {}
    const counts=new Map()
    for(const {evidence} of eligible)if(fingerprint(evidence))counts.set(evidence,1+(counts.get(evidence)||0))
    return Object.fromEntries(eligible.flatMap(({key,evidence})=>
      fingerprint(key)&&counts.get(evidence)===1&&Object.hasOwn(obj.choices,evidence)?[[key,obj.choices[evidence]]]:[]))
  }
  function persist(scope,eligible,choices){
    if(!validScope(scope)||!plain(choices))throw Error('unscoped conflict draft')
    const entries=Object.entries(choices), byKey=new Map(eligible.map(c=>[c.key,c.evidence])), counts=new Map()
    for(const {evidence} of eligible)if(fingerprint(evidence))counts.set(evidence,1+(counts.get(evidence)||0))
    if(!entries.length||entries.length>CAP||
       entries.some(([k,v])=>!fingerprint(k)||counts.get(byKey.get(k))!==1||!side(v)))
      throw Error('invalid conflict draft choice')
    const mapped=entries.map(([k,v])=>[byKey.get(k),v]),active=new Set(mapped.map(([k])=>k))
    if(active.size!==mapped.length)throw Error('ambiguous conflict evidence')
    commit(scope,Object.fromEntries(mapped))
    return entries.length
  }
  function acknowledge(scope,eligible){
    const stored=read(scope)
    if(!stored||stored.restoreEpoch!==scope.restoreEpoch)return
    const consumed=new Set(eligible.map(x=>x.evidence)), remaining=Object.entries(stored.choices).filter(([h])=>!consumed.has(h))
    if(remaining.length<Object.keys(stored.choices).length)commit(scope,Object.fromEntries(remaining))
  }
  function commit(scope,choices){
    const file=slot(scope)
    fs.mkdirSync(root,{recursive:true,mode:0o700})
    inspect(root,'dir')
    try{inspect(file,'file')}catch(e){if(e.code!=='ENOENT')throw e}
    const tmp=file+'.'+randomUUID()+'.tmp'
    const data=JSON.stringify({schema:1,owner:scope.owner,restoreEpoch:scope.restoreEpoch,choices})+'\n'
    const fd=fs.openSync(tmp,'wx',0o600)
    try{fs.writeFileSync(fd,data);fs.fsyncSync(fd)}
    finally{fs.closeSync(fd)}
    try{require('./atomic-publish')(tmp,file)}
    catch(e){try{fs.unlinkSync(tmp)}catch{};throw e}
  }
  return Object.freeze({restore,persist,acknowledge})
}
module.exports={store}
