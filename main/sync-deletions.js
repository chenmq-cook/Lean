'use strict'
// Only consume server-confirmed UUID deletions for the signed-in account.
// Never manufacture a marker from a missing row, a blank table or a local edit.
const tables=['meals','exercises','weights','customFoods']
const uuid=/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i
const bad=()=>{throw Object.assign(Error('Invalid deletion marker'),{kind:'tombstones'})}
const key=(entity,id)=>entity+':'+String(id).toLowerCase()
function union(...lists){
  const seen=new Map()
  for(const list of lists){
    if(!Array.isArray(list))bad()
    for(const e of list){
      if(!e||!tables.includes(e.entity)||typeof e.id!=='string'||!uuid.test(e.id))bad()
      seen.set(key(e.entity,e.id),{entity:e.entity,id:e.id.toLowerCase()})
    }
  }
  return [...seen.values()].sort((a,b)=>key(a.entity,a.id).localeCompare(key(b.entity,b.id),'en'))
}
function suppress(doc,markers,onDrop){
  if(!doc||!markers?.length)return doc
  const denied=new Set(markers.map(m=>key(m.entity,m.id)))
  const copy={...doc}
  for(const t of tables){
    if(!Array.isArray(doc[t]))bad()
    copy[t]=doc[t].filter(row=>{
      if(typeof row?.id!=='string'||!denied.has(key(t,row.id)))return true
      onDrop?.(t,row)
      return false
    })
  }
  return copy
}
// Delete the same UUID from both sides of the three-way comparison.
// This also lets a new weight on the same day enter under its own UUID.
// A legacy keep-hash cannot override an authenticated deletion.
function partition(core,base,local,markers){
  const filteredBase=suppress(base,markers),filteredLocal=suppress(local,markers)
  function finish(plan){
    if(plan.ok){
      plan.needsApply=core.canonical(local)!==core.canonical(plan.local)
      plan.kept={}
    }
    return plan
  }
  return {base:filteredBase,local:filteredLocal,items:[],finish}
}
const blank=()=>({version:3,meals:[],exercises:[],weights:[],customFoods:[]})
// The shared legacy merge matches weights by day. If a replica supplies a
// UUID, carry it over for a newly inserted row so future server markers apply.
// Do not invent UUIDs for legacy rows or re-key two different existing rows.
function preserveWeights(plan,input){
  if(!plan.ok)return plan
  for(const [side,other,flag] of [['local','remote','needsApply'],['remote','local','needsPut']]){
    const from=new Map(input[other].weights.map(w=>[w.date,w.id]))
    for(const w of plan[side].weights){
      const id=from.get(w.date)
      if(w.id==null&&typeof id==='string'&&uuid.test(id)){
        w.id=id
        plan[flag]=true
      }
    }
  }
  return plan
}
module.exports={union,suppress,partition,blank,preserveWeights}
