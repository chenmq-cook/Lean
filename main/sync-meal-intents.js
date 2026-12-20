'use strict'
const {randomUUID}=require('node:crypto')
const uuid=id=>typeof id==='string'&&/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(id)
const records=require('./sync-records')
const find=(doc,id)=>doc?.meals?.find(row=>row.id===id)
const undoTables=['meals','exercises','weights']
const slot=(table,id)=>table==='weights'?id:String(id).toLowerCase()
// Undo remains a local gesture. A marker retires the original UUID even
// when the deletion receipt was lost. Only the explicit undo gets a new one.
function undo(previous,data,actions,meta,next){
  for(const key of actions){
    if(!undoTables.includes(key?.table)||key.undo!==true)continue
    const {table,id}=key,k=slot(table,id),row=records.get(data,table,k)
    if(!uuid(row?.id)||records.get(previous.data,table,k)!==null||
       next.some(op=>op.table===table&&op.id===id))continue
    const pending=previous.intents.some(op=>op.table===table&&op.id===id&&(op.recordConsent||op.intentVersion===1)&&
       op.owner===meta.owner&&op.epoch===meta.restoreEpoch)
    if(!pending&&!records.isMarked(meta.markers||[],table,row))continue
    next.push({table,id,originalId:row.id,restoreAs:randomUUID(),owner:meta.owner,epoch:meta.restoreEpoch})
  }
}
function restore(local,meta,markers,scopedRemote=null,scopedBase=null){
  const intents=[]
  let data=local.data
  for(const op of local.intents){
    if(!op.restoreAs){intents.push(op);continue}
    const {table,id}=op,key=slot(table,id)
    if(op.owner!==meta.owner||op.epoch!==meta.restoreEpoch||!undoTables.includes(table)||
       !uuid(op.restoreAs)||records.isMarked(markers,table,{id:op.restoreAs}))throw Error('invalid restoration')
    const row=records.get(data,table,key)
    if(!uuid(row?.id)||row.id!==(op.originalId||id))throw Error('invalid restoration')
    if(records.isMarked(markers,table,row))data=records.replace(data,table,key,{...row,id:op.restoreAs})
    else if(scopedRemote){
      // A verified live original needs no replacement. Keeping restoreAs
      // would fence this slot whenever unrelated conflicts block full apply.
      const remote=records.get(scopedRemote,table,key)
      if(uuid(remote?.id)&&remote.id.toLowerCase()===row.id.toLowerCase())continue
      // prepareSave may already have assigned a new weight UUID after
      // a preview saw the old tombstone. The new UUID has no receipt yet.
      if(table==='weights'&&remote===null&&records.isMarked(markers,table,records.get(scopedBase,table,key)))continue
      intents.push(op)
    }
  }
  return {data,intents}
}
// A later edit to the target is never silently approved. It can remain hidden
// and staged while unrelated rows reconcile. Bind the displayed choice to the
// exact newly observed version, including opaque fields, owner and restore era.
function reconcile(core,deleted,qualified,meta,reply,choice){
  const test=intents=>core.pendingDeletions({base:deleted.base,local:deleted.local,remote:reply.data,
    revision:reply.revision,owner:meta.owner,epoch:meta.restoreEpoch,intents})
  const checked=test(qualified.intents)
  const contested=new Set(checked.blocked.filter(b=>b.reason==='changed-remotely').map(b=>b.intent))
  const valid=new Set([...checked.pending,...contested])
  let updated=false,review=null,approved=null,kept=null
  const intents=[]
  for(const original of qualified.intents){
    let op=original
    if(valid.has(op)&&op.table==='meals'&&(op.intentVersion===1||op.intentVersion===undefined)&&uuid(op.id)){
      const legacy=op.intentVersion===undefined
      if(legacy){op={...op,intentVersion:1,review:'legacy'};updated=true}
      const row=find(reply.data,op.id)
      if(contested.has(original)){
        const current=core.captureDeletion({base:reply.data,local:reply.data,revision:reply.revision,
          owner:meta.owner,epoch:meta.restoreEpoch,table:'meals',id:op.id})
        if(!current)throw Error('cannot review')
        // Only this one hidden row may adopt the new baseline for comparison.
        // The durable review flag prohibits sending until a matching choice.
        deleted.base={...deleted.base,meals:deleted.base.meals.map(r=>r.id===op.id?row:r)}
        op={...current,intentVersion:1,review:'edited'}
        updated=true
      }else if(meta.rejectedMeals?.includes(core.hash(op))&&!op.review){
        op={...op,review:'rejected'};updated=true
      }
      if(op.review&&!review){
        const evidence=core.hash(['meal-review-v1',op,row]),key=core.hash(['meal-review',evidence])
        const desc=[row.date,row.name,row.kcal==null?'':row.kcal+' kcal'].filter(Boolean).join(' · ').slice(0,110)
        const label=op.review==='legacy'?'旧版删除需要确认':op.review==='edited'?'待删饮食已被其他设备修改':'云端未接受删除'
        review={key,evidence,canChoose:true,label,local:'确认删除这条云端记录',remote:'保留并恢复：'+desc}
        if(choice?.[key]==='remote'){
          kept={operation:original,row}
          deleted.local={...deleted.local,meals:[...deleted.local.meals,row]}
          updated=true;continue
        }
        if(choice?.[key]==='local')approved=op.id
      }
    }
    intents.push(op)
  }
  if(choice&&(!review||!Object.hasOwn(choice,review.key)))throw Error('stale meal choice')
  return {outbox:updated?test(intents):checked,updated,review,approved,kept}
}
function unknowns(doc,base,remote){
  if(!doc?.meals||!base?.meals||!remote?.meals)return doc
  const nutrients=['kcal','protein','carbs','fat']
  let changed=false
  const meals=doc.meals.map(row=>{
    if(!uuid(row.id)||!nutrients.some(k=>row[k]===null))return row
    const prior=find(base,row.id),actual=find(remote,row.id)
    if(!prior||!actual||row.date!==prior.date||row.date!==actual.date)return row
    const copy={...row}
    for(const key of nutrients)if(row[key]===null&&!Object.hasOwn(prior,key)&&!Object.hasOwn(actual,key)){
      changed=true;delete copy[key]
    }
    return copy
  })
  return changed?{...doc,meals}:doc
}
module.exports={undo,restore,reconcile,unknowns}
