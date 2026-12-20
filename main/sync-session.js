'use strict'
// No URLs or background network activity on startup. Transport is main process only.
const fs = require('node:fs'), path = require('node:path')
const {randomUUID,createHash} = require('node:crypto')
const digest = text => createHash('sha256').update(text).digest('hex')
const {partition,union,preserveWeights}=require('./sync-deletions')
const intentBook = require('./sync-intent-book')
const mealIntents=require('./sync-meal-intents')
const settings = require('./settings-journal')
const records = require('./sync-records')
const counts = data => ['meals','exercises','weights','customFoods'].map(k=>data[k]?.length || 0)
function deletionCounts(intents=[]) {
  const recordDeletions=intents.filter(x=>x.recordConsent&&!x.localOnly&&!x.awaitingHash&&!x.review).length
  const pendingDeletions=intents.filter(x=>x.table==='meals'&&x.intentVersion===1&&!x.restoreAs).length
  return {pendingDeletions,recordDeletions,localHidden:intents.filter(x=>x.table!=='meals').length}
}
function secrets(keyring) {
  let box, sealed = false
  function clear() { box?.fill(0); box = null; sealed = false }
  return {
    clear,
    set(token) {
      clear()
      if (typeof token !== 'string' || !token || token.length > 4096) throw Error('bad token')
      // Windows: use safeStorage. Where OS protection is absent use memory only.
      if (keyring?.isEncryptionAvailable() && keyring.getSelectedStorageBackend?.() !== 'basic_text') {
        box = keyring.encryptString(token)
        sealed = true
      } else box = Buffer.from(token)
    },
    get() {
      if (!box) throw Error('not signed in')
      return sealed ? keyring.decryptString(box) : box.toString()
    }
  }
}
function ledger(root) {
  const file = path.join(root,'state.json')
  return {
    read() {
      let raw
      try { raw = fs.readFileSync(file,'utf8') }
      catch(e) { if(e.code==='ENOENT') return {}; throw e }
      const m = JSON.parse(raw)
      if(m?.schema!==1 || !/^[a-f0-9]{64}$/.test(m.owner) ||
         (m.base && (!Number.isSafeInteger(m.revision) || m.revision < 0))) throw Error('bad ledger')
      return m
    },
    write(value) {
      fs.mkdirSync(root,{recursive:true,mode:0o700})
      const tmp = file+'.'+randomUUID()+'.tmp'
      const fd = fs.openSync(tmp,'wx',0o600)
      try { fs.writeFileSync(fd,JSON.stringify({...value,schema:1})); fs.fsyncSync(fd) }
      finally { fs.closeSync(fd) }
      require('./atomic-publish')(tmp,file)
    }
  }
}
const messages = {
  wrong_current_password:'当前密码不正确，请重新输入。登录状态未改变。',
  size:'账本超出同步大小限制，请先备份并核对记录。',
  delete_unconfirmed:'还未核实这条饮食的云端删除结果。请重新核对，本机其他记录未改动。',
  invalid_recovery_token:'恢复码无效或已过期，请重新申请。', capability:'当前服务器尚未确认支持此账号功能。', claim:'请先确认本机账本归属；没有上传或打开推送。', secure:'无法更新安全会话。请保留本机记录并检查权限。',
  snapshot_requires_review:'本次快照需要核对。未覆盖本机记录。',
  record_validation:'云端不接受这一条记录的格式。未改动其他记录。',
  deletion_not_supported:'服务器不支持这类删除。改动仍留在本机。',
  write_rejected:'服务器未接受这次写入。未覆盖本机记录，请核对后重试。',
  busy:'正在处理上次操作，请稍后再试。', offline:'请先登录账号。', expired:'登录已失效。请重新登录，本机记录仍在。',
  other:'本机记录已关联其他账号。请使用原账号登录。', stale:'记录或登录状态已变，请重新预览。',
  protocol:'云端返回的版本或账号异常，已暂停同步。', invalid:'无法安全合并，请核对记录和数据版本。',
  storage:'本机存储失败，已暂停同步。请检查磁盘空间和备份后重新预览。', network:'连接中断，下次预览会先核对对端结果。',
  invalid_credentials:'账号或密码不正确。', invalid_invite:'邀请码不可用。', username_taken:'该账号已存在。', rate_limited:'尝试次数过多，请稍后重试。', bad_request:'请检查账号、密码或邀请码格式。', tombstones:'删除标记不完整，已暂停同步。本机记录未改动。', staging_account:'此测试版只允许使用指定的联测账号。', session_not_found:'该设备已退出，请刷新列表。', logout_pending:'已断开本机同步，但未能确认远端会话注销。', redirect:'同步地址异常，已拒绝重定向。',
  canceled:'操作已取消。', conflict:'另一台设备刚有更新，已按新版本重新核对。'
}
class SyncError extends Error {
  constructor(code) { super(messages[code]); this.code=code }
}
const fail = code => {throw new SyncError(code)}
function disk(fn) {
  try { return fn() } catch(err) {if(err instanceof SyncError) throw err; fail('storage')}
}
function session({core,api,store,book,vault=secrets(),leases=null,drafts=null,settingsOutbox=null,now=Date.now,onSignal=()=>{},streamDelay=ms=>ms+Math.floor(Math.random()*250)}) {
  if(!['mock','online'].includes(api.type)) throw Error('This sync mode is disabled')
  const mock=api.type==='mock'
  const stable=api.stableOwnership===true
  const restoreLogout=Symbol('restore logout')
  const ownerKey=owner=>digest((stable?'lean-sync/stable-owner-v1/':'lean-sync/'+api.type+'/')+owner)
  let claim=null,resuming=false,revokeActive=null,warning='',refreshAfter=0,writeHold=null,authExpired=false
  const rawLease=(u,token)=>({ownerId:u.accountId,token,expiresAt:u.expiresAt})
  function revokeQueued(){
    if(!leases||revokeActive)return revokeActive
    revokeActive=(async()=>{
      const queue=leases.read().revokes
      for(const x of queue){
        if(x.expiresAt>now()){
          try{await api.revoke(x.token)}
          catch(e){if(![401,403].includes(e.status))return false}
        }
        leases.done(x.token)
      }
      return true
    })().catch(()=>false).finally(()=>{revokeActive=null})
    return revokeActive
  }
  function badAuth(expired=true){
    authExpired=expired
    if(stable&&leases)try{leases.consume()}catch{warning=messages.secure}
    reset()
  }
  let user, ticket, active, epoch=0, stream, streamTimer, streamExpiry, applied=0, announced=0, probe, probeAt=-Infinity, pushState='off', verified=null, recordPendingCount=0
  // The isolated append path has already committed to canonical SHA-256.
  // Use the platform implementation on exactly the same UTF-8 bytes.
  if(api.appendMeal||stable)core={...core,hash:value=>digest(core.canonical(value))}
  const appendAdapter=api.appendMeal&&require('./sync-append')
  let hint=null,beforeSave=null
  function stopEvents(){
    hint=beforeSave=null
    clearTimeout(streamTimer)
    clearTimeout(streamExpiry)
    stream?.abort()
    stream=null
    probe=null
    probeAt=-Infinity
    pushState='off'
  }
  function startEvents(meta){
    if(!api.subscribe)return
    stopEvents()
    applied=announced=meta.revision||0
    const start=epoch, owner=user
    let delay=500, unavailableWait=30000
    const current=()=>epoch===start&&user===owner
    const emit=value=>onSignal({...value,epoch})
    const phase=(value,extra={})=>{
      if(pushState===value&&!Object.keys(extra).length)return
      pushState=value
      emit({pushState:value,...extra})
    }
    const expire=()=>{
      if(!current())return
      if(owner.expiresAt>now()){streamExpiry=setTimeout(expire,Math.min(owner.expiresAt-now(),2147483647));streamExpiry.unref?.();return}
      badAuth()
      emit({auth:true})
    }
    const connect=()=>{
      if(!current())return
      if(owner.expiresAt<=now()){expire();return}
      const ctrl=new AbortController()
      const connectedAt=now()
      stream=ctrl
      if(pushState==='off')phase('connecting')
      const onOpen=()=>{
        if(current()&&!ctrl.signal.aborted&&pushState!=='degraded')phase('connecting')
      }
      const onReady=()=>{
        if(!current()||ctrl.signal.aborted)return
        // Even the first successful stream may be late. Verify current data.
        announced=applied
        unavailableWait=30000
        delay=500
        phase('live',{refresh:true})
      }
      const onRevision=value=>{
        if(!current()||ctrl.signal.aborted||!Number.isSafeInteger(value)||value<=Math.max(applied,announced))return
        announced=value
        emit({revision:value,...(hint?.body.base_revision+1===value?{direct:true}:{})})
      }
      const onAppend=body=>{
        if(!current()||ctrl.signal.aborted||!Number.isSafeInteger(body?.base_revision))return
        const rev=body.base_revision+1
        if(rev<=Math.max(applied,announced))return
        hint=(!active&&!ticket&&verified?.epoch===epoch&&body.accountId===owner.accountId&&
          body.base_revision===applied&&pushState==='live')?{body,epoch,generation:book.generation()}:null
        onRevision(rev) // A rejected append still wakes the ordinary reader.
      }
      Promise.resolve().then(()=>api.subscribe(vault.get(),{since:applied,signal:ctrl.signal,onOpen,onReady,onRevision,
        ...(api.appendMeal?{onAppend}:{})}))
        .then(()=>{throw Error('closed')}).catch(e=>{
          if(!current()||ctrl.signal.aborted)return
          hint=beforeSave=verified=null
          if(e.kind==='identity'||e.status===401||e.status===403){badAuth();emit({auth:true});return}
          if(now()-connectedAt>65000)delay=500
          const unavailable=e.kind==='unsupported'
          const wait=unavailable?unavailableWait:delay
          if(unavailable)unavailableWait=Math.min(120000,unavailableWait*2)
          phase('degraded',{route:unavailable?'unavailable':e.kind==='protocol'?'invalid':'disconnected'})
          streamTimer=setTimeout(connect,streamDelay(wait))
          streamTimer.unref?.()
          delay=Math.min(30000,delay*2)
        }).finally(()=>{if(stream===ctrl)stream=null})
    }
    probe=()=>{
      if(!current()||stream||now()-probeAt<5000)return
      clearTimeout(streamTimer)
      probeAt=now()
      connect()
    }
    expire()
    connect()
  }
  let eager=null,settingsSeen=null
  function reset() {
    settingsSeen=null
    claim=null;resuming=false;writeHold=null
    eager=null
    epoch++
    stopEvents()
    active?.abort()
    active = ticket = user = verified = null
    vault.clear()
    api.clear?.()
  }
  function status() {
    if (user && user.expiresAt<=now()) badAuth()
    if(claim&&claim.result.expiresAt<=now())reset()
    return {mode:api.type,loggedIn:!!user,label:user?(api.label?.()||user.label):'',busy:!!active,epoch,push:!!api.subscribe,
      claimId:claim?.id||null,claimLabel:claim?.result.label||'',recordPending:user?recordPendingCount:0,writeBlocked:!!writeHold,reviewMessage:writeHold?messages[writeHold.reason]||messages.write_rejected:'',resuming,secure:!!leases?.safe(),warning,authExpired,...(api.subscribe?{revision:user?applied:0,pushState}:{})}
  }
  function check(start) {
    if(epoch!==start) fail('canceled')
    if(user && user.expiresAt<=now()) {badAuth(); fail('expired')}
  }
  function read() {
    const meta = disk(()=>store.read())
    if(meta.owner && meta.owner!==user?.key) fail('other')
    // Renderer needs this to trigger replay of a durable scoped queue
    // (e.g. after a lost ack or a restart); it is not derivable renderer-side.
    recordPendingCount=Array.isArray(meta.recordPending)?meta.recordPending.length:0
    return meta
  }
  function prepareSave(previous,data,actions) {
    // Re-adding a weight on a day whose deletion already synced must not
    // reuse the tombstoned UUID (the renderer reuses it as an undo
    // shortcut): the marker would swallow the new row. A row that was
    // already present before this save is a stale copy and stays
    // suppressed; only a genuinely re-added row is re-keyed, stably
    // reusing the re-keyed id already on disk across saves.
    try{
      const meta0=disk(()=>store.read())
      const markers=meta0.markers||[]
      if(markers.length&&Array.isArray(data?.weights)&&Array.isArray(previous?.data?.weights)){
        const denied=new Set(markers.filter(m=>m.entity==='weights').map(m=>String(m.id).toLowerCase()))
        const beforeByDate=new Map(previous.data.weights.map(w=>[w.date,w]))
        let changed=false
        const weights=data.weights.map(w=>{
          if(!w||typeof w.id!=='string'||!denied.has(w.id.toLowerCase()))return w
          const before=beforeByDate.get(w.date)
          if(before&&String(before.id).toLowerCase()===w.id.toLowerCase())return w
          changed=true
          const stable=before&&typeof before.id==='string'&&!denied.has(before.id.toLowerCase())?before.id:randomUUID()
          return {...w,id:stable}
        })
        if(changed)data={...data,weights}
      }
    }catch{}
    // A device can be offline; the persistent journal owner/restore generation
    // must still be the same one which confirmed the row. Never trust an owner,
    // revision, hash, or queue supplied by the renderer or a backup.
    const meta=actions.length?disk(()=>store.read()):null
    if(user && meta?.owner && meta.owner!==user.key)fail('other')
    // An old stepper could serialize a missing nutrient as null. Only use
    // the original absent-key representation for intent capture. A subsequent
    // authenticated read must confirm the same absence before any repair.
    const observed=meta?.base?{...previous,data:mealIntents.unknowns(previous.data,meta.base,meta.base)}:previous
    const anchored=meta?.base?{...meta,base:records.effectiveBase(core,meta,previous.data,
      intentBook.exerciseBase(core,meta,meta.base,previous.data,Number.MAX_SAFE_INTEGER))}:meta
    const next=intentBook.record(core,anchored,observed,data,actions)
    // A scoped insert may have reached the server before the response was
    // lost. Persist the explicit click with the local removal, but grant no
    // delete authority until this exact insert has a positive receipt.
    // A bound journal can record a click offline, including after expiry.
    // Only a later authenticated session of this same owner and epoch sends it.
    const bound=stable&&meta?.owner&&meta.restoreEpoch&&meta.base&&!meta.restored
    if(bound&&meta.recordPending?.length){
      const queue=readRecordQueue(meta)
      for(const action of actions){
        const table=action?.table
        if(action?.undo||!records.tables.includes(table)||!Array.isArray(data[table]))continue
        const key=table==='weights'?action.id:String(action.id).toLowerCase()
        if(records.get(data,table,key)!==null||records.get(anchored.base,table,key)!==null||
           next.intents.some(i=>i.table===table&&i.id===action.id))continue
        const matches=queue.filter(x=>x.body.entity===table&&x.key===key)
        if(matches.length!==1)continue
        const {body}=matches[0]
        if(body.op!=='upsert'||body.expected!==null||body.row?.id!==body.id||
           records.idOf(table,body.row)!==key)continue
        const op=core.captureDeletion({base:records.replace(anchored.base,table,key,body.row),
          local:previous.data,revision:body.base_revision,owner:meta.owner,epoch:meta.restoreEpoch,table,id:action.id})
        if(op){next.intents.push({...op,awaitingRecord:body.op_id});next.added=true}
      }
    }
    if(next.added&&stable&&meta?.owner&&meta.restoreEpoch&&!meta.restored){
      for(const op of next.intents){
        if(previous.intents.includes(op)||op.awaitingRecord||op.restoreAs)continue
        const row=records.tables.includes(op.table)&&records.get(anchored.base,op.table,
          op.table==='weights'?op.id:String(op.id).toLowerCase())
        if(op.awaitingHash){
          // The click survives a full PUT in flight. The guard is inert
          // until qualify verifies that entire PUT on a later GET.
          const saved=records.get(meta.pending?.input,op.table,op.table==='weights'?op.id:String(op.id).toLowerCase())
          if(records.uuid(saved?.id)&&records.tables.includes(op.table))op.recordConsent=true
        }else if(records.uuid(row?.id)){
          op.revision=records.deletionRevision(core,meta,previous.data,op)
          op.recordConsent=true
        }
        if(op.table==='meals'&&records.uuid(op.id)&&api.deleteMeal)op.intentVersion=1
      }
    }
    if(bound)mealIntents.undo(previous,data,actions,meta,next.intents)
    if(next.added)disk(()=>book.backup(previous.data))
    data=intentBook.publicData(data)
    if(settingsOutbox)data=settings.transferSettings(data,previous.data)
    const held=previous.data?.[intentBook.HELD]
    if(held)data={...data,[intentBook.HELD]:held}
    const accepted=previous.data?.[intentBook.ALIGN]
    if(accepted)data={...data,[intentBook.ALIGN]:accepted}
    if(previous.data?.[records.privateKey])data={...data,[records.privateKey]:previous.data[records.privateKey]}
    const received=previous.data?.[intentBook.RECEIVED]
    if(received)data={...data,[intentBook.RECEIVED]:received}
    if(api.appendMeal) {
      beforeSave=!actions.length&&previous.data&&!previous.intents.length&&!next.intents.length?
        {epoch,generation:book.generation()+1,oldHash:core.hash(previous.data),newHash:core.hash(data)}:null
    }
    return intentBook.sealed(data,next.intents)
  }
  function current() {
    const {data,intents}=disk(()=>book.readJournal?book.readJournal():{data:book.read(),intents:[]})
    return {data,intents,hash:core.hash(intents.length?[data,intents]:data),generation:book.generation()}
  }
  function match(t) {
    check(t.epoch)
    const local = current()
    if(local.hash!==t.hash || local.generation!==t.generation) fail('stale')
    return local
  }
  function settingsScope(meta) {
    if(!settingsOutbox||book.isGuest?.())return null
    meta=meta??disk(()=>store.read())
    if(!meta.owner||!meta.restoreEpoch||meta.restored)return null
    if(user?.key===meta.owner)return {owner:meta.owner,restoreEpoch:meta.restoreEpoch}
    if(user||claim)return null
    if(stable&&meta.base)return {owner:meta.owner,restoreEpoch:meta.restoreEpoch}
    if(!leases)return null
    const remembered=disk(()=>leases.read()).session
    return remembered&&ownerKey(remembered.ownerId)===meta.owner?
      {owner:meta.owner,restoreEpoch:meta.restoreEpoch}:null
  }
  // A record choice or a held snapshot cannot authorize a settings
  // write, but neither is needed for the independent field-level PATCH.
  const settingsBusy=()=>!!ticket&&ticket.stage!=='choose'
  function settingsStatus() {
    if(!settingsOutbox)return {settings:{count:0,state:'unavailable'}}
    const scope=settingsScope(), view=disk(()=>settingsOutbox.describe(scope))
    const review=scope?disk(()=>store.read()).settingsReview:null
    return {settings:{...view,review,deferred:!!scope&&view.count>0&&settingsBusy()}}
  }
  function stageSettings(arg) {
    if(!settingsOutbox)fail('invalid')
    const meta=disk(()=>store.read()),scope=settingsScope(meta)
    let op
    try{op=settings.normalize(arg,settings.ledgerDate(now()))}catch{fail('bad_request')}
    // meta.base is an actual previous authenticated snapshot. For an unknown
    // or unclaimed journal never substitute the screen defaults for a base.
    const base=scope&&meta.base&&!meta.restored?meta.settingsBase||meta.base:null
    disk(()=>settingsOutbox.stage(scope,op,base))
    return settingsStatus()
  }
  // Validate against both the last applied snapshot and any newer partial
  // observation *before* persisting markers. An invalid GET must leave neither
  // a new read floor nor a deletion behind.
  function observeRead(meta,r){
    const hash=core.hash(r.data),markers=union(meta.markers||[],r.markers||[])
    const markerPresent=meta.markerPresent===true||r.hasMarkers===true
    const signed=core.hash([hash,markers]),seen=meta.seen
    if(seen&&r.revision<seen.revision)fail('protocol')
    if(seen?.revision===r.revision&&(seen.hash!==hash||seen.signed&&seen.signed!==signed||
       seen.wireHash&&r.wireHash&&seen.wireHash!==r.wireHash))fail('protocol')
    if(meta.revision===r.revision&&meta.base&&(core.hash(meta.base)!==hash||
       meta.appliedWire&&r.wireHash&&meta.appliedWire!==r.wireHash||
       meta.appliedSigned&&meta.appliedSigned!==signed))fail('protocol')
    if(meta.pending?.from===r.revision&&hash!==meta.pending.originalHash)fail('protocol')
    if(seen?.revision!==r.revision||!seen.signed||!seen.wireHash&&r.wireHash||meta.markerPresent!==markerPresent)
      disk(()=>store.write({...meta,markers,markerPresent,seen:{revision:r.revision,hash,signed,
        wireHash:r.wireHash||(seen?.revision===r.revision?seen.wireHash:undefined)}}))
    return {markers,markerPresent,hash,signed}
  }
  function checkedSettingsRead(r,meta,actor) {
    if(r?.accountId!==actor.accountId||!Number.isSafeInteger(r.revision)||r.data?.version!==3||
       r.revision<Math.max(meta.revision??0,meta.seen?.revision??0,meta.pending?.from??0,
          announced,settingsSeen?.owner===actor.key?settingsSeen.revision:0)||
       r.empty&&r.revision!==0)fail('protocol')
    observeRead(meta,r)
    settingsSeen={owner:actor.key,revision:r.revision}
    return r
  }
  async function reviewSettings(run) {
    const scope=settingsScope(), actor=user
    if(!settingsOutbox||!scope||!actor)return settingsStatus()
    const draft=disk(()=>settingsOutbox.list(scope))[0]
    if(!draft)return settingsStatus()
    const initial=read()
    const readback=await api.get(vault.get(),run.signal,initial.markers)
    check(run.epoch)
    const current=read()
    if(user!==actor||current.owner!==scope.owner||current.restoreEpoch!==scope.restoreEpoch||current.restored)fail('stale')
    checkedSettingsRead(readback,current,actor)
    // User requested a read only: no PATCH, no applied revision advancement, no queue removal.
    return {...settingsStatus(),settingsReadback:settings.fulfilled(settings.observe(readback.data,draft.op),draft.op)?'matches':'different'}
  }
  function archiveSettings(id) {
    if(!settingsOutbox||typeof id!=='string'||!disk(()=>settingsOutbox.archive(settingsScope(),id)))fail('stale')
    return settingsStatus()
  }
  async function syncSettings(run) {
    if(!settingsOutbox||!api.patchSettings||!user||!settingsScope()||settingsBusy())return settingsStatus()
    const scope=settingsScope(), actor=user, queue=disk(()=>settingsOutbox.list(scope))
    if(!queue.length)return settingsStatus()
    const token=vault.get()
    let fetching=null,lastOutcome=null,appliedSettings=null
    const appliedValues={},appliedGoals={}
    const moved=state=>({...settingsStatus(),settingsOutcome:state,
      ...(appliedSettings?{appliedSettings}:{})})
    const scopeCheck=()=>{
      check(run.epoch)
      const meta=read()
      if(user!==actor||meta.owner!==scope.owner||meta.restoreEpoch!==scope.restoreEpoch||meta.restored)fail('stale')
      return meta
    }
    const get=async()=>{
      const meta=scopeCheck()
      const r=await api.get(token,run.signal,meta.markers)
      return checkedSettingsRead(r,scopeCheck(),actor)
    }
    // One draft attempt. A blocked head (crossed midnight, review,
    // denied) never blocks later drafts: the caller skips to the next.
    // A crossed-midnight draft still uploads its profile part; only the
    // dated goal stays behind, marked profileApplied.
    async function attempt(intent){
      const {op}=intent
      const save=change=>disk(()=>settingsOutbox.update(scope,intent.id,change))
      if(intent.state==='denied'||intent.state==='date'&&intent.profileApplied)
        return {outcome:intent.state,skip:true}
      const today=settings.ledgerDate(now())
      const profileOnly=!!op.goal&&op.goal.date!==today
      const effective=profileOnly?{values:op.values,goal:null}:op
      const done=r=>{
        scopeCheck()
        if(book.applySettings){
          const snapshot=current(), d=effective.goal?.date, day=settings.ledgerDate(now())
          const existing=d&&snapshot.data.goalHistory?.[d], incoming=d&&r.data.goalHistory?.[d]
          if(d&&d<day&&Object.hasOwn(snapshot.data.goalHistory||{},d)&&
             (incoming===undefined||core.canonical(existing)!==core.canonical(incoming))){
            save({state:'date',ledgerDate:day});return {outcome:'date'}
          }
          const revised=settings.acknowledgeLocal(snapshot.data,r.data,effective)
          if(core.canonical(revised)!==core.canonical(snapshot.data)){
            disk(()=>book.backup(snapshot.data))
            disk(()=>book.applySettings(revised,snapshot.intents))
          }
          // Unlike an ordinary apply, neither the whole-journal revision nor
          // the renderer's in-progress diary edits move on this settings receipt.
          appliedSettings={}
          for(const k of ['profile','goalHistory'])if(Object.hasOwn(revised,k))appliedSettings[k]=revised[k]
        }
        const meta=scopeCheck()
        disk(()=>store.write({...meta,settingsBase:settings.acknowledgeLocal(settings.transferSettings({},meta.settingsBase||meta.base||{}),r.data,effective)}))
        for(const [k,v] of Object.entries(effective.values))appliedValues[k]=v
        if(effective.goal)appliedGoals[effective.goal.date]=effective.goal.value
        const settled=disk(()=>settingsOutbox.update(scope,intent.id,
          profileOnly?{state:'date',ledgerDate:settings.ledgerDate(now()),profileApplied:true}:null,
          settings.observe(r.data,effective)))
        if(settled)queueMicrotask(()=>{
          if(epoch===run.epoch&&user===actor)onSignal({epoch,revision:r.revision,refresh:true,settings:true})
        })
        return {outcome:profileOnly?'date':'observed'}
      }
      if(!fetching)fetching=await get()
      // Fields an earlier draft in this same pass just applied are not a
      // concurrent cloud change for a later draft touching them.
      const compatibleWith=(observed,record)=>{
        if(!record.before)return false
        const adjusted={profile:{...observed.profile},goal:observed.goal}
        for(const k of Object.keys(effective.values))
          if(Object.hasOwn(appliedValues,k)&&
             core.canonical(adjusted.profile[k])===core.canonical([true,appliedValues[k]]))
            adjusted.profile[k]=record.before.profile[k]
        if(effective.goal&&Object.hasOwn(appliedGoals,effective.goal.date)&&
           core.canonical(adjusted.goal?.v)===core.canonical(appliedGoals[effective.goal.date]))
          adjusted.goal=record.before.goal
        return settings.compatible(adjusted,{...record,op:effective})
      }
      for(let tries=0;tries<2;tries++){
        scopeCheck()
        const observed=settings.observe(fetching.data,effective)
        if(settings.fulfilled(observed,effective))return done(fetching)
        if(effective.goal&&effective.goal.date!==settings.ledgerDate(now())){
          // Crossed midnight mid-pass: keep the goal, upload profile next pass.
          save({state:'date',ledgerDate:settings.ledgerDate(now())});return {outcome:'date'}
        }
        // A draft staged before the first sync has no baseline. Adopt the
        // authenticated cloud state as its baseline and send the explicit
        // edit, instead of parking it in review forever.
        if(intent.before===null){
          intent={...intent,before:settings.observe(fetching.data,op)}
          save({before:intent.before})
        }
        // Unknown PATCH: read back first. A fresh revision-bound PATCH is
        // safe only if the touched fields still match the original baseline.
        // A review draft whose fields match again heals the same way.
        if(!compatibleWith(observed,intent)){
          save({state:'review'});return {outcome:'review'}
        }
        // Persist uncertainty before touching the bearer. A process loss
        // between dispatch and response forces a fresh compatibility check.
        if(!save({state:'unknown'}))return {outcome:'review',skip:true}
        let ack
        const attemptedBase=fetching.revision
        try{
          ack=await api.patchSettings(token,effective,attemptedBase,run.signal)
          scopeCheck()
        }catch(e){
          scopeCheck()
          if(e.kind==='identity'||[401,403].includes(e.status))throw e
          if(e.kind==='goal_date_not_editable'){
            save({state:'date',ledgerDate:e.ledgerDate});return {outcome:'date'}
          }
          if(e.kind==='settings_denied'||(e.status===400||e.status===404||e.status===405)){
            save({state:'denied'});return {outcome:'denied',stop:true}
          }
          fetching=await get() // also the only recovery for a lost acknowledgement
          const next=settings.observe(fetching.data,effective)
          if(settings.fulfilled(next,effective))return done(fetching)
          if(e.kind==='stale_settings'&&tries===0&&Number.isSafeInteger(e.revision)&&e.revision>attemptedBase&&
             fetching.revision>attemptedBase&&fetching.revision>=e.revision&&compatibleWith(next,intent)){
            continue // new authoritative revision, only untouched settings intent
          }
          if(compatibleWith(next,intent)&&(!e.status||e.kind==='stale_settings'||e.status>=500)){
            save({state:'pending'});return {outcome:'pending',stop:true}
          }
          save({state:'review'});return {outcome:'review'}
        }
        fetching=await get()
        if(fetching.revision>=ack.revision&&settings.fulfilled(settings.observe(fetching.data,effective),effective))return done(fetching)
        save({state:'review'});return {outcome:'review'}
      }
      return {outcome:'review'}
    }
    for(const intent of queue){
      const result=await attempt(intent)
      if(!result.skip)lastOutcome=result.outcome
      if(result.stop)break
    }
    return moved(lastOutcome||queue[0].state)
  }
  // A clean exact-prefix append can use the test service's stronger CAS.
  // We never infer a change from arbitrary local deltas or a missing record.
  function directPreview(run,trigger) {
    if(!api.appendMeal||!api.acceptAppend||!api.subscribe||!verified||
       verified.epoch!==run.epoch||pushState!=='live'||ticket)return null
    const receive=trigger==='wake'
    if(receive?!hint:trigger!=='committed')return null
    const origin=verified
    const meta=read()
    if(!meta.base||!meta.restoreEpoch||origin.restoreEpoch!==meta.restoreEpoch||
       meta.pending||meta.restored||meta.markerPresent||meta.markers?.length||Object.keys(meta.kept||{}).length||
       meta.revision!==origin.revision||meta.revision!==applied||core.hash(meta.base)!==origin.hash||
       meta.seen||announced>applied+(receive?1:0))return null
    const local=current()
    if(local.intents.length||local.data[intentBook.HELD]||local.data[intentBook.ALIGN]||local.data[intentBook.RECEIVED])return null
    const expectedGen=origin.generation+(receive?0:1)
    if(local.generation!==expectedGen)return null
    if(receive?local.hash!==origin.localHash:
       !beforeSave||beforeSave.epoch!==epoch||beforeSave.generation!==expectedGen||
       beforeSave.oldHash!==origin.localHash||beforeSave.newHash!==local.hash)return null
    let plan,remote=meta.base,appendIn,appendOut
    const h=hint
    try {
      if(receive){
        if(h.epoch!==epoch||h.generation!==local.generation||announced!==applied+1)return null
        appendIn=h.body
        remote=appendAdapter.append(core,meta.base,user.accountId,applied,origin.hash,appendIn)
      }
      const input={base:meta.base,local:local.data,remote,revision:applied+(receive?1:0),accountId:user.accountId}
      plan=preserveWeights(core.plan(input),input)
      if(!plan.ok||plan.needsApply!==receive||plan.needsPut===receive)return null
      if(receive){
        if(core.canonical(plan.remote)!==core.canonical(remote))return null
        intentBook.bindFavorites(local.data,plan.local,meta.base)
      }else{
        appendOut=appendAdapter.command(core,meta.base,user.accountId,applied,origin.hash,plan.remote)
      }
    }catch{return null}
    hint=null
    beforeSave=null
    const revision=applied+(receive?1:0)
    ticket={...local,id:randomUUID(),epoch,revision,originalRemote:remote,plan,
      markers:[],stage:'preview',appendIn,appendOut,proof:origin}
    return {id:ticket.id,summary:{local:counts(local.data),remote:counts(remote),merged:counts(plan.local),
      conflicts:0,blocked:false,revision,upload:!receive,apply:receive}}
  }
  function hotPreview(run){
    if(settingsOutbox||!api.putFromBase||!verified||verified.epoch!==run.epoch||announced>applied)return null
    const meta=read()
    if(!meta.base||meta.pending||meta.restored||meta.markerPresent||meta.markers?.length||Object.keys(meta.kept||{}).length||
       meta.revision!==verified.revision||meta.revision!==applied||core.hash(meta.base)!==verified.hash)return null
    const local=current()
    if(local.intents.length||local.data[intentBook.HELD]||local.data[intentBook.ALIGN]||local.data[intentBook.RECEIVED])return null
    const input={base:meta.base,local:local.data,remote:meta.base,revision:meta.revision,accountId:user.accountId}
    const plan=preserveWeights(core.plan(input),input)
    // Only an uncontested, outbound-only change. No locally applied conflict,
    // no inferred deletes, no first sync or restored/nonempty marker ledger.
    if(!plan.ok||!plan.needsPut||plan.needsApply)return null
    ticket={...local,id:randomUUID(),epoch:run.epoch,revision:meta.revision,originalRemote:meta.base,
      plan,markers:[],stage:'preview',hot:true}
    return {id:ticket.id,summary:{local:counts(local.data),remote:counts(meta.base),merged:counts(plan.local),
      conflicts:0,blocked:false,revision:meta.revision,upload:true,apply:false}}
  }
  const stopReasons=new Set(['snapshot_requires_review','deletion_not_supported','write_rejected'])
  function reviewResult(hold,revision) {
    return {summary:{blocked:true,conflicts:0,revision,notice:messages[hold?.reason]||messages.write_rejected},items:[]}
  }
  const alignmentReason={
    'too-many':'有多条记录无法安全核对，本次未对齐。',
    'no-scope':'缺少这份账本的已确认版本，本次未对齐。',
    'ambiguous-id':'记录标识不一致或重复，无法确认是同一条。',
    'pending-row':'这条记录另有待处理的删除或已确认删除，不能从旧结果恢复。',
    'same-name':'已有同名但不同标识的自建食物，不会合并或覆盖。',
    'invalid-row':'云端这条记录的必要字段缺失或格式不符，未补回本机。',
    'missing-extension':'云端缺少这条记录的旧扩展字段，未补回本机。',
    'receipt':'本机无法安全保存这次确认，未改动记录。',
    'invalid-ledger':'本机或云端账本格式未通过核对，未改动记录。'
  }
  function describeAlignmentItems(items,issues,inspection) {
    const offered=new Map(inspection.change?.rows.map(r=>[core.hash([r.table,r.id,r.reason]),r])||[])
    const refused=new Map(inspection.reasons.map(({issue,why})=>[issue,alignmentReason[why]]))
    return items.map((item,index)=>{
      const issue=issues[index]
      const offer=offered.get(core.hash([issue.table,issue.id,issue.reason]))
      if(!offer)return refused.has(issue)?{...item,remote:refused.get(issue)}:item
      if(offer.mode==='ack-food-absence')return {...item,local:'没有这条旧自建食物：'+offer.label,
        remote:'云端也没有；确认仅结束这条核对，不增删记录。'}
      if(offer.mode==='restore-food')return {...item,local:'没有这条自建食物',
        remote:offer.title}
      return item
    })
  }
  async function preview(run, after409=null, decision=null, manual=false, minimum=null, receipt=null) {
    hint=beforeSave=null
    verified = null // Once a full read is attempted, only its successful apply can requalify.
    ticket = null
    const local=current(), meta=read()
    const hold=meta.writeHold||writeHold
    if(hold&&!manual)return reviewResult(hold,meta.revision)
    const reply=await api.get(vault.get(),run.signal,meta.markers)
    match({...local,epoch:run.epoch})
    if(reply?.accountId!==user.accountId || !Number.isSafeInteger(reply.revision) ||
       reply.revision<Math.max(meta.revision??0,meta.pending?.from??0) || reply.data?.version!==3 ||
       (after409!==null && reply.revision<=after409) ||
       (minimum!==null && reply.revision<minimum)) fail('protocol')
    if(receipt&&(!reply.markers?.some(m=>m.entity==='meals'&&m.id===receipt)||
       reply.data.meals.some(row=>String(row?.id).toLowerCase()===receipt)))fail('protocol')
    const {markers,markerPresent,hash:h,signed}=observeRead(meta,reply)
    // A lost acknowledgement is not proof of failure. Only reuse the input
    // projection when the entire remote result matches the interrupted PUT.
    let base=meta.base||null
    if(meta.pending?.upload && reply.revision===meta.pending.from+1 &&
       h===meta.pending.remoteHash) base=meta.pending.input
    const today=settings.ledgerDate(now())
    const alreadyRejected=local.intents.filter(x=>{
      if(!x.awaitingHash)return false
      const key=x.table==='weights'?x.id:String(x.id).toLowerCase()
      const row=records.get(meta.pending?.input,x.table,key)
      return (meta.rejectedUploads||[]).includes(x.awaitingHash)&&!records.get(reply.data,x.table,key)||
        x.owner===meta.owner&&x.epoch===meta.restoreEpoch&&meta.pending?.remoteHash===x.awaitingHash&&
        records.isMarked(markers,x.table,row)
    })
    const restored=mealIntents.restore({...local,intents:local.intents.filter(x=>!alreadyRejected.includes(x))},meta,markers)
    restored.data=mealIntents.unknowns(restored.data,base,reply.data)
    const qualified=intentBook.qualify(core,meta,reply,h,restored.intents,base)
    if(!qualified)return {summary:{blocked:true,conflicts:1,revision:reply.revision,
      notice:'上一笔上传还没核实，本机删除仍待核对。不会覆盖其他设备的记录。'},items:[]}
    const inboundBase=intentBook.exerciseBase(core,meta,qualified.base,restored.data,reply.revision)
    const agreedBase=core.scopedAlignmentBase({base:records.effectiveBase(core,meta,restored.data,inboundBase,reply.revision),local:restored.data,remote:reply.data,
      owner:meta.owner,epoch:meta.restoreEpoch,revision:reply.revision,intents:restored.intents,markers})
    const deleted=partition(core,agreedBase,restored.data,markers,meta.kept,reply.data)
    // Explicit UUID deletes follow the same rule as Android. Rebind only
    // the consented row to this GET, never a replacement on the same date.
    if(stable&&reply.recordMutation&&api.mutateRecord&&qualified.intents.length){
      qualified.intents=qualified.intents.filter(op=>{
        if(!records.tables.includes(op.table))return true
        const key=op.table==='weights'?op.id:String(op.id).toLowerCase()
        const b=records.get(agreedBase,op.table,key)
        return !(records.canDelete(core,meta,op,b,reply.revision)&&records.isMarked(markers,op.table,b))
      }).map(op=>{
        if(!records.tables.includes(op.table))return op
        const table=op.table,key=table==='weights'?op.id:String(op.id).toLowerCase()
        const b=records.get(deleted.base,table,key),r=records.get(reply.data,table,key)
        if(!records.canDelete(core,meta,op,b,reply.revision)||!r||r.id!==b.id||records.same(core,b,r)||
           records.get(restored.data,table,key)!==null)return op
        deleted.base=records.replace(deleted.base,table,key,r)
        return {...op,hash:records.stamp(core,table,op.id,r),revision:reply.revision}
      })
    }
    const mealChoice=decision?.mealChoice?decision:null
    if(mealChoice&&(meta.restored||mealChoice.scope.owner!==meta.owner||mealChoice.scope.restoreEpoch!==meta.restoreEpoch||
        mealChoice.revision!==reply.revision||mealChoice.remoteHash!==signed||
        mealChoice.hash!==local.hash||mealChoice.generation!==local.generation))fail('stale')
    const {outbox,review,approved,updated,kept}=mealIntents.reconcile(core,deleted,qualified,meta,reply,mealChoice?.choices)
    if(manual&&review&&!decision&&!outbox.blocked.length){
      const scope={owner:meta.owner,restoreEpoch:meta.restoreEpoch},eligible=[review]
      let draft={}
      if(drafts)try{draft=drafts.restore(scope,eligible)}catch{}
      ticket={epoch:run.epoch,hash:local.hash,generation:local.generation,id:randomUUID(),
        revision:reply.revision,remoteHash:signed,stage:'choose',manual,scope,eligible,fullResolution:true,mealChoice:true}
      return {summary:{blocked:true,conflicts:1,revision:reply.revision,notice:'请核对这一条饮食记录，选择保留或删除。'},
        items:eligible,id:ticket.id,draft,fullResolution:true}
    }
    if(mealChoice)decision=null

    // Remove settings from the diary merge itself, rather than giving it a
    // fabricated baseline. Transport and revision metadata retain raw settings.
    const payloadData=settingsOutbox?settings.withoutSettings:d=>d
    const input={base:payloadData(deleted.base),local:payloadData(deleted.local),remote:payloadData(reply.data),today,revision:reply.revision,
      accountId:user.accountId,hidden:outbox.hidden,choiceMarkers:markers,snapshotDeletes:api.snapshotDeletes}
    let plan=core.plan(input)
    // A changed hidden record can coexist with separately actionable rows.
    if(outbox.blocked.length)plan={ok:false,conflicts:[...plan.conflicts,...outbox.blocked.map(({intent,reason})=>({
      table:intent?.table||'',id:intent?.id||'',reason,canChoose:false,
      label:records.labels[intent?.table]||'待核对记录',local:'本机待处理的删除或隐藏',remote:'云端记录与原核对版本不同'
    }))]}
    const deletions=deleted.items.map(i=>i.view)
    let stale=false,chosen=null
    if(decision) {
      if(decision.revision!==reply.revision || decision.remoteHash!==signed ||
          decision.hash!==local.hash || decision.generation!==local.generation) stale=true
      else {
        const selections=decision.choices
        const allowed=[...plan.conflicts.filter(c=>c.canChoose),...deletions]
        if(!allowed.length || !selections || typeof selections!=='object' ||
           Object.keys(selections).length!==allowed.length ||
           allowed.some(c=>!['local','remote'].includes(selections[c.key]))) fail('stale')
        chosen=selections
        const choices=Object.fromEntries(plan.conflicts.filter(c=>c.canChoose).map(c=>[c.key,selections[c.key]]))
        plan=core.plan({...input,choices})
      }
    }
    if(!mock)preserveWeights(plan,input)
    if(deletions.length&&!chosen){
      plan={ok:false,conflicts:[...plan.conflicts,...deletions]}
    }else if(markers.length)plan=deleted.finish(plan,chosen||{})
    // After capability negotiation, prefer record-scoped writes for established
    // UUID records, including clean days. A deterministically declined row is
    // not allowed to slip into a permissive legacy snapshot write on retry.
    let scopedAutomation=null
    if(stable&&!mock&&meta.base&&!meta.restored&&reply.recordMutation===true&&api.mutateRecord){
      scopedAutomation=records.collect(core,meta,local.data,local.intents,{...reply,markers},agreedBase)
      const rejected=scopedAutomation.outgoing.filter(x=>(meta.recordRejected||[]).includes(requestEvidence(x.body)))
      if(rejected.length)plan={ok:false,conflicts:[...plan.conflicts,...rejected.map(x=>({
        table:x.table,id:x.key,reason:'row-rejected',canChoose:false,label:records.labels[x.table]+' · 云端未接受',
        local:'改动保留在这台电脑。请核对这条记录的格式或当前值。',remote:'没有写入云端；其他记录仍可同步。'
      }))]}
    }
    if(plan.ok){
      if(settingsOutbox){
        plan.remote=settings.transferSettings(plan.remote,reply.data)
        const repaired=settings.localSettings(plan.local,local.data,reply.data,meta.settingsBase||base,settings.ledgerDate(now()))
        plan.local=repaired.data
        plan.settingsReview=repaired.review
        plan.needsPut=core.canonical(plan.remote)!==core.canonical(reply.data)
        plan.needsApply=core.canonical(plan.local)!==core.canonical(local.data)
      }
      intentBook.bindFavorites(local.data,plan.local,deleted.base)
      if(updated||qualified.intents.length!==local.intents.length||qualified.proofs.length || outbox.cleared.length || core.canonical(plan.local)!==core.canonical(local.data))plan.needsApply=true
    }
    const summary={
      ...deletionCounts(outbox.pending),
      local:counts(local.data),remote:counts(reply.data),merged:plan.ok?counts(plan.local):null,
      conflicts:plan.conflicts.length,blocked:!plan.ok,revision:reply.revision,
      upload:!!plan.needsPut,apply:!!plan.needsApply,first:!meta.base,
      recordMutation:reply.recordMutation===true,
      recordLane:!!(scopedAutomation?.outgoing.some(x=>!(meta.recordRejected||[]).includes(requestEvidence(x.body)))),
      notice:after409!==null || stale?messages.conflict:'', interrupted:!!meta.pending,restored:!!meta.restored
    }
    const items=plan.conflicts.map(c=>({key:c.key,label:c.label,canChoose:!!c.canChoose,local:c.local,remote:c.remote,
      ...(c.canChoose?{evidence:c.evidence,fields:c.fields}:{})}))
    if(stable&&mealChoice&&approved){
      // A reviewed single-row operation must never authorize a whole-snapshot
      // PUT, consume a prior PUT hold or silently select another pending row.
      const op=outbox.pending.find(x=>x.table==='meals'&&x.id===approved&&x.intentVersion===1)
      const original=local.intents.filter(x=>x.table==='meals'&&x.id===approved)
      if(!api.deleteMeal)fail('deletion_not_supported')
      if(!op||original.length!==1||original[0].awaitingHash||qualified.proofs.length||
         op.owner!==meta.owner||op.epoch!==meta.restoreEpoch||
         local.data.meals.some(x=>String(x?.id).toLowerCase()===approved.toLowerCase())||
         markers.some(m=>m.entity==='meals'&&m.id===approved.toLowerCase()))fail('stale')
      ticket={epoch:run.epoch,hash:local.hash,generation:local.generation,id:randomUUID(),
        revision:reply.revision,stage:'preview',selectedDelete:{scope:mealChoice.scope,
          eligible:mealChoice.eligible,remoteHash:signed,markers,op,original:core.hash(original[0])}}
      return {summary:{blocked:false,revision:reply.revision,upload:false,apply:true},id:ticket.id}
    }
    if(stable&&mealChoice&&kept){
      // Restore only the explicitly selected stable row. Leave the
      // unrelated unsafe plan, current baseline and every other edit alone.
      const {operation,row}=kept,id=operation.id.toLowerCase()
      const matching=reply.data.meals.filter(x=>typeof x?.id==='string'&&x.id.toLowerCase()===id)
      if(!local.intents.includes(operation)||matching.length!==1||matching[0]!==row||
         operation.owner!==meta.owner||operation.epoch!==meta.restoreEpoch||
         local.data.meals.some(x=>typeof x?.id==='string'&&x.id.toLowerCase()===id)||
         markers.some(m=>m.entity==='meals'&&m.id===id))fail('stale')
      const remaining={summary:{...summary,blocked:true,upload:false,apply:false,
        notice:items.length?'已在这台电脑恢复所选饮食。其余记录仍待核对，没有上传或覆盖云端。':
          '已在这台电脑恢复所选饮食。没有上传云端；可点「核对记录」检查其余变化。'},
        items:items.map(c=>({label:c.label,canChoose:false,local:c.canChoose?'需要再次核对':c.local,
          remote:c.canChoose?'点「核对记录」查看最新可选版本。':c.remote}))}
      ticket={epoch:run.epoch,hash:local.hash,generation:local.generation,id:randomUUID(),
        revision:reply.revision,stage:'preview',localRestore:{scope:mealChoice.scope,
          eligible:mealChoice.eligible,remoteHash:signed,markers,operation,row,remaining}}
      return {summary:{blocked:false,revision:reply.revision,upload:false,apply:true},id:ticket.id}
    }
    if(!plan.ok) {
      const scoped=Object.create(null)
      const removedViews=new Map(deleted.items.filter(x=>x.t==='exercises').map(x=>[x.view,x]))
      const shown=items.map((item,i)=>{
        const c=plan.conflicts[i]
        // The marker partition keeps the identity off the renderer-facing view.
        const removed=removedViews.get(c)
        const offer=stable&&!mock&&!meta.restored?selectableRecord(meta,local,{...reply,markers},agreedBase,
          removed?.t??c.table,removed?.row.id??c.id,c.reason,removed):null
        if(!offer)return item
        if(Object.values(scoped).some(x=>x.view.key===offer.view.key))return null
        scoped[offer.view.key]=offer
        return {...item,...offer.view}
      })
      const eligible=shown.filter(c=>c?.canChoose),fullResolution=!stable&&eligible.length===items.length
      let draft={},draftWarning=''
      const scope={owner:meta.owner,restoreEpoch:meta.restoreEpoch}
      const issueKeys=plan.conflicts.map(c=>({table:c.table||'',id:c.id||'',reason:c.reason||''}))
      const inspection=stable&&manual&&!decision&&!mealChoice&&!meta.restored&&!meta.pending&&Object.keys(scoped).length===0?
        core.inspectCloudAlignment({base:meta.base,local:local.data,remote:reply.data,owner:scope.owner,
          epoch:scope.restoreEpoch,revision:reply.revision,intents:local.intents,markers,issues:issueKeys,separateSettings:!!settingsOutbox}):null
      const alignment=inspection?.change
      const shownItems=(inspection?describeAlignmentItems(items,issueKeys,inspection):shown).filter(Boolean)
      const choicesVisible=stable?eligible.filter(x=>x.scoped):eligible
      if(choicesVisible.length||alignment){
        if(choicesVisible.length&&drafts&&scope.restoreEpoch)try{draft=drafts.restore(scope,choicesVisible)}
        catch{draftWarning='无法读取本机草稿。没有修改两端记录。'}
        ticket={epoch:run.epoch,hash:local.hash,generation:local.generation,id:randomUUID(),
          revision:reply.revision,remoteHash:signed,stage:'choose',manual,scope,eligible:choicesVisible,fullResolution,scoped,
          ...(alignment?{alignment:{scope,remoteHash:signed,markers,baseHash:core.hash(meta.base),seal:alignment.seal,issueKeys,items:shownItems}}:{})}
      }
      return {summary,items:shownItems.map(x=>stable&&x.canChoose&&!x.scoped?{...x,canChoose:false}:x),id:ticket?.id,draft,draftWarning,fullResolution,
        ...(alignment?{alignment:{...alignment.summary,unresolved:alignment.remaining.length}}:{})}
    }
    if(readRecordQueue(meta).length)return {summary:{...summary,blocked:true,upload:false,apply:false,conflicts:0,
      notice:'有单条记录的云端结果尚待核实；其他记录仍可独立同步。',recordLane:true},items:[]}
    if(decision&&stale){
      // An explicit click was for the previous reviewed conflict, not for
      // uploading a different now-uncontested snapshot automatically.
      return {summary:{...summary,blocked:true,notice:'情况已经变化，本次未合并。请重新核对。'},items:[]}
    }
    if(!plan.local || !plan.remote) fail('invalid')
    if(hold&&plan.needsPut&&core.hash(plan.remote)===hold.attempt)return reviewResult(hold,reply.revision)
    ticket={epoch:run.epoch,hash:local.hash,generation:local.generation,id:randomUUID(),
      revision:reply.revision,originalRemote:reply.data,markers,markerPresent,plan,stage:'preview',manual,outbox,deleteProofs:qualified.proofs,
      ...(!manual&&!decision&&!meta.pending&&!meta.restored&&summary.recordLane&&!summary.apply&&
        !scopedAutomation.incoming.length?{outgoingRead:{reply,at:now(),owner:meta.owner,restoreEpoch:meta.restoreEpoch}}:{}),
      recordFollowup:!!(qualified.proofs.length&&reply.recordMutation&&api.mutateRecord&&outbox.pending.some(x=>x.recordConsent)),
      recoveryLocal:restored.data,approved,mealChoice:!!mealChoice,
      ...(decision&&!stale?{resolvedDraft:{scope:decision.scope,eligible:decision.eligible}}:{})}
    return {summary,id:ticket.id}
  }
  function use(id,stage,matchNow=true) {
    const t=ticket
    ticket=null
    if(!t || t.stage!==stage || t.id!==id) fail('stale')
    if(matchNow)match(t)
    return t
  }
  async function confirm(id,run,inline=false) {
    verified = null // consume prior proof whether this transaction succeeds or fails
    // One local snapshot at this synchronous boundary, checked exactly once.
    // Re-check after each await and before any apply, as in ordinary sync.
    const t=use(id,'preview',false), meta=read(), local=match(t)
    if(t.localRestore||t.selectedDelete){
      checkRestoreScope(t,meta)
      ticket={...t,stage:'apply',id:randomUUID()}
      return {applyId:ticket.id}
    }
    if(readRecordQueue(meta).length)return preview(run,null,null,!!t.manual)
    const hold=meta.writeHold||writeHold
    if(hold&&(!t.manual||(t.plan.needsPut&&hold.attempt===core.hash(t.plan.remote))))
      return reviewResult(hold,meta.revision)
    const fallback=()=>inline?{fallback:true}:preview(run,null,null,!!t.manual)
    if(t.proof){
      if(t.proof.epoch!==epoch||t.proof.restoreEpoch!==meta.restoreEpoch||t.proof.revision!==meta.revision||
         t.proof.hash!==core.hash(meta.base)||meta.pending||meta.restored||meta.seen||meta.markerPresent||
         meta.markers?.length||Object.keys(meta.kept||{}).length||pushState!=='live'||
         announced>t.revision||local.intents.length)return fallback()
      if(t.appendIn)try{api.acceptAppend(vault.get(),t.appendIn)}catch{return fallback()}
    }
    if(t.hot&&announced>t.revision)return preview(run,null,null,!!t.manual)
    // Send one intent from this exact owner/epoch-bound preview. Never infer
    // removal from a missing row and never reuse an old merge after a delete.
    const remove=!t.recordFollowup&&!t.legacyDelete&&api.deleteMeal&&stable&&!hold&&!meta.restored&&!t.resolvedDraft&&
      t.outbox?.pending.find(op=>op.table==='meals'&&op.intentVersion===1&&
        (t.mealChoice?t.approved===op.id:!op.review))
    if(remove){
      if(remove.owner!==user.key||remove.epoch!==meta.restoreEpoch)fail('stale')
      // Persist proof of an interrupted add's exact ACK before advancing the
      // server again. Otherwise a subsequent restart couldn't qualify this op.
      if(t.deleteProofs?.length){
        if(!meta.pending)fail('stale')
        disk(()=>store.write({...meta,pending:{...meta.pending,deleteProofs:t.deleteProofs}}))
      }
      let result
      try{
        result=await api.deleteMeal(vault.get(),remove,t.revision,run.signal,()=>match(t))
      }catch(err){
        match(t)
        if((err?.kind==='stale_write'&&err.status===409||err?.kind==='observed_advance')&&
           Number.isSafeInteger(err.revision)&&err.revision>t.revision)
          return preview(run,t.revision,null,!!t.manual,err.revision)
        if(err?.status===409&&['snapshot_requires_review','write_rejected','deletion_not_supported'].includes(err.kind)){
          // Quarantine only this exact intent, across restarts and further edits.
          const current=read()
          disk(()=>store.write({...current,rejectedMeals:[...new Set([...(current.rejectedMeals||[]),core.hash(remove)])]}))
          return preview(run,null,null,!!t.manual)
        }
        // A legacy service must not block unrelated ordinary additions.
        if(err?.kind!=='deletion_not_supported'||![404,405].includes(err.status))throw err
        const refreshed=await preview(run,null,null,!!t.manual)
        if(ticket?.stage==='preview'&&ticket.id===refreshed.id)ticket.legacyDelete=true
        return refreshed
      }
      match(t)
      if(!result?.ok||!Number.isSafeInteger(result.revision)||result.revision<=t.revision)fail('protocol')
      const verified=await preview(run,null,null,!!t.manual,result.revision,remove.id.toLowerCase())
      return {...verified,mealReceipt:true}
    }
    const expected=t.plan.needsPut?t.plan.remote:t.originalRemote
    const pending={
      from:t.revision,touched:records.tables.flatMap(table=>{
        const rows=new Set([...(t.originalRemote[table]||[]),...(expected[table]||[])].map(r=>records.idOf(table,r)))
        return [...rows].filter(key=>key!==null&&!records.same(core,records.get(t.originalRemote,table,key),
          records.get(expected,table,key))).map(k=>records.slot(table,k))
      }),localHash:t.hash,originalHash:core.hash(t.originalRemote),
      remoteHash:core.hash(expected),deleteProofs:t.deleteProofs||[],upload:t.plan.needsPut,input:intentBook.recoveryInput(core,t.recoveryLocal||local.data,t.originalRemote,t.outbox?.hidden)
    }
    // Before PUT persist consented ownership and the recovery intent. The full
    // original (including local-only photos) stays in a separate local bundle.
    if(!meta.base || t.plan.needsApply || t.plan.needsPut) disk(()=>book.backup(local.data))
    disk(()=>store.write({...meta,owner:user.key,pending}))
    let revision=t.revision
    if(t.plan.needsPut) {
      let reply
      const payload={base_revision:t.revision,data:t.plan.remote}
      try { reply=t.appendOut?await api.appendMeal(vault.get(),t.appendOut,run.signal):t.hot?await api.putFromBase(vault.get(),payload,t.originalRemote,run.signal):
        await api.put(vault.get(),payload,run.signal) }
      catch(err) {
        check(run.epoch)
        // Only the exact R1 stale code, or a newer authoritative /me before
        // any network PUT, may trigger a merge against a newer snapshot.
        const advanced=(err?.status===409&&err.kind==='stale_write')||
          (err?.status===undefined&&err?.kind==='observed_advance')
        if(advanced||err?.status===409){
          const state=read()
          if(state.pending?.localHash!==pending.localHash||state.pending?.remoteHash!==pending.remoteHash)fail('stale')
          const {pending:unused,...rest}=state
          disk(()=>store.write({...rest,rejectedUploads:[...new Set([...(rest.rejectedUploads||[]),pending.remoteHash])].slice(-80)}))
        }
        if(advanced&&Number.isSafeInteger(err.revision)&&err.revision>t.revision){
          try{return await preview(run,t.revision,null,!!t.manual,err.revision)}
          catch(next){
            if(!(next instanceof SyncError && next.code==='protocol'))throw next
            err={status:409,kind:'write_rejected'}
          }
        }
        if(err?.status===409){
          const reason=stopReasons.has(err.kind)?err.kind:'write_rejected'
          writeHold={reason,attempt:core.hash(t.plan.remote)}
          disk(()=>store.write({...read(),writeHold}))
          return reviewResult(writeHold,t.revision)
        }
        if(t.appendOut)return preview(run,null,null,!!t.manual)
        throw err
      }
      match(t)
      if(reply?.ok!==true || reply.revision!==revision+1 || !Number.isSafeInteger(reply.revision)) fail('protocol')
      revision=reply.revision
    } else if(t.plan.needsApply&&!t.appendIn) {
      // A pull-only resolution has no PUT precondition: verify the exact remote
      // again before allowing it to replace anything on this device.
      const latest=await api.get(vault.get(),run.signal,t.markers)
      match(t)
      if(latest?.accountId!==user.accountId || !Number.isSafeInteger(latest.revision) ||
         latest.revision<revision) fail('protocol')
      if(latest.revision!==revision) return preview(run,revision,null,!!t.manual)
      if(meta.seen?.wireHash&&latest.wireHash&&meta.seen.wireHash!==latest.wireHash||
         core.hash(latest.data)!==pending.remoteHash||core.hash(union(latest.markers||[]))!==core.hash(t.markers)) fail('protocol')
    }
    ticket={...t,stage:'apply',id:randomUUID(),expected,revision}
    return {applyId:ticket.id}
  }
  function checkRestoreScope(t,meta){
    const {scope,remoteHash}=t.localRestore||t.selectedDelete||t.alignment
    if(!scope.restoreEpoch||user?.key!==scope.owner||meta.owner!==scope.owner||
       meta.restoreEpoch!==scope.restoreEpoch||meta.restored||
       Math.max(meta.revision??0,meta.seen?.revision??0,announced)>t.revision||
       meta.seen?.revision===t.revision&&meta.seen.signed&&meta.seen.signed!==remoteHash)fail('stale')
  }
  function recordBase(meta,data,reply){
    return records.effectiveBase(core,meta,data,intentBook.exerciseBase(core,meta,meta.base,data,reply.revision),reply.revision)
  }
  async function anchoredRecords(run,guard,minimum=0){
    const meta=read()
    const reply=await api.get(vault.get(),run.signal,meta.markers)
    guard()
    if(reply?.accountId!==user.accountId||reply.data?.version!==3||
       !Number.isSafeInteger(reply.revision)||reply.revision<Math.max(meta.revision??0,meta.seen?.revision??0,minimum))fail('stale')
    const {markers,signed,hash}=observeRead(meta,reply)
    return {...reply,markers,signed,hash}
  }
  // Explicitly-rejected scoped requests are not unknown PUTs. Unknown ones
  // survive restart, in their own slots, and replay exactly the same op/body.
  function readRecordQueue(meta){
    const rows=meta.recordPending||[]
    // >100 must stay readable: a legacy build could append slot 101, and
    // rejecting the whole queue here wedged it permanently (even clearSlot
    // goes through this check). Growth is capped in durableSlot instead.
    if(!Array.isArray(rows)||rows.length>10000||rows.some(x=>
      !x||x.owner!==meta.owner||x.epoch!==meta.restoreEpoch||!x.body||
      !records.tables.includes(x.body.entity)||!records.uuid(x.body.id)||!records.uuid(x.body.op_id)||
      typeof x.key!=='string'||typeof x.evidence!=='string'))fail('storage')
    return rows
  }
  function durableSlot(meta,slot){
    const queue=readRecordQueue(meta)
    // Refuse before any network send once full; the lane drains 4 per pass
    // and the caller can re-review. Appending past the cap used to wedge
    // the queue forever at 101.
    if(queue.length>=100)fail('busy')
    disk(()=>store.write({...meta,recordPending:[...queue,slot]}))
    recordPendingCount=queue.length+1
  }
  function clearSlot(opId,rejectedEvidence=null){
    const meta=read()
    const rejected=(meta.recordRejected||[]).filter(x=>x!==rejectedEvidence)
    if(rejectedEvidence)rejected.push(rejectedEvidence)
    const queue=readRecordQueue(meta).filter(x=>x.body.op_id!==opId)
    disk(()=>store.write({...meta,recordPending:queue,
      recordRejected:rejected.slice(-200)}))
    recordPendingCount=queue.length
  }
  function requeueSlot(opId){
    const meta=read(),queue=readRecordQueue(meta),at=queue.findIndex(x=>x.body.op_id===opId)
    if(at<0)fail('storage')
    const [x]=queue.splice(at,1)
    disk(()=>store.write({...meta,recordPending:[...queue,x]}))
    recordPendingCount=queue.length
  }
  const definiteRecordReject=e=>e?.status===409||e?.kind==='record_validation'||
    e?.status===400&&['bad_request','invalid_body_size'].includes(e.kind)||
    e?.status===507&&e?.kind==='record_receipt_capacity'
  function requestEvidence(body){
    const {op_id,base_revision,...target}=body
    return core.hash(target)
  }
  function validateRecordReply(ack,request){
    return ack?.ok===true&&['op_id','entity','id'].every(k=>ack[k]===request[k])&&
      Number.isSafeInteger(ack.revision)&&ack.revision>=request.base_revision&&
      typeof ack.changed==='boolean'&&(!ack.changed||ack.revision>request.base_revision)
  }
  async function receiveRecords(run){
    if(!stable||mock)fail('invalid')
    const start=current(),before=read(),actor=user
    if(!before.base||!before.owner||!before.restoreEpoch||before.restored)return {receivedRecords:0}
    const guard=()=>{
      const local=match({...start,epoch:run.epoch}),meta=read()
      if(user!==actor||actor.expiresAt<=now()||meta.restored||
         meta.owner!==before.owner||meta.restoreEpoch!==before.restoreEpoch||
         meta.revision!==before.revision)fail('stale')
      return local
    }
    // One uninterrupted automatic preview -> send. Never reuse for a manual
    // choice, after a local edit / SSE advance, or for the post-write proof.
    const t=ticket,prior=t?.outgoingRead
    if(prior)ticket=null
    const age=prior?now()-prior.at:Infinity
    const reuse=prior&&age>=0&&age<=250&&t.epoch===run.epoch&&start.generation===t.generation&&
      start.hash===t.hash&&prior.owner===before.owner&&prior.restoreEpoch===before.restoreEpoch&&
      !before.pending&&t.revision>=announced&&before.seen?.revision===t.revision&&
      api.canContinueRead?.(vault.get(),prior.reply)
    let reply=reuse?{...prior.reply,markers:t.markers}:await anchoredRecords(run,guard),meta=read()
    let local=guard()
    const base=recordBase(meta,local.data,reply)
    // A newer authenticated deletion supersedes an uncertain upsert too.
    // Retire the old operation before it can hide this slot or be replayed.
    const pendingRows=readRecordQueue(meta)
    const queue=pendingRows.filter(({body,key})=>{
      const row=records.get(reply.data,body.entity,key)
      // An undo supersedes an uncertain delete. If the authenticated row
      // still exists, replaying the delete would destroy it unnecessarily.
      if(body.op==='delete'&&row?.id?.toLowerCase()===body.id&&
         records.get(local.data,body.entity,key)?.id?.toLowerCase()===body.id&&
         local.intents.some(i=>i.restoreAs&&i.table===body.entity&&i.owner===meta.owner&&
           i.epoch===meta.restoreEpoch&&(i.originalId||i.id).toLowerCase()===body.id))return false
      if(row===false||row&&row.id?.toLowerCase()===body.id.toLowerCase())return true
      return !records.isMarked(reply.markers,body.entity,body)&&
        !(body.op==='delete'&&row===null&&reply.revision>body.base_revision)
    })
    if(queue.length!==pendingRows.length){
      disk(()=>store.write({...meta,recordPending:queue}))
      recordPendingCount=queue.length
    }
    const restored=mealIntents.restore(local,meta,reply.markers,reply.data,base)
    if(restored.data!==local.data||restored.intents.length!==local.intents.length){
      disk(()=>book.backup(local.data))
      guard()
      disk(()=>book.apply(restored.data,restored.intents))
      ticket=verified=hint=beforeSave=null
      return {localChanged:true,moreRecords:true,nextPage:true,receivedRecords:0,sentRecords:0}
    }
    const omit=new Set(queue.map(x=>records.slot(x.body.entity,x.key)))
    // A full PUT whose outcome is not yet known cannot authorize re-sending
    // its touched rows. Only those keys are fenced, not the rest of the ledger.
    let unknownScope=false
    if(meta.pending?.upload){
      if(Array.isArray(meta.pending.touched))meta.pending.touched.forEach(x=>omit.add(x))
      else {
        unknownScope=true
        for(const t of records.tables)for(const row of meta.pending.input?.[t]||[])
          omit.add(records.slot(t,records.idOf(t,row)))
      }
    }
    const work=records.collect(core,meta,local.data,local.intents,reply,base,omit)
    const scanRevision=reply.revision
    const inChanges=work.incoming.slice(0,100),changes=[...inChanges],settled=[],retire=[]
    let received=inChanges.filter(x=>Object.hasOwn(x,'row')).length,sent=0
    const mutable=reply.recordMutation===true&&typeof api.mutateRecord==='function'
    const eligible=mutable&&!unknownScope?work.outgoing.filter(x=>!(meta.recordRejected||[]).includes(requestEvidence(x.body))):[]
    const fresh=eligible.slice(0,Math.max(0,Math.min(8,100-queue.length)))
    const attempts=mutable?[...queue.slice(0,4).map(x=>({...x,replay:true})),...fresh.map(x=>{
      const body=records.makeBody(x.body)
      return {body,key:x.key,owner:meta.owner,epoch:meta.restoreEpoch,evidence:requestEvidence(body),
        ...(x.clear?{clear:core.hash(x.clear)}:{})}
    })]:[]
    let uncertain=false,lastAttemptRevision=reply.revision
    for(const x of attempts){
      guard()
      if(!x.replay)durableSlot(read(),x)
      let ack
      try{
        ack=await api.mutateRecord(vault.get(),x.body,run.signal,guard,!!x.replay)
        guard()
        if(!validateRecordReply(ack,x.body))fail('protocol')
      }catch(e){
        guard()
        if(definiteRecordReject(e)){clearSlot(x.body.op_id,x.evidence);continue}
        if([401,403].includes(e.status)||e.kind==='identity'||e.code==='stale')throw e
        requeueSlot(x.body.op_id)
        uncertain=true
        continue // The durable operation may have committed. Never mint a replacement.
      }
      settled.push({x,ack})
      lastAttemptRevision=Math.max(lastAttemptRevision,ack.revision)
    }
    if(settled.length){
      reply=await anchoredRecords(run,guard,lastAttemptRevision)
      for(const {x,ack} of settled){
        const t=x.body.entity,row=records.get(reply.data,t,x.key)
        if(x.body.op==='delete'){
          if(row===false||row&&String(row.id).toLowerCase()===x.body.id||
             !records.isMarked(reply.markers,t,x.body)&&!(row===null&&reply.revision>x.body.base_revision)){
            uncertain=true;continue
          }
          // An undo after a process interruption must not be discarded.
          const liveRow=records.get(local.data,t,x.key)
          const original=local.intents.find(i=>x.clear&&core.hash(i)===x.clear)
          changes.push({table:t,key:x.key,baseline:null,revision:ack.revision,...(original?{clear:original}:{}),
            ...(!liveRow?{row:null}:{})})
        }else{
          // This receipt binds exactly the submitted raw row, not a newer edit
          // that may already be visible in the subsequent authenticated GET.
          changes.push({table:t,key:x.key,baseline:x.body.row,revision:ack.revision})
        }
        sent++;retire.push(x.body.op_id)
      }
    }
    // Do not promote the full remote baseline or mark a revision as applied.
    // Save row anchors together with visible changes before acknowledging work.
    let followupDelete=false
    const settingsRead=settingsOutbox&&settings.localSettings(local.data,local.data,reply.data,
      meta.settingsBase||meta.base,settings.ledgerDate(now()))
    const settingsChanged=settingsRead&&!records.same(core,settingsRead.data,local.data)
    if(changes.length||settingsChanged){
      local=guard();meta=read()
      const clear=new Set(changes.filter(x=>x.clear).map(x=>core.hash(x.clear)))
      const intents=local.intents.filter(op=>!clear.has(core.hash(op))).map(op=>{
        if(!records.tables.includes(op.table)||op.owner!==meta.owner||op.epoch!==meta.restoreEpoch)return op
        const key=op.table==='weights'?op.id:String(op.id).toLowerCase()
        if(records.get(local.data,op.table,key)!==null)return op
        const receipt=settled.find(({x,ack})=>retire.includes(x.body.op_id)&&x.body.entity===op.table&&
          x.key===key&&x.body.op==='upsert'&&ack.changed&&
          (op.awaitingRecord?x.body.op_id===op.awaitingRecord&&x.body.expected===null&&
             records.stamp(core,op.table,op.id,x.body.row)===op.hash:
           op.recordConsent&&x.body.expected&&records.stamp(core,op.table,op.id,x.body.expected)===op.hash))
        if(!receipt)return op
        const {awaitingRecord,...bound}=op
        followupDelete=true
        return {...bound,revision:receipt.ack.revision,recordConsent:true,
          hash:records.stamp(core,op.table,op.id,receipt.x.body.row),
          ...(op.table==='meals'?{intentVersion:1}:{})}
      })
      const next=records.batch(core,meta,settingsRead?.data||local.data,changes)
      if(followupDelete||!records.same(core,next,local.data)||intents.length!==local.intents.length){
        disk(()=>book.backup(local.data))
        guard()
        disk(()=>book.apply(next,intents))
      }
      if(settingsChanged)disk(()=>store.write({...read(),settingsBase:settings.transferSettings({},reply.data),
        settingsReview:settingsRead.review}))
      for(const opId of retire)clearSlot(opId)
    }
    const remaining=readRecordQueue(read())
    const outboundPage=followupDelete||fresh.length<eligible.length&&readRecordQueue(read()).length<100
    const more=inChanges.length<work.incoming.length||outboundPage||
      (remaining.length>0&&mutable)||uncertain||reply.revision>scanRevision
    ticket=verified=hint=beforeSave=null
    return {receivedRecords:received,receivedExercises:inChanges.filter(x=>x.table==='exercises'&&Object.hasOwn(x,'row')).length,
      sentRecords:sent,localChanged:changes.length>0||!!settingsChanged,moreRecords:!!more,
      nextPage:inChanges.length<work.incoming.length||outboundPage||reply.revision>scanRevision,
      ...(more?{}:{checkedRevision:reply.revision})}
  }
  function selectableRecord(meta,local,reply,base,table,rawKey,reason,knownRemoval){
    if(!records.tables.includes(table)||rawKey==null||rawKey==='')return null
    const key=table==='weights'?String(rawKey):String(rawKey).toLowerCase()
    const b=records.get(base,table,key),l=records.get(local.data,table,key),r=records.get(reply.data,table,key)
    if([b,l,r].includes(false))return null
    const intent=local.intents.filter(i=>i.table===table&&
      (table==='weights'?i.id:String(i.id).toLowerCase())===key)
    if(intent.length>1||intent.some(i=>i.awaitingHash||i.restoreAs||i.owner!==meta.owner||i.epoch!==meta.restoreEpoch))return null
    if(readRecordQueue(meta).some(i=>i.body.entity===table&&i.key===key))return null
    if(meta.pending?.upload&&(!Array.isArray(meta.pending.touched)||meta.pending.touched.includes(records.slot(table,key))))return null
    const title=x=>x?[x.date,x.name||x.n,x.kg!=null?x.kg+' kg':x.kcal!=null?x.kcal+' kcal':x.k!=null?x.k+' kcal':''].filter(Boolean).join(' · ').slice(0,130):'这台电脑已隐藏'
    if(!r&&table==='exercises'&&l&&!intent.length&&records.isMarked(reply.markers,table,l)){
      const removed=knownRemoval??partition(core,base,local.data,reply.markers,meta.kept,reply.data).items
        .find(x=>x.t===table&&records.idOf(table,x.row)===key)
      if(!removed)return null
      const allowed=['remote','local']
      return {table,key,b,l,r,intent,allowed,removed,evidence:removed.view.evidence,
        view:{...removed.view,scoped:true,allowed}}
    }
    // Validate the projected wire row, not the raw local row: a local-only
    // photo must not make this choice unpresentable (dead conflict).
    if(!r&&b&&l&&!intent.length&&(records.uuid(l.id)||table==='weights'&&l.id==null)&&
       records.validRow(core,table,records.projected(core,table,l))&&
       !records.isMarked(reply.markers,table,l)){
      // Explicit per-row choice: follow the cloud (remove locally, backed
      // up) or re-upload this exact local row. Never inferred from absence.
      const nameTaken=table==='customFoods'&&reply.data.customFoods.some(x=>records.idOf(table,x)!==key&&x.n?.trim()===l.n?.trim())
      const wire=!nameTaken&&records.uuid(l.id)&&reply.recordMutation&&api.mutateRecord?records.wireRow(core,table,l,null):null
      const allowed=wire?['remote','local']:['remote']
      const evidence=core.hash(['record-review-v1',meta.owner,meta.restoreEpoch,table,key,b,l,r,intent])
      return {table,key,b,l,r,intent,allowed,wire,missingRemote:true,evidence,
        view:{key:core.hash(['record-review-key',evidence]),evidence,canChoose:true,scoped:true,allowed,
          label:records.labels[table]+' · '+title(l),
          local:wire?'只将这条记录重新上传到云端：'+title(l):'无法安全地单独上传本机版本，可暂不处理',
          remote:'跟云端保持一致：云端未返回这条记录，也没有删除标记。确认后仅从本机移除（先备份）',reason}}
    }
    if(!r||!records.validRow(core,table,r)||records.isMarked(reply.markers,table,r))return null
    // Never collapse day/name collisions from different records. Existing
    // profile/goal/favorite errors are left visible and are not swept away.
    if([b,l].some(x=>x&&x.id!=null&&r.id!=null&&String(x.id).toLowerCase()!==String(r.id).toLowerCase()))return null
    if(table==='customFoods'&&local.data.customFoods.some(x=>records.idOf(table,x)!==key&&x.n?.trim()===r.n?.trim()))return null
    const pr=records.projected(core,table,r), prior=b&&records.projected(core,table,b)
    const missingGrams=table==='customFoods'&&b?.g!=null&&!Object.hasOwn(r,'g')
    // A cloud row that dropped an optional field (grams -> servings) or
    // an unknown extension is still offerable as the remote choice;
    // following it preserves local extensions via fullLocal. Only a row
    // stripped of essential content is not presentable.
    const essential={meals:['date','name'],exercises:['date','name'],weights:['date','kg'],customFoods:['n']}[table]
    if(!pr||prior&&essential.some(k=>Object.hasOwn(prior,k)&&
      (!Object.hasOwn(pr,k)||typeof prior[k]==='string'&&prior[k].trim()&&
       !(typeof pr[k]==='string'&&pr[k].trim()))))return null
    const absentFood=table==='customFoods'&&b&&!l
    const wire=l&&reply.recordMutation&&api.mutateRecord&&records.uuid(r.id)?records.wireRow(core,table,l,r):null
    const restoreExercise=table==='exercises'&&b&&!l&&intent.length===1&&records.uuid(r.id)
    // Missing locally (old data / no delete intent): following the cloud
    // restores the row; choosing local explicitly deletes the cloud row
    // through the record lane. Custom foods keep hide-only local semantics.
    const absent=!!(b&&!l)
    const canDeleteCloud=absent&&table!=='customFoods'&&!intent.length&&
      reply.recordMutation&&api.mutateRecord&&records.uuid(r.id)
    if(!absent&&!l)return null
    const allowed=absentFood||wire||canDeleteCloud?['remote','local']:['remote']
    const evidence=core.hash(['record-review-v1',meta.owner,meta.restoreEpoch,table,key,b,l,r,intent])
    return {table,key,b,l,r,intent,allowed,wire,absent,canDeleteCloud,evidence,view:{key:core.hash(['record-review-key',evidence]),
      evidence,canChoose:true,scoped:true,allowed,label:records.labels[table]+' · '+title(r),
      local:restoreExercise?'这台电脑已删除，云端有修改。可暂不处理。':absentFood?'仅在这台电脑隐藏，不会删除云端记录':canDeleteCloud?'删除云端这条记录：'+title(r):wire?'只将这条记录更新为本机版本：'+title(l):'当前服务不能单独上传本机版本，可暂不处理',
      remote:'跟云端保持一致：'+title(r)+(missingGrams?'。云端未填写克数，确认后本机也将不保留原克数。':''),reason}}
  }
  async function applyScoped(id,choices,run){
    const t=use(id,'choose'),keys=Object.keys(choices||{})
    if(!choices||Array.isArray(choices)||keys.length!==1||!t.scoped?.[keys[0]])fail('stale')
    const offer=t.scoped[keys[0]],side=choices[keys[0]]
    if(!offer.allowed.includes(side))fail('stale')
    const guard=()=>{
      const local=match(t),meta=read()
      if(meta.owner!==t.scope.owner||meta.restoreEpoch!==t.scope.restoreEpoch||meta.restored)fail('stale')
      return local
    }
    const reply=await anchoredRecords(run,guard,t.revision),local=guard(),meta=read()
    const base=recordBase(meta,local.data,reply)
    const exact=selectableRecord(meta,local,reply,base,offer.table,offer.key,offer.view.reason)
    if(!exact||exact.evidence!==offer.evidence||!exact.allowed.includes(side))fail('stale')
    const {table,key,r,l,intent}=exact
    let next,remaining=local.intents.filter(i=>!intent.includes(i)),notice,retire=null
    disk(()=>book.backup(local.data))
    guard()
    if(exact.removed){
      if(side==='local'){
        const {id,hash}=exact.removed
        disk(()=>store.write({...meta,kept:{...meta.kept,[id]:hash}}))
        notice='运动仅在本机保留，不会重新上传。'
      }else{
        next=records.batch(core,meta,local.data,[{table,key,row:null,baseline:null,revision:reply.revision}])
        notice='已接受云端删除，本机运动已备份。'
      }
    }else if(side==='remote'&&exact.missingRemote){
      next=records.batch(core,meta,local.data,[{table,key,row:null,baseline:null,revision:reply.revision}])
      notice='已让所选记录跟云端保持一致，本机记录已移除（先备份），未上传。'
    }else if(side==='remote'){
      next=records.batch(core,meta,local.data,[{table,key,row:records.fullLocal(core,table,l,r),baseline:r,revision:reply.revision}])
      notice='已让所选记录跟云端保持一致，只改动这台电脑，未上传。'
    }else if(!l&&table==='customFoods'){
      const op=core.captureDeletion({base:reply.data,local:reply.data,revision:reply.revision,
        owner:meta.owner,epoch:meta.restoreEpoch,table,id:r.id})
      if(!op)fail('stale')
      remaining.push({...op,localOnly:true})
      next=records.batch(core,meta,local.data,[{table,key,baseline:r,revision:reply.revision}])
      notice='已确认只在这台电脑隐藏该自建食物，云端未删除。'
    }else{
      const body=records.makeBody(exact.canDeleteCloud?
        {base_revision:reply.revision,entity:table,id:r.id.toLowerCase(),op:'delete',expected:r}:
        exact.missingRemote?
        {base_revision:reply.revision,entity:table,id:l.id.toLowerCase(),op:'upsert',expected:null,row:exact.wire}:
        {base_revision:reply.revision,entity:table,id:r.id.toLowerCase(),op:'upsert',expected:r,row:exact.wire})
      durableSlot(meta,{body,key,owner:meta.owner,epoch:meta.restoreEpoch,evidence:requestEvidence(body)})
      let ack
      try{ack=await api.mutateRecord(vault.get(),body,run.signal,guard,false)}
      catch(e){if(definiteRecordReject(e)){
        clearSlot(body.op_id,requestEvidence(body))
        fail(e.status===409?'stale':'record_validation')
      }throw e}
      guard()
      if(!validateRecordReply(ack,body))fail('protocol')
      next=records.batch(core,meta,local.data,[{table,key,baseline:body.op==='delete'?null:body.row,revision:ack.revision}])
      retire=body.op_id
      notice=body.op==='delete'?'云端已确认删除所选记录；其他记录没有一并提交。':
        '云端已确认所选记录的本机版本；其他记录没有一并提交。'
    }
    if(next)disk(()=>book.apply(next,remaining))
    if(retire)clearSlot(retire)
    if(drafts)try{drafts.acknowledge(t.scope,[offer.view])}catch{warning=messages.secure}
    return {applied:true,scopedRecord:true,revision:reply.revision,...deletionCounts(remaining),
      remaining:{summary:{blocked:true,conflicts:0,revision:reply.revision,notice:notice+' 未处理的冲突可继续核对。'},items:[]}}
  }
  async function applyCloudAlignment(id,run){
    const t=use(id,'choose'),a=t.alignment
    if(!stable||!a)fail('stale')
    const guard=()=>{
      const local=match(t),meta=read()
      checkRestoreScope(t,meta)
      if(!meta.base||meta.pending||user.expiresAt<=now()||core.hash(meta.base)!==a.baseHash)fail('stale')
      return {local,meta}
    }
    guard()
    const latest=await api.get(vault.get(),run.signal,a.markers)
    const {local,meta}=guard()
    if(latest?.accountId!==user.accountId||latest.revision!==t.revision||
       core.hash([core.hash(latest.data),union(latest.markers||[])])!==a.remoteHash)fail('stale')
    const change=core.scopedCloudAlignment({base:meta.base,local:local.data,remote:latest.data,
      owner:a.scope.owner,epoch:a.scope.restoreEpoch,revision:t.revision,intents:local.intents,markers:a.markers,issues:a.issueKeys,separateSettings:!!settingsOutbox})
    if(!change||change.seal!==a.seal)fail('stale')
    const resolved=new Set(change.rows.map(x=>core.hash([x.table,x.id,x.reason])))
    const items=a.items.filter((_,i)=>{
      const x=a.issueKeys[i]
      return !x||!resolved.has(core.hash([x.table,x.id,x.reason]))
    }).map(c=>({label:c.label,canChoose:false,local:c.canChoose?'需要再次核对':c.local,
      remote:c.canChoose?'点「核对记录」查看最新可选版本。':c.remote}))
    disk(()=>book.backup(local.data))
    guard()
    disk(()=>book.apply(change.data,local.intents))
    const notice=change.summary.ackFoodAbsences===change.rows.length?
      '已确认这 '+change.rows.length+' 条旧记录两端都没有，未增删记录，也未上传。':
      '已按云端对齐 '+change.rows.length+' 条记录，仅改动这台电脑，未上传。'
    return {applied:true,cloudAligned:true,...deletionCounts(local.intents),revision:t.revision,
      remaining:{items,summary:{blocked:true,scopedAligned:items.length===0,revision:t.revision,conflicts:items.length,
        notice:notice+(items.length?'其余冲突仍待核对。':'未执行整账同步。')}}}
  }
  async function applySelectedDelete(id,run){
    const t=use(id,'apply'), {scope,eligible,remoteHash,markers,op,original}=t.selectedDelete
    const guard=()=>{const local=match(t);checkRestoreScope(t,read());return local}
    guard()
    const pre=await api.get(vault.get(),run.signal,markers)
    const local=guard(), key=op.id.toLowerCase()
    const rows=pre.data?.meals?.filter(x=>String(x?.id).toLowerCase()===key)
    if(pre.accountId!==user.accountId||pre.revision!==t.revision||
       core.hash([core.hash(pre.data),union(pre.markers||[])])!==remoteHash||
       rows?.length!==1||rows[0].id!==op.id||
       core.hash(['lean.pending-delete.v1','meals',op.id,rows[0]])!==op.hash)fail('stale')
    const remaining=local.intents.filter(i=>core.hash(i)!==original)
    if(remaining.length!==local.intents.length-1)fail('stale')
    disk(()=>book.backup(local.data))
    let receipt,after
    try{
      receipt=await api.deleteMeal(vault.get(),op,t.revision,run.signal,guard)
      match(t)
      if(!receipt?.ok||!Number.isSafeInteger(receipt.revision)||receipt.revision<=t.revision)fail('delete_unconfirmed')
      after=await api.get(vault.get(),run.signal,markers)
    }catch(e){
      if(e instanceof SyncError||[401,403].includes(e.status)||e.kind==='identity')throw e
      if(e.kind==='stale_write'||e.kind==='observed_advance')fail('stale')
      if(e.kind==='deletion_not_supported'||e.status===409)throw e
      fail('delete_unconfirmed')
    }
    match(t)
    const meta=read()
    if(meta.owner!==scope.owner||meta.restoreEpoch!==scope.restoreEpoch||meta.restored||
       after?.accountId!==user.accountId||!Number.isSafeInteger(after.revision)||
       after.revision<Math.max(receipt.revision,announced,meta.seen?.revision||0)||
       !Array.isArray(after.data?.meals)||after.data.meals.some(x=>String(x?.id).toLowerCase()===key)||
       after.markers?.filter(m=>m.entity==='meals'&&m.id===key).length!==1)fail('delete_unconfirmed')
    const nextMarkers=union(markers,after.markers),hash=core.hash(after.data)
    // Record the receipt first. A failed journal rename can then be reconciled
    // from the server marker without authorizing another deletion.
    disk(()=>store.write({...meta,markers:nextMarkers,markerPresent:true,
      seen:{revision:after.revision,hash,signed:core.hash([hash,nextMarkers])}}))
    disk(()=>book.apply(local.data,remaining))
    if(drafts)try{drafts.acknowledge(scope,eligible)}catch{warning=messages.secure}
    return {applied:true,singleDelete:true,...deletionCounts(remaining),revision:after.revision,
      remaining:{items:[],summary:{blocked:true,conflicts:0,revision:after.revision,
        notice:'云端已确认删除所选饮食。其他改动未提交，请点「核对记录」继续。'}}}
  }
  async function applyRestored(id,run){
    const t=use(id,'apply')
    checkRestoreScope(t,read())
    // Run the authenticated read after the renderer freezes the journal for
    // its final Apply IPC. There is no renderer round-trip before local commit.
    const latest=await api.get(vault.get(),run.signal,t.localRestore.markers)
    const local=match(t),meta=read()
    checkRestoreScope(t,meta)
    if(latest?.accountId!==user.accountId||latest.revision!==t.revision||
       core.hash([core.hash(latest.data),union(latest.markers||[])])!==t.localRestore.remoteHash)fail('stale')
    const {operation,row,scope,eligible,remaining}=t.localRestore
    const exact=core.hash(operation)
    const intents=local.intents.filter(i=>core.hash(i)!==exact)
    if(intents.length!==local.intents.length-1||
       local.data.meals.some(x=>typeof x?.id==='string'&&x.id.toLowerCase()===row.id.toLowerCase())||
       meta.markers?.some(m=>m.entity==='meals'&&m.id===row.id.toLowerCase()))fail('stale')
    const data={...local.data,meals:[...local.data.meals,row]}
    disk(()=>book.backup(local.data))
    disk(()=>book.apply(data,intents))
    if(drafts)try{drafts.acknowledge(scope,eligible)}catch{warning=messages.secure}
    return {applied:true,localRestore:true,remaining,...deletionCounts(intents),revision:t.revision}
  }
  function apply(id) {
    const t=use(id,'apply'), meta=read()
    if(t.proof&&(t.proof.epoch!==epoch||meta.restoreEpoch!==t.proof.restoreEpoch||
       core.hash(meta.base)!==t.proof.hash||announced>t.revision))fail('stale')
    if(!meta.pending || meta.pending.localHash!==t.hash ||
       meta.pending.remoteHash!==core.hash(t.expected)) fail('stale')
    if(readRecordQueue(meta).length)fail('stale')
    if(t.plan.needsApply) disk(()=>book.apply(t.plan.local,t.outbox?.pending||[]))
    let incomplete=false
    // A PUT can advance without returning a snapshot. Carry only evidence
    // for the revision actually observed, without disabling the append path.
    const observed=meta.seen?.revision===t.revision?meta.seen:null
    try {store.write({owner:user.key,restoreEpoch:meta.restoreEpoch||randomUUID(),base:t.expected,
      appliedWire:observed?.wireHash,appliedSigned:observed?.signed,markers:t.markers,markerPresent:!!t.markerPresent,kept:t.plan.kept||{},revision:t.revision,confirmedAt:now(),recordRejected:meta.recordRejected,rejectedUploads:meta.rejectedUploads,settingsReview:t.plan.settingsReview??meta.settingsReview})}
    catch {incomplete=true} // The already-applied journal MUST still reload.
    if(!incomplete){
      writeHold=null
      if(drafts&&t.resolvedDraft)
        try{drafts.acknowledge(t.resolvedDraft.scope,t.resolvedDraft.eligible)}catch{warning=messages.secure}
    }
    if(!incomplete)recordPendingCount=0
    if(api.subscribe&&!incomplete)applied=t.revision
    if(api.putFromBase&&!incomplete&&t.epoch===epoch)verified={epoch,revision:t.revision,hash:core.hash(t.expected)}
    if(api.appendMeal&&!incomplete&&t.epoch===epoch&&meta.restoreEpoch)
      verified={epoch,restoreEpoch:meta.restoreEpoch,revision:t.revision,generation:book.generation(),
        hash:core.hash(t.expected),localHash:t.plan.needsApply?core.hash(t.plan.local):t.hash}
    return {applied:!!t.plan.needsApply,revision:t.revision,incomplete,recordFollowup:!incomplete&&!!t.recordFollowup,...deletionCounts(t.outbox?.pending)}
  }
  const revoke = token => Promise.resolve().then(()=>api.revoke(token)).catch(()=>{})
  // Overlap the ordinary preview with renderer work. A single-use ticket
  // retains every GET, identity/hash check, full apply guard and recovery
  // step; neither a stale view nor a speculative write is allowed.
  function prefetch(expectedEpoch) {
    if(mock||!api.subscribe||!user||writeHold||epoch!==expectedEpoch||ticket||active||user.expiresAt<=now())return
    const start={epoch,generation:book.generation(),at:now()}
    eager=null
    // Start *after* the completed durable-save IPC. Only the exact foreground
    // local append can be sent before the renderer's ordinary preview round
    // trip. Never consume an apply token here; UI guards still own that step.
    start.ready=Promise.resolve().then(async()=>{
      check(start.epoch)
      if(start.generation!==book.generation())fail('stale')
      const result=await invoke('preview','committed')
      if(ticket?.appendOut&&ticket.id===result.id&&start.generation===book.generation()&&
         start.epoch===epoch&&announced<=ticket.revision&&now()-start.at<=120)
        return {result:await invoke('confirm',result.id)}
      return {result}
    }).catch(error=>({error}))
    eager=start
  }
  function activate(result,run,{claimAuthorized=false,resumed=false}={}){
    check(run.epoch)
    if(!result||typeof result.accountId!=='string'||!result.accountId||
       !Number.isSafeInteger(result.expiresAt)||result.expiresAt<=now())fail('protocol')
    const key=ownerKey(result.accountId), meta=disk(()=>store.read())
    if(meta.owner&&meta.owner!==key)fail('other')
    const guest=stable&&book.isGuest?.()
    if(guest&&(meta.restored||!meta.owner&&!book.emptyOwner?.()))fail('other')
    if(stable&&!guest&&(!meta.owner||meta.restored)&&!claimAuthorized){
      if(resumed)fail('claim')
      const state=current()
      claim={id:randomUUID(),epoch,hash:state.hash,generation:state.generation,result}
      return {claimRequired:true}
    }
    authExpired=false
    writeHold=meta.writeHold||null
    recordPendingCount=meta.owner===key&&Array.isArray(meta.recordPending)?meta.recordPending.length:0
    vault.set(result.token)
    if(!meta.owner||!meta.restoreEpoch||meta.restored)
      disk(()=>store.write({...meta,owner:key,restoreEpoch:meta.restoreEpoch||randomUUID(),restored:false}))
    const switched=guest&&disk(()=>book.selectGuest(false))
    if(stable&&leases&&!resumed)try{
      if(leases.read().revokes.some(x=>x.token===result.token))fail('expired')
      leases.remember(rawLease(result,result.token))
    }catch(e){if(e instanceof SyncError)throw e;warning=messages.secure}
    user={key,accountId:result.accountId,label:mock?'测试账号':result.label,expiresAt:result.expiresAt}
    epoch++
    startEvents(meta)
    return switched?{journalChanged:true}:{}
  }
  async function invoke(action,arg) {
    if(action==='preview'&&arg!=='committed'&&eager) {
      const start=eager
      eager=null
      const {result,error}=await start.ready
      if(error)throw error
      check(start.epoch)
      const prepared=ticket?.stage==='preview'&&ticket.id===result?.id
      const posted=ticket?.stage==='apply'&&ticket.appendOut&&ticket.id===result?.applyId
      if(arg==='local'&&!active&&(prepared||posted)&&
         start.generation===book.generation()&&now()>=start.at&&now()-start.at<=120&&
         ticket.revision>=announced&&ticket.epoch===epoch) {
        match(ticket)
        return result
      }
      // A newer edit, elapsed lease, or announced revision always re-reads.
    }
    if(action==='status') return status()
    if(action==='settingsStatus')return settingsStatus()
    if(action==='stageSettings')return stageSettings(arg)
    if(action==='probe'){
      probe?.()
      if(stable)void revokeQueued()
      if(stable&&!user&&!claim&&!active&&!book.isGuest?.()&&arg==='resume')return invoke('resume')
      if(stable&&user&&!ticket&&!active&&now()>=refreshAfter&&user.expiresAt-now()<=30*864e5&&
         api.capabilities().sessionRefresh)return invoke('refresh')
      return status()
    }
    if(action==='logout') {
      authExpired=false
      // Explicit logout switches profiles. Expiry and temporary loss of
      // connectivity keep the current offline owner journal available.
      const switched=!!(arg!==restoreLogout&&stable&&user&&book.selectGuest&&disk(()=>book.selectGuest(true)))
      let token,userInfo=user||claim?.result
      try {
        token=user?vault.get():claim?.result.token
        if(stable&&leases){
          const queued=token&&userInfo?rawLease(userInfo,token):leases.read().session
          leases.consume(queued?{revoke:queued}:{})
        }
      }catch{warning=messages.secure}
      finally{reset()}
      if(switched){
        if(leases)void revokeQueued().catch(()=>{})
        else if(token)revoke(token)
        return {...status(),journalChanged:true}
      }
      if(stable&&leases&&await revokeQueued()!==false)
        return status()
      if(stable&&leases)return {...status(),notice:warning||messages.logout_pending}
      if(token){
        try{await api.revoke(token)}catch{return {...status(),notice:messages.logout_pending}}
      }
      return status()
    }
    if(active) fail('busy')
    if(action==='archiveSettings')return archiveSettings(arg)
    if(action==='cancel') {ticket=verified=null; return status()}
    const controller=new AbortController()
    active=controller
    const run={epoch,signal:controller.signal}
    try {
      if(action==='login' || action==='register') {
        const registering=action==='register'
        if(user||mock&&(registering||!['A','B'].includes(arg)))fail('invalid')
        const result=await api[action](arg,run.signal)
        if(epoch!==run.epoch) {if(result?.token) revoke(result.token);fail('canceled')}
        if(!mock&&registering) {
          // Creating an account never uploads this device's data or binds its
          // ledger. A separate, explicit Login and Enable Sync action does.
          if(result?.token) await api.revoke(result.token)
          else if(!result?.registered) fail('protocol')
          return {registered:true}
        }
        try {return activate(result,run)}
        catch(err) {if(result?.token)revoke(result.token);vault.clear();throw err}
      }
      if(action==='syncSettings')return await syncSettings(run)
      if(action==='reviewSettings')return await reviewSettings(run)
      if(stable&&action==='capabilities')return await api.capabilities(run.signal)
      if(stable&&action==='recoveryRequest')return await api.recoveryRequest(arg,run.signal)
      if(stable&&action==='recoveryReset'){
        const r=await api.recoveryReset(arg,run.signal)
        badAuth(false)
        return r
      }
      if(stable&&action==='resume') {
        if(user||claim||book.isGuest?.()||!leases?.safe())return status()
        const entry=leases.read().session
        if(!entry)return status()
        const meta=disk(()=>store.read())
        if(!meta.owner||meta.owner!==ownerKey(entry.ownerId)||meta.restored||entry.expiresAt<=now()){
          leases.consume()
          return status()
        }
        resuming=true
        try {
          const r=await api.resume(entry,run.signal)
          return activate(r,run,{resumed:true})
        }catch(e){
          if([401,403].includes(e.status)||e.kind==='auth'||e.kind==='identity')badAuth()
          // Transport failure keeps the sealed lease so an online wake can retry.
          throw e
        }finally{resuming=false}
      }
      if(stable&&action==='claim') {
        const c=claim
        if(!c||arg!==c.id||c.epoch!==epoch||c.result.expiresAt<=now())fail('stale')
        match(c)
        const refreshed=await api.resume(rawLease(c.result,c.result.token),run.signal)
        match(c)
        if(refreshed.accountId!==c.result.accountId)fail('other')
        disk(()=>book.backup(current().data))
        claim=null
        return activate(refreshed,run,{claimAuthorized:true})
      }
      if(stable&&action==='declineClaim'){
        const c=claim
        if(c)revoke(c.result.token)
        reset()
        return status()
      }
      if(!user) fail('offline')
      check(run.epoch)
      if(stable&&action==='refresh'){
        if(ticket||!api.capabilities().sessionRefresh||user.expiresAt-now()>30*864e5)return status()
        const old=user,meta=read()
        refreshAfter=now()+60*1000
        // Old stream/auth callbacks are canceled and their reconnect/expiry
        // tasks cleared before the old bearer can be invalidated by exchange.
        stopEvents()
        let r
        try {r=await api.refresh(vault.get(),run.signal)}
        catch(e){
          if(epoch===run.epoch&&user===old){
            if([401,403].includes(e.status)||e.kind==='identity'){badAuth();fail('expired')}
            startEvents(meta)
          }
          throw e
        }
        check(run.epoch)
        if(user!==old||r.accountId!==old.accountId||r.expiresAt<=old.expiresAt)fail('protocol')
        if(leases)try{leases.remember(rawLease(r,r.token))}catch{warning=messages.secure}
        vault.set(r.token)
        user={...old,label:r.label,expiresAt:r.expiresAt}
        epoch++
        startEvents(meta)
        return status()
      }
      if(stable&&action==='changePassword'){
        const token=vault.get()
        return await api.changePassword(token,arg,run.signal)
      }
      if(!mock&&action==='sessions'){
        const devices=await api.sessions(vault.get(),run.signal)
        check(run.epoch)
        return {devices}
      }
      if(!mock&&action==='revokeDevice'){
        await api.revokeDevice(vault.get(),arg,run.signal)
        check(run.epoch)
        return {revoked:true}
      }
      if(action==='preview'){
        if(['inbound-records','inbound-exercises'].includes(arg))return await receiveRecords(run)
        if(arg==='manual'||writeHold)return await preview(run,null,null,arg==='manual')
        return (!settingsOutbox&&directPreview(run,arg))||arg==='local'&&hotPreview(run)||await preview(run)
      }
      if(action==='saveConflictDraft'){
        const t=ticket
        if(!drafts||!t||t.id!==arg?.id||t.stage!=='choose')fail('stale')
        match(t)
        const meta=read()
        if(!meta.owner||meta.owner!==t.scope.owner||meta.restoreEpoch!==t.scope.restoreEpoch||meta.restored)fail('stale')
        const count=disk(()=>drafts.persist(t.scope,t.eligible,arg.choices))
        return {saved:count}
      }
      if(action==='resolve') {
        if(arg?.choices===null)return await applyCloudAlignment(arg.id,run)
        if(ticket?.id===arg?.id&&Object.keys(arg?.choices||{}).some(k=>ticket.scoped?.[k]))
          return await applyScoped(arg.id,arg.choices,run)
        const decision=use(arg?.id,'choose')
        const choices=arg.choices
        if(!decision.fullResolution||!choices||typeof choices!=='object'||Array.isArray(choices)||
           Object.keys(choices).length!==decision.eligible.length||
           decision.eligible.some(c=>!Object.hasOwn(choices,c.key)||!['local','remote'].includes(choices[c.key])))
          fail('stale')
        return await preview(run,null,{...decision,choices},!!decision.manual)
      }
      if(action==='confirm') return await confirm(arg,run)
      // The authenticated event and journal stay in main. The renderer
      // has already checked that the foreground editor is clean and made
      // the application inert. A miss returns immediately for normal sync.
      if(action==='apply'&&arg?.kind==='direct') {
        if(!api.acceptAppend||!book.reopen||eager||arg.epoch!==epoch||
           arg.revision!==announced||arg.revision!==applied+1)return {fallback:true}
        const prepared=directPreview(run,'wake')
        if(!prepared)return {fallback:true}
        const ready=await confirm(prepared.id,run,true)
        if(!ready.applyId)return {fallback:true}
        check(run.epoch)
        const result=apply(ready.applyId)
        // Read only the actual post-rename journal; never render the SSE row.
        return {...result,reloaded:disk(()=>book.reopen())}
      }
      if(action==='apply'&&ticket?.selectedDelete)return await applySelectedDelete(arg,run)
      if(action==='apply') return ticket?.localRestore?await applyRestored(arg,run):apply(arg)
      fail('invalid')
    } catch(err) {
      verified=null
      if(err instanceof SyncError) throw err
      if(epoch!==run.epoch) fail('canceled')
      if(err?.kind==='identity'&&(user||claim)){
        badAuth()
        onSignal({auth:true,epoch})
        fail('expired')
      }
      if(err?.kind==="revision"||err?.kind==="identity")fail("protocol")
      if(Object.hasOwn(messages,err?.kind))fail(err.kind)
      if([401,403].includes(err?.status)) {badAuth();fail('expired')}
      fail(err?.network?'network':'invalid')
    } finally {if(active===controller) active=null}
  }
  function restored() {
    if(settingsOutbox)disk(()=>settingsOutbox.rotateDevice())
    if(stable||user||claim)void invoke('logout',restoreLogout).catch(()=>{})
    else badAuth()
    const meta=disk(()=>store.read())
    recordPendingCount=0
    if(meta.owner) disk(()=>store.write({owner:meta.owner,restoreEpoch:randomUUID(),restored:true,markers:meta.markers||[]}))
  }
  return {invoke,status,reset,restored,prepareSave,prefetch}
}
module.exports={secrets,ledger,session,SyncError}
