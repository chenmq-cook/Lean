'use strict'
// Explicit settings intentions only. This sidecar is never a ledger, export or revision receipt.
const fs=require('node:fs'), path=require('node:path'), {randomUUID}=require('node:crypto')
const own=(o,k)=>o!=null&&Object.hasOwn(o,k)
const obj=o=>o!==null&&typeof o==='object'&&!Array.isArray(o)
const copy=o=>structuredClone(o)
const goalFields=['baseline','deficit','exerciseCredit','kcalFuzz','kcalLow']
const resettable=['birthday','tdeeOverride','proTarget','targetWeight']
const ranges={age:[0,150,true],height:[50,300],activity:[1,3],tdeeOverride:[1,100000,true],
  deficit:[-100000,100000,true],exerciseCredit:[0,1],proTarget:[1,10000,true],carbTarget:[0,10000],
  carbRange:[0,10000],kcalFuzz:[0,100000],kcalLow:[0,100,true],targetWeight:[20,400]}
const day=s=>typeof s==='string'&&/^\d{4}-\d\d-\d\d$/.test(s)&&Number.isFinite(Date.parse(s))&&new Date(s).toISOString().startsWith(s)
const ledgerDate=now=>new Date(now+8*3600000).toISOString().slice(0,10)
const eq=(a,b)=>JSON.stringify(a)===JSON.stringify(b)
const exact=(o,keys)=>obj(o)&&Object.keys(o).length===keys.length&&keys.every(k=>own(o,k))
const finite=n=>typeof n==='number'&&Number.isFinite(n)&&Math.abs(n)<=Number.MAX_SAFE_INTEGER
function validValue(k,v,at) {
  if(v===null)return resettable.includes(k)
  if(k==='sex')return v==='male'||v==='female'
  if(k==='birthday')return day(v)&&v>='1900-01-01'&&v<=at
  const range=own(ranges,k)&&ranges[k]
  return !!range&&finite(v)&&v>=range[0]&&v<=range[1]&&(!range[2]||Number.isSafeInteger(v))
}
function validGoal(g) {
  return exact(g,goalFields)&&goalFields.every(k=>finite(g[k])&&(k==='deficit'||g[k]>=0))&&g.exerciseCredit<=1&&g.kcalLow<=100
}
function normalize(arg,at) {
  if(!obj(arg)||Object.keys(arg).some(k=>!['values','goal'].includes(k))||
     !obj(arg.values)||!Object.keys(arg.values).length||
     Object.keys(arg.values).some(k=>!validValue(k,arg.values[k],at)))throw Error('bad settings')
  const values=Object.fromEntries(Object.keys(arg.values).sort().map(k=>[k,arg.values[k]]))
  const goal=own(arg,'goal')?arg.goal:null
  if(goal!==null&&(!exact(goal,['date','value'])||!day(goal.date)||!validGoal(goal.value)))throw Error('bad goal')
  return {values,goal:goal?{date:goal.date,value:Object.fromEntries(goalFields.map(k=>[k,goal.value[k]]))}:null}
}
function rawSlot(o,k){return own(o,k)?[true,copy(o[k])]:[false]}
function pickGoal(g) {
  if(!obj(g))return g
  return Object.fromEntries(goalFields.filter(k=>own(g,k)).map(k=>[k,g[k]]))
}
function recent(history,when) {
  if(!obj(history))return null
  const d=Object.keys(history).filter(k=>day(k)&&k<=when).sort().pop()
  return d?{d,v:pickGoal(history[d])}:null
}
function observe(data,op) {
  return {profile:Object.fromEntries(Object.keys(op.values).map(k=>[k,rawSlot(data?.profile,k)])),
    goal:op.goal?recent(data?.goalHistory,op.goal.date):null}
}
// A reset (null) is fulfilled by the field being gone, not only by an
// explicit null: the cloud may delete the key instead of nulling it.
const fulfilledSlot=(observed,k,v)=>eq(observed.profile[k],[true,v])||
  (v===null&&eq(observed.profile[k],[false]))
function fulfilled(observed,op) {
  return Object.entries(op.values).every(([k,v])=>fulfilledSlot(observed,k,v))&&
    (!op.goal||eq(observed.goal?.v,op.goal.value))
}
function compatible(observed,record) {
  // Only untouched or already fulfilled target fields permit rebasing.
  const {before,op}=record
  if(!before)return false
  return Object.entries(op.values).every(([k,v])=>eq(observed.profile[k],before.profile[k])||fulfilledSlot(observed,k,v))&&
    (!op.goal||eq(observed.goal,before.goal)||eq(observed.goal?.v,op.goal.value))
}
function requestBody(op,baseRevision) {
  const profile={},reset_profile=[]
  for(const [k,v] of Object.entries(op.values)){
    if(v===null)reset_profile.push(k)
    else profile[k]=v
  }
  return {base_revision:baseRevision,...(Object.keys(profile).length?{profile}:{}),
    ...(reset_profile.length?{reset_profile}:{}),...(op.goal?{goal_today:op.goal}:{})}
}
function withoutSettings(data) {
  if(data===null)return null
  const {profile,goalHistory,...other}=data
  return other
}
function transferSettings(data,source) {
  const next=withoutSettings(data)
  for(const field of ['profile','goalHistory'])if(own(source,field))next[field]=copy(source[field])
  return next
}
function localSettings(data,local,cloud,base,today) {
  // A missing field with an unchanged common ancestor is a cloud removal.
  // Unrelated private preferences and staged settings remain local.
  const out=transferSettings(data,local),review={profile:0,historical:0,today:0}
  if(obj(cloud.profile)||obj(base?.profile)){
    const profile={...(obj(local.profile)?local.profile:{})}
    // Cloud field deletion (including the whole profile slot) follows
    // locally for unchanged fields; a locally diverged field is kept
    // and counted for review, never silently dropped or resurrected.
    for(const [k,v] of Object.entries(base?.profile||{})){
      if(own(cloud.profile,k))continue
      if(eq(profile[k],v))delete profile[k]
      else if(own(profile,k))review.profile++
    }
    for(const [k,v] of Object.entries(cloud.profile||{})){
      if(!own(profile,k)||eq(profile[k],v)||(own(base?.profile,k)&&eq(base.profile[k],profile[k])))profile[k]=copy(v)
      else review.profile++
    }
    // Whole slot deleted in cloud and nothing diverged/never-uploaded
    // remains: delete the slot here too instead of leaving {} behind.
    if(!obj(cloud.profile)&&!Object.keys(profile).length)delete out.profile
    else out.profile=profile
  }
  if(obj(cloud.goalHistory)||obj(base?.goalHistory)){
    const history={...(obj(local.goalHistory)?local.goalHistory:{})}
    // A day the cloud deleted must disappear here too when the local copy
    // is unchanged from the base, or it resurrects on a later upload.
    // A locally diverged or never-uploaded day is kept and reviewed.
    for(const k of Object.keys(history)){
      if(own(cloud.goalHistory,k))continue
      if(own(base?.goalHistory,k)&&eq(pickGoal(history[k]),pickGoal(base.goalHistory[k])))delete history[k]
      else if(own(base?.goalHistory,k))review[k===today?'today':'historical']++
    }
    for(const [k,v] of Object.entries(cloud.goalHistory||{})){
      // A device returning after midnight can receive earlier updates too.
      if(!own(history,k)||eq(pickGoal(history[k]),pickGoal(v))||
        own(base?.goalHistory,k)&&eq(pickGoal(history[k]),pickGoal(base.goalHistory[k]))){
        if(!own(history,k))history[k]=copy(v)
        else if(obj(history[k])&&obj(v))history[k]={...history[k],...copy(v)}
        else history[k]=copy(v)
      }else review[k===today?'today':'historical']++
    }
    if(!obj(cloud.goalHistory)&&!Object.keys(history).length)delete out.goalHistory
    else out.goalHistory=history
  }
  return {data:out,review}
}
function acknowledgeLocal(local,cloud,op) {
  const out=transferSettings(local,local)
  if(obj(cloud.profile)||obj(local.profile)){
    out.profile={...(obj(local.profile)?local.profile:{})}
    for(const [k,v] of Object.entries(op.values)){
      // A confirmed reset clears the field here too; keeping the old
      // local value resurrects it once the base moves past the reset.
      if(v===null||!own(cloud.profile,k))delete out.profile[k]
      else out.profile[k]=copy(cloud.profile[k])
    }
  }
  if(op.goal&&own(cloud.goalHistory,op.goal.date)&&obj(cloud.goalHistory[op.goal.date])){
    const date=op.goal.date
    out.goalHistory={...(obj(local.goalHistory)?local.goalHistory:{})}
    out.goalHistory[date]={...(obj(out.goalHistory[date])?out.goalHistory[date]:{}),...copy(cloud.goalHistory[date])}
  }
  return out
}
function store(root) {
  const name='settings-drafts-v1.json',file=path.join(root,name)
  const empty=()=>({version:1,deviceEpoch:randomUUID(),slots:{},kept:{}})
  const states=['pending','unknown','review','date','denied']
  const safeScope=k=>k.startsWith('local:')&&/^local:[A-Za-z0-9-]{16,64}$/.test(k)||
    /^[a-f0-9]{64}:[A-Za-z0-9-]{12,70}$/.test(k)
  function read(){
    let raw
    try{raw=fs.readFileSync(file,'utf8')}catch(e){if(e.code==='ENOENT')return empty();throw e}
    if(Buffer.byteLength(raw)>256*1024)throw Error('bad draft storage')
    const d=JSON.parse(raw)
    if(!obj(d)||d.version!==1||typeof d.deviceEpoch!=='string'||!safeScope('local:'+d.deviceEpoch)||
       !obj(d.slots)||Object.keys(d.slots).some(k=>!safeScope(k)||!Array.isArray(d.slots[k])||d.slots[k].length>32||
         d.slots[k].some(x=>!obj(x)||typeof x.id!=='string'||!states.includes(x.state)||!validStored(x))))throw Error('bad draft storage')
    if(!own(d,'kept'))d.kept={}
    if(!obj(d.kept)||Object.keys(d.kept).some(k=>!safeScope(k)||!Array.isArray(d.kept[k])||
       d.kept[k].length>32||d.kept[k].some(x=>!validStored(x))))throw Error('bad archived draft storage')
    return d
  }
  function validStored(x) {
    try{
      if(!['pending','unknown','review','date','denied'].includes(x.state))return false
      normalize(x.op,'9999-12-31')
      return x.before===null||obj(x.before)&&obj(x.before.profile)
    }catch{return false}
  }
  function write(d) {
    const raw=JSON.stringify(d)
    if(Buffer.byteLength(raw)>256*1024)throw Error('too many settings drafts')
    fs.mkdirSync(root,{recursive:true,mode:0o700})
    const temp=file+'.'+randomUUID()+'.tmp', fd=fs.openSync(temp,'wx',0o600)
    try {fs.writeFileSync(fd,raw);fs.fsyncSync(fd)} finally {fs.closeSync(fd)}
    require('./atomic-publish')(temp,file)
  }
  function key(d,scope){return scope?.owner&&scope.restoreEpoch?scope.owner+':'+scope.restoreEpoch:'local:'+d.deviceEpoch}
  function list(scope){const d=read();return d.slots[key(d,scope)]||[]}
  function describe(scope){
    const d=read(), scopeKey=key(d,scope), queue=d.slots[scopeKey]||[]
    const values=Object.assign({},...queue.filter(e=>!e.profileApplied).map(e=>e.op.values))
    const state=queue[0]?.state||'clean'
    return {count:queue.length,values,state,head:queue[0]?.id||null,archived:(d.kept[scopeKey]||[]).length,
      actionable:queue.some(x=>x.state==='pending'||x.state==='unknown'||
        (x.state==='date'&&!x.profileApplied)||(x.state==='review'&&x.before===null)),
      effectiveDate:queue[0]?.op.goal?.date||null,ledgerDate:queue[0]?.ledgerDate||null,
      localOnly:scopeKey.startsWith('local:'),unassigned:!scopeKey.startsWith('local:')&&(d.slots['local:'+d.deviceEpoch]?.length||0)>0}
  }
  function stage(scope,op,base) {
    const d=read(),k=key(d,scope),old=d.slots[k]||[]
    const before=base?observe(base,op):null
    const tail=old.at(-1)
    if(tail?.state==='pending'&&(!tail.op.goal||!op.goal||tail.op.goal.date===op.goal.date)){
      const merged={values:{...tail.op.values,...op.values},goal:op.goal||tail.op.goal}
      // A draft staged before the first sync has no baseline; merging a
      // later edit into it keeps that unknown earliest baseline (null,
      // healed at send time) instead of stranding two drafts whose
      // baselines can never both match.
      const mergedBefore=before&&tail.before?
        {profile:{...before.profile,...tail.before.profile},
         goal:tail.op.goal?tail.before.goal:before.goal}:null
      old[old.length-1]={id:randomUUID(),op:merged,before:mergedBefore,state:'pending'}
    } else {
      if(old.length>=32)throw Error('too many settings drafts')
      old.push({id:randomUUID(),op,before,state:'pending'})
    }
    d.slots[k]=old;write(d)
    return describe(scope)
  }
  function update(scope,id,change,confirmed) {
    const d=read(),k=key(d,scope),q=d.slots[k]||[],index=q.findIndex(x=>x.id===id)
    if(index<0)return false
    // An edit may arrive while PATCH is in flight. Move its preimage in
    // the same rename that settles the predecessor, including after restart.
    const prior=q[index]
    if(confirmed&&prior.before)for(const later of q.slice(index+1)){
      if(!later.before||later.state!=='pending')continue
      for(const [field,slot] of Object.entries(confirmed.profile))
        if(own(later.op.values,field)&&eq(later.before.profile[field],prior.before.profile[field]))
          later.before.profile[field]=slot
      if(confirmed.goal&&later.op.goal?.date===prior.op.goal?.date&&eq(later.before.goal,prior.before.goal))
        later.before.goal=confirmed.goal
    }
    if(change===null)q.splice(index,1)
    else Object.assign(q[index],change)
    if(q.length)d.slots[k]=q
    else delete d.slots[k]
    write(d);return true
  }
  function archive(scope,id) {
    const d=read(),k=key(d,scope),q=d.slots[k]||[]
    if(q[0]?.id!==id)return false
    const previous=d.kept[k]||[]
    if(previous.length>=32)throw Error('too many preserved drafts')
    d.kept[k]=[...previous,q.shift()]
    if(!q.length)delete d.slots[k]
    write(d);return true
  }
  function rotateDevice(){const d=read();d.deviceEpoch=randomUUID();write(d)}
  return {list,describe,stage,update,archive,rotateDevice}
}
module.exports={store,normalize,ledgerDate,day,withoutSettings,transferSettings,localSettings,acknowledgeLocal,observe,fulfilled,compatible,requestBody}
