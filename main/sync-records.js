'use strict'
const {randomUUID}=require('node:crypto')
const privateKey='__leanRecordBaselinesV1'
const tables=['meals','exercises','weights','customFoods']
const labels={meals:'饮食',exercises:'运动',weights:'体重',customFoods:'自建食物'}
const uuid=x=>typeof x==='string'&&/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(x)
const idOf=(t,row)=>t==='weights'?row?.date:(typeof row?.id==='string'?row.id.toLowerCase():row?.id==null?null:String(row.id))
const blank=()=>({version:3,meals:[],exercises:[],weights:[],customFoods:[]})
const stamp=(core,t,id,row)=>core.hash(['lean.pending-delete.v1',t,id,row])
const same=(core,a,b)=>a===b||core.canonical(a)===core.canonical(b)
const slot=(t,id)=>t+'\x1f'+id
const indexed=(doc,t)=>{
 const m=new Map()
 for(const r of doc?.[t]||[]){
  const k=idOf(t,r)
  if(k!==null&&k!==undefined)m.set(k,m.has(k)?false:r)
 }
 return m
}
function get(doc,t,k){const rows=doc?.[t]?.filter(r=>idOf(t,r)===k)||[];return rows.length===1?rows[0]:rows.length?false:null}
function replace(doc,t,k,row){
 const rows=doc[t]||[],i=rows.findIndex(r=>idOf(t,r)===k)
 if(i<0)return row?{...doc,[t]:[...rows,row]}:doc
 const out=rows.slice()
 if(row)out.splice(i,1,row);else out.splice(i,1)
 return {...doc,[t]:out}
}
function projected(core,t,row){
 if(!row)return null
 const projected=core.project({...blank(),[t]:[row]})[t][0]
 if(!projected)return null
 if(t==='weights'&&uuid(row.id))projected.id=row.id
 return projected
}
function comparable(core,t,row,peer){
 const p=projected(core,t,row)
 if(p?.id!=null&&uuid(p.id))p.id=p.id.toLowerCase()
 if(t==='weights'&&p&&p.id==null&&uuid(peer?.id))p.id=peer.id.toLowerCase()
 return p
}
function equalRows(core,t,l,r){
 if(!l||!r)return l===r
 return same(core,comparable(core,t,l,r),comparable(core,t,r,l))
}
function validRow(core,t,row){
 try{return !!projected(core,t,row)&&core.plan({base:null,local:blank(),remote:{...blank(),[t]:[row]}}).ok}catch{return false}
}
function fullLocal(core,t,local,remote){
 if(!local&&t!=='customFoods')return remote
 if(t==='customFoods'){
  remote={...remote};delete remote.uses
  if(!local)return remote
 }
 const managed=projected(core,t,local),chosen=projected(core,t,remote)
 if(!managed||!chosen)return remote
 const row={...local,...remote}
 for(const k of Object.keys(managed))if(!Object.hasOwn(chosen,k))delete row[k]
 if(local.photo)row.photo=local.photo
 return row
}
const managedFields={meals:'date ts meal name grams servings unit kcal carbs fat protein'.split(' '),
 exercises:'date ts name minutes qty unit kcal'.split(' '),weights:['date','kg'],
 customFoods:'n k c f p g'.split(' ')}
const essentialFields={meals:['date','name'],exercises:['date','name'],weights:['date','kg'],customFoods:['n']}
function wireRow(core,t,local,remote){
 const row=projected(core,t,local)
 if(!row||!uuid(local.id))return null
 // Retain all authenticated unknown fields verbatim; never send new local extensions.
 // Deleting an optional managed field (grams -> servings) is an ordinary
 // edit and must reach the wire as an absent key, not be refused forever;
 // only a row stripped of essential content is not sendable.
 if(remote){
  const baseline=projected(core,t,remote)
  if(!baseline||essentialFields[t].some(k=>Object.hasOwn(baseline,k)&&
    (!Object.hasOwn(row,k)||typeof baseline[k]==='string'&&baseline[k].trim()&&
     !(typeof row[k]==='string'&&row[k].trim()))))return null
  const out={...remote}
  for(const k of managedFields[t])if(!Object.hasOwn(row,k))delete out[k]
  return {...out,...row,id:remote.id}
 }
 return {...row,id:local.id.toLowerCase()}
}
function entries(core,meta,doc){
 const candidates=doc?.[privateKey]
 if(candidates===undefined)return []
 if(!Array.isArray(candidates)||candidates.length>100000)throw Error('invalid scoped baselines')
 const seen=new Set()
 return candidates.filter(x=>{
  if(x?.owner!==meta.owner||x?.epoch!==meta.restoreEpoch||x.revision<=(meta.revision??-1))return false
  if(!tables.includes(x.table)||typeof x.key!=='string'||x.key.length>128||!Number.isSafeInteger(x.revision)||
    (x.row!==null&&(idOf(x.table,x.row)!==x.key||!validRow(core,x.table,x.row))))throw Error('bad scoped baseline')
  const k=slot(x.table,x.key)
  if(seen.has(k))throw Error('duplicate scoped baseline')
  seen.add(k);return true
 })
}
function effectiveBase(core,meta,doc,base=meta.base,limit=Infinity){
 if(!base)return base
 const map=new Map()
 for(const x of entries(core,meta,doc))if(x.revision<=limit){
  if(!map.has(x.table))map.set(x.table,new Map())
  map.get(x.table).set(x.key,x.row)
 }
 if(!map.size)return base
 const next={...base}
 for(const [table,items] of map){
  const seen=new Set()
  next[table]=(base[table]||[]).flatMap(row=>{
   const key=idOf(table,row)
   if(!items.has(key))return [row]
   seen.add(key)
   return items.get(key)?[items.get(key)]:[]
  })
  for(const [key,row] of items)if(row&&!seen.has(key))next[table].push(row)
 }
 return next
}
// Capture at the user's delete action. A scoped receive may have advanced
// this exact row beyond the last whole-ledger checkpoint.
function deletionRevision(core,meta,doc,op){
 const key=op.table==='weights'?op.id:String(op.id).toLowerCase()
 const prior=entries(core,meta,doc).find(x=>x.table===op.table&&x.key===key)
 return prior?.row&&stamp(core,op.table,op.id,prior.row)===op.hash?prior.revision:op.revision
}
function batch(core,meta,doc,changes){
 if(!changes.length)return doc
 const prior=new Map(entries(core,meta,doc).map(x=>[slot(x.table,x.key),x]))
 let next=doc
 for(const c of changes){
  const {table,key,baseline,revision}=c
  if(Object.hasOwn(c,'row'))next=replace(next,table,key,c.row)
  if(revision>(meta.revision??-1))
   prior.set(slot(table,key),{table,key,row:baseline,revision,owner:meta.owner,epoch:meta.restoreEpoch})
 }
 next={...next}
 if(prior.size)next[privateKey]=[...prior.values()]
 else delete next[privateKey]
 return next
}
const isMarked=(markers,t,row)=>uuid(row?.id)&&markers.some(m=>m.entity===t&&m.id===row.id.toLowerCase())
function canDelete(core,meta,op,b,revision){
 return !!(b&&uuid(b.id)&&op.recordConsent&&!op.awaitingHash&&!op.awaitingRecord&&!op.review&&!op.localOnly&&
  !op.restoreAs&&op.owner===meta.owner&&op.epoch===meta.restoreEpoch&&Number.isSafeInteger(op.revision)&&
  op.revision>=0&&op.revision<=revision&&stamp(core,op.table,op.id,b)===op.hash)
}
function collect(core,meta,doc,intents,reply,base,omit=new Set()){
 const incoming=[],outgoing=[]
 for(const table of tables){
  const old=indexed(base,table),here=indexed(doc,table),there=indexed(reply.data,table)
  const localNames=table==='customFoods'?new Map((doc.customFoods||[]).map(x=>[x.n?.trim(),idOf(table,x)])):null
  const remoteNames=table==='customFoods'?new Map((reply.data.customFoods||[]).map(x=>[x.n?.trim(),idOf(table,x)])):null
  for(const key of new Set([...old.keys(),...here.keys(),...there.keys()])){
   const prior=old.get(key)??null,l=here.get(key)??null,r=there.get(key)??null
   // A restored weight gets a fresh UUID but keeps the old date slot.
   // Only an authenticated tombstone and an empty remote day allow the
   // retired ancestor to be ignored. A live replacement must stay protected.
   const b=table==='weights'&&r===null&&l&&uuid(l.id)&&isMarked(reply.markers,table,prior)&&
     !isMarked(reply.markers,table,l)?null:prior
   if(b===false||l===false||r===false||[b,l,r].some(x=>x&&!uuid(x.id)))continue
   if(omit.has(slot(table,key))&&!isMarked(reply.markers,table,l||b))continue
   const ids=new Set([b,l,r].filter(Boolean).map(x=>x.id.toLowerCase()))
   const ops=intents.filter(op=>op.table===table&&(table==='weights'?op.id:String(op.id).toLowerCase())===key)
   if(ids.size!==1){
    if(table==='weights'&&r&&!l&&ops.length===1&&canDelete(core,meta,ops[0],b,reply.revision)&&
       isMarked(reply.markers,table,b)&&!isMarked(reply.markers,table,r)&&validRow(core,table,r))
     incoming.push({table,key,row:r,baseline:r,revision:reply.revision,clear:ops[0]})
    // The old UUID was deleted; the replacement owns this date now.
    if(table==='weights'&&r&&l&&l.id.toLowerCase()!==r.id.toLowerCase()&&
       isMarked(reply.markers,table,l)&&!isMarked(reply.markers,table,r)&&validRow(core,table,r)&&!ops.length)
     incoming.push({table,key,row:r,baseline:r,revision:reply.revision})
    continue
   }
   const [id]=ids
   if(ops.length){
    const op=ops[0]
    if(ops.length!==1||l||!canDelete(core,meta,op,b,reply.revision))continue
    if(!r&&(isMarked(reply.markers,table,b)||reply.revision>op.revision)){
     incoming.push({table,key,row:null,baseline:null,revision:reply.revision,clear:op});continue
    }
    if(r&&reply.recordMutation&&!isMarked(reply.markers,table,r))
     outgoing.push({table,key,clear:op,body:{base_revision:reply.revision,entity:table,id,op:'delete',expected:r}})
    continue
   }
   if(!r){
    // Explicit tombstones can remove a row. Without one, only settle
    // an already-empty local slot; a missing peer row requires review.
    if(l&&isMarked(reply.markers,table,l)||b&&!l){
     incoming.push({table,key,row:null,baseline:null,revision:reply.revision})
     continue
    }
    if(b)continue
   }
   if(!l&&b)continue
   try{
    if(r&&isMarked(reply.markers,table,r)||l&&isMarked(reply.markers,table,l))continue
    if(r&&l&&equalRows(core,table,l,r)){
     if(!same(core,b,r)&&validRow(core,table,r))
      incoming.push({table,key,baseline:r,revision:reply.revision})
     continue
    }
    const slotPlan=core.plan({base:b?{...blank(),[table]:[b]}:null,
     local:{...blank(),[table]:l?[l]:[]},remote:{...blank(),[table]:r?[r]:[]}})
    if(!slotPlan.ok)continue
    if(r&&slotPlan.needsApply&&!slotPlan.needsPut&&validRow(core,table,r)&&
       (!localNames?.has(r.n?.trim())||localNames.get(r.n.trim())===key)){
     incoming.push({table,key,row:fullLocal(core,table,l,r),baseline:r,revision:reply.revision})
    }
    if(l&&slotPlan.needsPut&&!slotPlan.needsApply&&reply.recordMutation&&
       (!remoteNames?.has(l.n?.trim())||remoteNames.get(l.n.trim())===key)){
     const row=wireRow(core,table,l,r)
     if(row&&validRow(core,table,row))
      outgoing.push({table,key,body:{base_revision:reply.revision,entity:table,id,op:'upsert',expected:r,row}})
    }
   }catch{} // A malformed or ambiguous slot never authorizes work on that slot.
  }
 }
 return {incoming,outgoing}
}
const makeBody=body=>({op_id:randomUUID(),...body})
module.exports={privateKey,tables,labels,uuid,idOf,slot,get,replace,projected,validRow,fullLocal,wireRow,
 same,stamp,isMarked,canDelete,effectiveBase,deletionRevision,batch,collect,makeBody}
