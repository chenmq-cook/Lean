'use strict'
// Only the main process opens the private part of the journal. A single atomic
// rename of that file commits the user-visible rows and the outbox together.
const SCOPE = require('./sync-records').privateKey
const OUTBOX = '__leanLocalDeleteQueueV1'
const LINKS = '_leanFavoriteLinksV1'
const tables = new Set(['meals','exercises','weights','customFoods','customExercises','feed','favorites'])
const HELD = '_leanHeldBaselinesV1'
const ALIGN = '__leanLocalCloudAlignmentV1'
const RECEIVED = '__leanReceivedExercisesV1'
const exerciseId=x=>String(x?.id??'').toLowerCase()
const receiveHash=(core,owner,epoch,revision,row)=>core.hash(['lean-received-exercise-v1',owner,epoch,revision,row])
function exerciseReceipts(core,meta,data,maxRevision=Number.MAX_SAFE_INTEGER) {
  const receipts=data?.[RECEIVED]
  if(receipts===undefined)return []
  if(!Array.isArray(receipts)||receipts.length>2000)return null
  const seen=new Set(),valid=[]
  for(const r of receipts){
    if(!r||r.owner!==meta.owner||r.epoch!==meta.restoreEpoch)continue
    if(!Number.isSafeInteger(r.revision)||r.revision<0||r.revision>maxRevision||
       !core.receivedExercise(r.row)||seen.has(exerciseId(r.row))||
       r.hash!==receiveHash(core,r.owner,r.epoch,r.revision,r.row))return null
    seen.add(exerciseId(r.row));valid.push(r)
  }
  return valid
}
// The full cloud baseline is deliberately not advanced by an inbound-only
// append. Use only its authenticated per-row receipt as the old version.
function exerciseBase(core,meta,base,data,revision) {
  if(!base||!Array.isArray(base.exercises))return base
  const receipts=exerciseReceipts(core,meta,data,revision)
  if(!receipts?.length)return base
  const known=new Set(base.exercises.map(exerciseId))
  const extra=receipts.filter(r=>!known.has(exerciseId(r.row))&&r.revision>=(meta.revision??0)).map(r=>r.row)
  return extra.length?{...base,exercises:[...base.exercises,...extra]}:base
}
function incomingExercises(core,meta,local,remote,revision,intents,markers) {
  const receipts=exerciseReceipts(core,meta,local,revision)
  if(!receipts||!Array.isArray(meta.base?.exercises)||!Array.isArray(local.exercises)||
     !Array.isArray(remote.exercises)||!Array.isArray(intents)||!Array.isArray(markers))return null
  const old=new Set(meta.base.exercises.map(exerciseId))
  for(const row of local.exercises)old.add(exerciseId(row))
  for(const rec of receipts)old.add(exerciseId(rec.row))
  for(const item of [...intents,...markers])if(item?.table==='exercises'||item?.entity==='exercises')old.add(exerciseId(item))
  const ids=new Map()
  for(const row of remote.exercises)ids.set(exerciseId(row),1+(ids.get(exerciseId(row))||0))
  const rows=remote.exercises.filter(row=>core.receivedExercise(row)&&ids.get(exerciseId(row))===1&&!old.has(exerciseId(row)))
  if(!rows.length||rows.length>100||receipts.length+rows.length>2000)return null
  const next=rows.map(row=>({row,owner:meta.owner,epoch:meta.restoreEpoch,revision,
    hash:receiveHash(core,meta.owner,meta.restoreEpoch,revision,row)}))
  return {count:rows.length,data:{...local,exercises:[...local.exercises,...rows],[RECEIVED]:[...receipts,...next]}}
}
const withoutOutbox = doc => {
  if(!doc || !Object.hasOwn(doc,OUTBOX))return doc
  const {[OUTBOX]:unused,...rest}=doc
  return rest
}
// A held baseline is bound to this journal. Do not export it in a backup or
// import it from another generation; do not trust a value from the renderer.
function publicData(doc) {
  const clean=withoutOutbox(doc)
  if(!clean || !Object.hasOwn(clean,HELD)&&!Object.hasOwn(clean,ALIGN)&&!Object.hasOwn(clean,RECEIVED)&&!Object.hasOwn(clean,SCOPE))return clean
  const {[HELD]:held,[ALIGN]:alignment,[RECEIVED]:received,[SCOPE]:scoped,...rest}=clean
  return rest
}
function split(doc) {
  const data=withoutOutbox(doc), intents=doc&&Object.hasOwn(doc,OUTBOX)?doc[OUTBOX]:[]
  if(!Array.isArray(intents))throw Error('invalid local outbox')
  return {data,intents}
}
function sealed(data,intents) {
  if(!Array.isArray(intents))throw Error('invalid local outbox')
  const clean=withoutOutbox(data)
  return intents.length ? {...clean,[OUTBOX]:intents} : clean
}
const rowKey=(table,row)=>String(table==='favorites'?row:table==='weights'?row.date:row.id)
const present=(doc,t,id)=>tables.has(t)&&Array.isArray(doc?.[t])&&doc[t].some(r=>rowKey(t,r)===String(id))
const sameOp=(a,b)=>a.table===b.table && String(a.id)===String(b.id)
function record(core,meta,previous,after,actions=[]) {
  if(!Array.isArray(actions))throw Error('invalid delete action')
  // Undo is additive. A row present at the same key invalidates a pending
  // deletion; a different weight UUID is still rejected by the merge guard.
  const next=previous.intents.filter(i=>i.restoreAs?present(after,i.table,i.id):!present(after,i.table,i.id))
  if(!actions.length || !previous.data || !meta?.owner || !meta.restoreEpoch || (meta.restored && !meta.pending?.upload))
    return {intents:next,added:false}
  let added=false
  for(const key of actions) {
    if(key?.undo===true||!tables.has(key?.table)||!Array.isArray(after?.[key.table])||
       present(after,key.table,key.id)||next.some(i=>sameOp(i,key)))continue
    let op=core.captureDeletion({base:meta.base,local:previous.data,revision:meta.revision,
      owner:meta.owner,epoch:meta.restoreEpoch,table:key.table,id:key.id})
    if(!op&&key.table==='exercises'&&meta.base&&!present(meta.base,key.table,key.id)&&!meta.pending) {
      const receipt=exerciseReceipts(core,meta,previous.data)?.find(r=>r.row.id===key.id&&r.revision>=(meta.revision??0))
      if(receipt)op=core.captureDeletion({base:{...meta.base,exercises:[...meta.base.exercises,receipt.row]},
        local:previous.data,revision:receipt.revision,owner:meta.owner,epoch:meta.restoreEpoch,table:key.table,id:key.id})
    }
    if(!op && !present(meta.base,key.table,key.id) && meta.pending?.upload &&
       present(meta.pending.input,key.table,key.id)) {
      // The user removed a new entry while its first PUT was in flight.
      // This is only a *guard*, not an acknowledged intent. It may be
      // qualified below solely by an exact, authenticated read-back.
      op=core.captureDeletion({base:meta.pending.input,local:previous.data,
        revision:meta.pending.from+1,owner:meta.owner,epoch:meta.restoreEpoch,table:key.table,id:key.id})
      if(!op)throw Error('could not bind unacknowledged row')
      op.awaitingHash=meta.pending.remoteHash
    }
    if(op){next.push(op);added=true}
  }
  return {intents:next,added}
}
// Keep hidden rows as their original *server* version in the recovery input.
// If the ACK is lost, this prevents a retry from resurrecting a hidden row;
// rows that arrived only in the interrupted merge stay out of that input.
function recoveryInput(core,local,remote,hidden=[]) {
  const input=core.project(local)
  const weightIds=new Map(local.weights.map(w=>[w.date,w.id]))
  for(const row of input.weights) {
    const id=weightIds.get(row.date)
    if(id!=null)row.id=id
  }
  for(const {table,id} of hidden) {
    const row=remote[table]?.find(r=>rowKey(table,r)===String(id))
    if(row===undefined || present(input,table,id))throw Error('invalid hidden row')
    ;(input[table]??=[]).push(row)
  }
  return input
}
// A PUT recovery is tied to its whole response (not just a coincidental
// row, later revision or same-day weight). A failed expected version never
// becomes a deletion instruction. Retain the local guard and require review.
function qualify(core,meta,reply,hash,intents,base) {
  const result=[],proofs=[]
  for(const op of intents) {
    if(!Object.hasOwn(op,'awaitingHash')){result.push(op);continue}
    const {awaitingHash,...bound}=op
    if(meta.owner!==op.owner||meta.restoreEpoch!==op.epoch||!meta.pending||
       !tables.has(op.table)||!Number.isSafeInteger(op.revision)||!awaitingHash)return null
    const proof=core.hash(op)
    const prior=meta.pending.deleteProofs?.find(p=>p.proof===proof)
    const exact=meta.pending.upload && meta.pending.from+1===op.revision &&
       meta.pending.remoteHash===awaitingHash && op.revision===reply.revision && awaitingHash===hash
    if(!prior&&!exact)return null
    const row=prior?prior.row:reply.data[op.table]?.find(r=>rowKey(op.table,r)===op.id)
    if(row===undefined||rowKey(op.table,row)!==op.id)return null
    // If a second transaction crashed after the first ACK was established,
    // the local recovery journal can supply ONLY this verified guard's base.
    if(prior&&!present(base,op.table,op.id)) {
      if(!base)return null
      base={...base,[op.table]:[...(base[op.table]||[]),row]}
    }
    if(!present(base,op.table,op.id))return null
    proofs.push({proof,row});result.push(bound)
  }
  return {base,intents:result,proofs}
}
// Keep old string keys on the wire. Stable bindings are device-local only;
// prefer a known identity over a name which may now refer to a different food.
function bindFavorites(previous,after,base) {
  const links=Array.isArray(previous?.[LINKS])?previous[LINKS]:[]
  const out=[]
  for(const key of after.favorites||[]) {
    const saved=links.find(l=>l?.key===key && l.id!=null)
    if(saved){out.push({key,id:saved.id});continue}
    for(const source of [previous,base,after]) {
      const matches=(source?.customFoods||[]).filter(row=>row.n===key && row.id!=null)
      if(matches.length>1)break
      if(matches.length){out.push({key,id:matches[0].id});break}
    }
  }
  if(out.length)after[LINKS]=out
  else delete after[LINKS]
  return after
}
module.exports={OUTBOX,LINKS,HELD,ALIGN,RECEIVED,exerciseBase,incomingExercises,split,sealed,publicData,record,recoveryInput,bindFavorites,qualify}
