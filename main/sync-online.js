'use strict'
/**
 * Lean online sync, main process only. Not a generic network bridge.
 * The approved isolated compatibility endpoint cannot be set in app settings,
 * installer, environment or IPC. Request injection is for offline tests only.
 */
const https=require('node:https')
const core=require('../renderer/lean-sync-core')
const settings=require('./settings-journal')
const {createHash}=require('node:crypto')
const events=require('./sync-events')
const endpoint=require('./rc-endpoint')
const records=require('./sync-records')
const RECORD_PATH='/api/data/records/mutate'
const PUSH_ONLINE=true
const onlineAgent=new https.Agent({keepAlive:true,maxSockets:2,maxFreeSockets:2,timeout:20000})
const {union,suppress,blank,preserveWeights}=require('./sync-deletions')
// Build-time allowlist. No endpoint, username or release flag can be supplied via IPC.
const stableOwner=id=>typeof id==='string'&&/^[A-Za-z0-9._:-]{8,128}$/.test(id)
const has=(v,...k)=>v!==null&&typeof v==='object'&&!Array.isArray(v)&&k.every(x=>Object.hasOwn(v,x))
const iso=v=>typeof v==='string'&&/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?(?:Z|[+-]\d\d:\d\d)$/.test(v)&&
  Number.isFinite(Date.parse(v))&&new Date(v.slice(0,10)).toISOString().startsWith(v.slice(0,10))
const sessionId=id=>typeof id==='string'&&/^[A-Za-z0-9_-]{1,100}$/.test(id)

// Match R1's request ceiling and leave room for the response envelope.
const MAX_WRITE=20*1024*1024, MAX_LEDGER=24*1024*1024, MAX_OTHER=8*1024*1024
const TIMEOUT=12000
// Release gate. Do not flip until account/session and data contracts are verified
// against a disposable account and between both fully packaged apps.
const RELEASE_ONLINE=endpoint.enabled
const exact=(v,...k)=>v!==null&&typeof v==='object'&&!Array.isArray(v)&&Object.keys(v).length===k.length&&k.every(x=>Object.hasOwn(v,x))
const revision=n=>Number.isSafeInteger(n)&&n>=0
const tokenValid=s=>typeof s==='string'&&s.length>=16&&s.length<=4096&&/^[A-Za-z0-9._~+/-]+=*$/.test(s)
const fp=s=>createHash('sha256').update(s).digest('hex')
const error=(kind='protocol',status,network=false)=>Object.assign(new Error('Lean sync: '+kind),{kind,status,network})
const check=(ok,kind)=>{if(!ok)throw error(kind)}
function parseJson(buf) {
  const text=new TextDecoder('utf-8',{fatal:true}).decode(buf)
  const result=JSON.parse(text), stack=[]
  for(const [token] of text.matchAll(/"(?:\\.|[^"\\])*"\s*:?|[{}\[\]]/g)){
    if(token==='{'||token==='['){check(stack.length<40);stack.push(token==='{'?new Set():null)}
    else if(token==='}'||token===']')stack.pop()
    else if(token.endsWith(':')){
      const key=JSON.parse(token.slice(0,-1)),local=stack.at(-1)
      check(local&&!local.has(key));local.add(key)
    }
  }
  return result
}
const authCodes={
  invalid_credentials:401, rate_limited:429, invalid_invite:403,
  username_taken:409,bad_request:400
}
const namedError=(url,status,body)=>{
  const code=Object.keys(authCodes).find(c=>c===body?.error&&authCodes[c]===status)
  if((url==='/api/auth/login'||url==='/api/auth/register')&&code)return error(code,status)
  if(url==='/api/auth/change-password'&&code==='invalid_credentials')return error('wrong_current_password',status)
  if(url==='/api/auth/recovery/reset'&&status===400&&body?.error==='invalid_recovery_token')return error('invalid_recovery_token',status)
  if(url.startsWith('/api/auth/sessions/')&&status===404&&body?.error==='session_not_found')return error('session_not_found',status)
  if([401,403].includes(status))return error('auth',status)
  if(status===409&&url==='/api/data')return error('write_rejected',status)
  return error('http',status)
}
// A generic HTTP 409 is not a permission to reread and retry a PUT.
function putConflict(body, base) {
  if(exact(body,'error','revision')&&body.error==='stale base_revision'&&
     revision(body.revision)&&body.revision>base)
    return Object.assign(error('stale_write',409),{revision:body.revision})
  if(has(body,'error')&&body.error==='snapshot_requires_review')return error('snapshot_requires_review',409)
  if(has(body,'error')&&body.error==='deletion_not_supported')return error('deletion_not_supported',409)
  return error('write_rejected',409)
}
function settingsConflict(body,attemptedBase) {
  if(exact(body,'error','revision')&&body.error==='stale base_revision'&&revision(body.revision)&&body.revision>attemptedBase)
    return Object.assign(error('stale_settings',409),{revision:body.revision})
  if(exact(body,'error','ledger_date')&&body.error==='goal_date_not_editable'&&settings.day(body.ledger_date))
    return Object.assign(error('goal_date_not_editable',409),{ledgerDate:body.ledger_date})
  if(exact(body,'error')&&['snapshot_requires_review','revision_exhausted'].includes(body.error))
    return error('settings_denied',409)
  return error('settings_unknown',409)
}
function route(method,url){
  return (method==='POST'&&[RECORD_PATH,'/api/data/meals/delete','/api/auth/login','/api/auth/logout','/api/auth/change-password','/api/auth/refresh','/api/auth/recovery/request','/api/auth/recovery/reset'].includes(url))||
    (method==='GET'&&['/api/auth/sessions','/api/me','/api/data'].includes(url))||
    (method==='PUT'&&url==='/api/data')||
    (method==='PATCH'&&url==='/api/data/settings')||
    (method==='DELETE'&&/^\/api\/auth\/sessions\/[A-Za-z0-9_-]{1,100}$/.test(url))
}
function wire(method,url,bearer,data,signal){
  return new Promise((resolve,reject)=>{
    let req,done=false,timer,knownRejectedPut=false
    const finish=(e,value)=>{
      if(done)return
      done=true;clearTimeout(timer);signal?.removeEventListener('abort',abort)
      if(e){req?.destroy();reject(e)}else resolve(value)
    }
    const network=()=>finish(knownRejectedPut?error('write_rejected',409):error('network',undefined,true)),abort=()=>finish(error('canceled'))
    if(!endpoint.enabled||!route(method,url)||(bearer!==null&&!tokenValid(bearer)))return finish(error())
    // The only unauthenticated requests are register and login.
    if((bearer===null)!==['/api/auth/login','/api/auth/recovery/request','/api/auth/recovery/reset'].includes(url))return finish(error())
    if(signal?.aborted)return abort()
    let body
    const writeLimit=url==='/api/data'||url==='/api/data/meals/delete'||url===RECORD_PATH?MAX_WRITE:MAX_OTHER
    try{if(data!==undefined){body=JSON.stringify(data);if(Buffer.byteLength(body)>writeLimit)return finish(error('size'))}}catch{return finish(error())}
    const headers={'Accept':'application/json','Accept-Encoding':'identity','Cache-Control':'no-store','User-Agent':'Lean-Windows-Sync/1.5.17'}
    if(bearer!==null)headers.Authorization='Bearer '+bearer
    if(body!==undefined){headers['Content-Type']='application/json; charset=utf-8';headers['Content-Length']=Buffer.byteLength(body)}
    signal?.addEventListener('abort',abort,{once:true})
    timer=setTimeout(network,TIMEOUT)
    try{
      req=https.request({...endpoint.tls(),path:url,method,headers,agent:PUSH_ONLINE?onlineAgent:false,rejectUnauthorized:true,minVersion:'TLSv1.2'},res=>{
        const status=res.statusCode
        const rejectedPut=knownRejectedPut=status===409&&((method==='PUT'&&url==='/api/data')||(method==='POST'&&(url==='/api/data/meals/delete'||url===RECORD_PATH)))
        const shortRead=()=>rejectedPut?finish(error('write_rejected',409)):network()
        res.on('error',shortRead);res.on('aborted',shortRead)
        if(done)return res.destroy()
        if(status>=300&&status<400)return finish(error('redirect',status))
        const mime=res.headers['content-type']||''
        const limit=rejectedPut?4096:method==='GET'&&url==='/api/data'?MAX_LEDGER:MAX_OTHER
        if(!/^application\/json(?:\s*;\s*charset\s*=\s*(?:utf-8|"utf-8"))?$/i.test(mime)||
          (res.headers['content-encoding']||'identity')!=='identity')return finish(namedError(url,status))
        if(Number(res.headers['content-length'])>limit)return finish(status===200?error('size'):namedError(url,status))
        let len=0
        const chunks=[]
        res.on('data',c=>{if(!done){len+=c.length;if(len>limit)return rejectedPut?finish(error('write_rejected',409)):finish(error('size'));chunks.push(c)}})
        res.on('end',()=>{
          if(done)return
          if(!res.complete)return shortRead()
          try{
            const response=parseJson(Buffer.concat(chunks,len))
            if(bearer&&JSON.stringify(response).includes(bearer))
              return finish(rejectedPut?error('write_rejected',409):error('protocol'))
            if(rejectedPut&&url===RECORD_PATH){
              if(exact(response,'error','revision','op_id','entity','id')&&['record_conflict','record_deleted','record_link_conflict','record_identity_changed','op_id_reused'].includes(response.error)&&
                 revision(response.revision)&&response.revision>=data.base_revision&&
                 ['op_id','entity','id'].every(k=>response[k]===data[k]))
                return finish(Object.assign(error(response.error,409),{revision:response.revision}))
              if(response?.error==='op_id_reused')return finish(error('op_id_reused',409))
              if(response?.error==='snapshot_requires_review')return finish(error('snapshot_requires_review',409))
              return finish(error('write_rejected',409))
            }
            if(rejectedPut)return finish(putConflict(response,data?.base_revision))
            if(url===RECORD_PATH&&exact(response,'error')&&
              (status===400&&['bad_request','invalid_body_size'].includes(response.error)||
               status===413&&response.error==='invalid_body_size'||status===507&&response.error==='record_receipt_capacity'))
              return finish(error('record_validation',status))
            if(status===409&&method==='PATCH')return finish(settingsConflict(response,data?.base_revision))
            if(status!==200)return finish(namedError(url,status,response))
            finish(null,response)
          }catch{finish(rejectedPut?error('write_rejected',409):error('protocol'))}
        })
      })
      req.on('error',network);req.on('upgrade',(_r,socket)=>{socket.destroy();finish(error())})
      req.end(body)
    }catch{network()}
  })
}
// Never include the server-only marker array in a journal or a local backup.
function separate(doc,known) {
  check(doc?.version===3&&!Array.isArray(doc))
  const {_tombstones:incoming=[],_leanFavoriteLinksV1:links,...raw}=doc
  check(!Object.hasOwn(raw,records.privateKey)&&!Object.hasOwn(raw,'__leanLocalDeleteQueueV1')&&!Object.hasOwn(raw,'_leanHeldBaselinesV1'))
  // Server links are distinct from the local favorite index. Keep their
  // original contents only on the authenticated, revision-bound transport.
  if(links!==undefined)check(Array.isArray(links)&&links.every(link=>
    exact(link,'key','id')&&typeof link.key==='string'&&link.key.trim()&&records.uuid(link.id)))
  // R1's null means exactly no advertised markers, not an instruction
  // to clear locally known markers or to infer a deletion from a missing row.
  check(incoming===null||Array.isArray(incoming),'tombstones')
  // Historical opaque entries are carried back verbatim only in the legacy
  // PUT envelope, never interpreted as permission to remove a local record.
  const verified=(incoming||[]).filter(m=>exact(m,'entity','id')&&records.tables.includes(m.entity)&&records.uuid(m.id))
  const marker=union(known,verified)
  // A deletion receipt is authoritative only if the authenticated ledger
  // contains a single marker AND the actual raw row is gone.
  const gone=new Set()
  for(const {entity,id} of verified){
    const key=entity+':'+id.toLowerCase()
    check(!gone.has(key),'tombstones')
    gone.add(key)
  }
  for(const m of marker)check(gone.has(m.entity+':'+m.id),'tombstones')
  for(const t of records.tables)for(const row of raw[t]||[])
    check(!gone.has(t+':'+String(row?.id).toLowerCase()),'tombstones')
  return {data:suppress(raw,marker),marker,present:incoming!==null&&Object.hasOwn(doc,'_tombstones'),
    rawMarkers:incoming,links,hashInput:doc}
}
function restoreMarker(doc,pre){
  check(!Object.hasOwn(doc,'_tombstones')&&!Object.hasOwn(doc,'_leanFavoriteLinksV1'))
  const filtered=suppress(doc,pre.marker)
  check(core.canonical(filtered)===core.canonical(doc),'tombstones')
  if(pre.links!==undefined)doc={...doc,_leanFavoriteLinksV1:pre.links}
  return pre.present||pre.marker.length?{...doc,_tombstones:pre.rawMarkers??pre.marker}:doc
}
function fields(arg,register=false){
  const keys=register?['username','password','invite_code']:['username','password','device_name']
  check(exact(arg,...keys),'bad_request')
  const {username,password,invite_code,device_name}=arg
  check(typeof username==='string'&&/^[A-Za-z0-9_-]{1,64}$/.test(username),'bad_request')
  check(typeof password==='string'&&Array.from(password).length>=8&&password.length<=1024&&!password.includes('\x00'),'bad_request')
  if(!register)check(typeof device_name==='string'&&device_name.length>=1&&device_name.length<=80&&!/[\p{Cc}]/u.test(device_name),'bad_request')
  if(register)check(typeof invite_code==='string'&&/^[A-Za-z0-9._~-]{1,256}$/.test(invite_code),'bad_request')
  return {...arg}
}
function create({request=wire,clock=Date.now,eventsOpen=PUSH_ONLINE?events.open:null,fixtureFeatures}={}){
  let binding
  // Only a future reviewed build may declare formal capabilities. Tests may
  // supply a static capability fixture with an injected non-network transport.
  const enabledCaps=()=>{
    const cfg=request!==wire?fixtureFeatures?.():endpoint.contract
    const approved=cfg?.identity==='owner-id-v1'
    return {recovery:approved&&cfg.password_recovery===true,
      changePassword:approved&&cfg.password_change===true,sessionRefresh:approved&&cfg.session_refresh===true}
  }
  const live=(token)=>{
    if(!binding||!tokenValid(token)||binding.hash!==fp(token)||binding.expiresAt<=clock())throw error('auth',401)
    return binding
  }
  async function identity(token,signal){
    let r
    try{r=await request('GET','/api/me',token,undefined,signal)}
    catch(e){
      // Malformed/redirected/noncontract identity is different from an
      // unavailable connection; never keep using authority after the former.
      if(e.kind==='protocol'||e.kind==='redirect'||
         e.kind==='http'&&e.status>=200&&e.status<500&&e.status!==429)
        throw error('identity')
      throw e
    }
    check(has(r,'username','owner_id','revision')&&typeof r.username==='string'&&/^[A-Za-z0-9_-]{1,64}$/.test(r.username)&&revision(r.revision)&&stableOwner(r.owner_id),'identity')
    return r
  }
  async function checkOwner(token,signal){
    const owner=live(token)
    let me
    try{me=await identity(token,signal)}
    catch(e){
      if(binding!==owner||signal?.aborted)throw error('canceled')
      if(e.kind==='identity'||[401,403].includes(e.status))binding=null
      throw e
    }
    if(signal?.aborted||live(token)!==owner)throw error('canceled')
    if(me.owner_id!==owner.id){binding=null;throw error('identity')}
    owner.label=me.username
    owner.recordMutation=me.capabilities?.record_mutation_v1===true
    check(me.revision>=owner.floor,'revision')
    owner.floor=me.revision
    return owner
  }
  async function revoke(token,signal){
    if(!tokenValid(token))return {ok:false}
    if(binding?.hash===fp(token))binding=null
    const r=await request('POST','/api/auth/logout',token,undefined,signal)
    check(has(r,'ok')&&r.ok===true)
    return {ok:true}
  }
  async function authenticate(arg,signal,register){
    if(register)throw error('staging_account')
    const body=fields(arg,false)
    const r=await request('POST','/api/auth/login',null,body,signal)
    check(has(r,'session_token')&&tokenValid(r.session_token))
    const token=r.session_token
    try{
      check(has(r,'user','expires_at')&&has(r.user,'username','owner_id')&&typeof r.user.username==='string'&&/^[A-Za-z0-9_-]{1,64}$/.test(r.user.username)&&stableOwner(r.user.owner_id),'identity')
      check(iso(r.expires_at)&&Date.parse(r.expires_at)>clock())
      const expiry=Date.parse(r.expires_at)
      const me=await identity(token,signal)
      check(!signal?.aborted,'canceled')
      check(me.owner_id===r.user.owner_id,'identity')
      binding={hash:fp(token),id:me.owner_id,label:me.username,expiresAt:expiry,floor:me.revision,prior:null,seen:null}
      return {accountId:me.owner_id,label:me.username,token,expiresAt:expiry}
    }catch(e){binding=null;throw e}
  }
  async function sessions(token,signal){
    const owner=await checkOwner(token,signal)
    const r=await request('GET','/api/auth/sessions',token,undefined,signal)
    if(signal?.aborted||live(token)!==owner)throw error('canceled')
    check(has(r,'sessions')&&Array.isArray(r.sessions))
    const ids=new Set()
    const devices=r.sessions.map(x=>{
      check(has(x,'session_id','device_name','created_at','last_seen_at'))
      const hasCurrent=Object.hasOwn(x,'current'), hasAlias=Object.hasOwn(x,'is_current')
      check((hasCurrent||hasAlias)&&(!hasCurrent||typeof x.current==='boolean')&&
        (!hasAlias||typeof x.is_current==='boolean')&&(!hasCurrent||!hasAlias||x.current===x.is_current))
      const current=hasCurrent?x.current:x.is_current
      const id=Number.isSafeInteger(x.session_id)&&x.session_id>=0?String(x.session_id):x.session_id
      check(sessionId(id)&&!ids.has(id))
      ids.add(id)
      check(typeof x.device_name==='string'&&x.device_name.length<=256&&iso(x.created_at)&&
        (x.last_seen_at===null||iso(x.last_seen_at)))
      return {session_id:id,device_name:x.device_name,created_at:x.created_at,last_seen_at:x.last_seen_at,current}
    })
    check(devices.filter(x=>x.current).length===1)
    return devices
  }
  async function revokeDevice(token,id,signal){
    check(sessionId(id),'bad_request')
    const owner=live(token),devices=await sessions(token,signal)
    if(!devices.some(x=>x.session_id===id&&!x.current))throw error('session_not_found',404)
    const r=await request('DELETE','/api/auth/sessions/'+id,token,undefined,signal)
    if(signal?.aborted||live(token)!==owner)throw error('canceled')
    check(has(r,'ok')&&r.ok===true)
    return {ok:true}
  }
  async function sendPut(token,body,signal,authorized,pre) {
    check(pre&&exact(body,'base_revision','data')&&pre.rev===body.base_revision&&revision(pre.rev+1))
      const owner=await checkOwner(token,signal)
      check(owner===authorized)
      if(!stableOwner(owner.id))throw error('auth',401)
      if(owner.floor!==pre.rev)throw Object.assign(error('observed_advance'),{revision:owner.floor})
      // Ordinary writes may never carry locally rendered or drafted settings.
      check(core.canonical(settings.transferSettings(body.data,pre.data))===core.canonical(body.data))
      const input={base:pre.data,local:body.data,remote:pre.data}
      const plan=preserveWeights(core.plan(input),input)
      check(plan.ok&&plan.needsPut&&core.canonical(plan.remote)===core.canonical(body.data))
      const data=restoreMarker(plan.remote,pre)
      check(!JSON.stringify(data).includes(token))
      const r=await request('PUT','/api/data',token,{base_revision:pre.rev,data},signal)
      if(signal?.aborted||live(token)!==owner)throw error('canceled')
      check(has(r,'ok','revision')&&r.ok===true&&r.revision===pre.rev+1,'revision')
      owner.floor=r.revision
      return {ok:true,revision:r.revision}
  }
  const password=s=>typeof s==='string'&&Array.from(s).length>=8&&s.length<=1024&&!s.includes('\x00')
  const username=s=>typeof s==='string'&&/^[A-Za-z0-9_-]{1,64}$/.test(s)
  function capabilities(){return enabledCaps()}
  async function resume(sealed,signal) {
    check(stableOwner(sealed?.ownerId)&&tokenValid(sealed.token)&&Number.isSafeInteger(sealed.expiresAt)&&sealed.expiresAt>clock(),'auth')
    const me=await identity(sealed.token,signal)
    if(signal?.aborted)throw error('canceled')
    check(me.owner_id===sealed.ownerId,'identity')
    binding={hash:fp(sealed.token),id:me.owner_id,label:me.username,expiresAt:sealed.expiresAt,floor:me.revision,prior:null,seen:null}
    return {accountId:me.owner_id,label:me.username,token:sealed.token,expiresAt:sealed.expiresAt}
  }
  return Object.freeze({
    type:'online', stableOwnership:true,
    // The R1 PUT endpoint rejects any missing existing key, including
    // favorites, feed and custom exercise templates.
    snapshotDeletes:false,
    capabilities,resume,
    label:()=>binding?.label||'',
    async refresh(token,signal){
      check(enabledCaps().sessionRefresh,'capability')
      const owner=await checkOwner(token,signal)
      const r=await request('POST','/api/auth/refresh',token,{},signal)
      if(binding!==owner||signal?.aborted)throw error('canceled')
      check(exact(r,'session_token','expires_at','user')&&tokenValid(r.session_token)&&r.session_token!==token&&
        exact(r.user,'username','owner_id')&&r.user.owner_id===owner.id&&username(r.user.username)&&
        iso(r.expires_at)&&Date.parse(r.expires_at)>owner.expiresAt,'identity')
      const me=await identity(r.session_token,signal)
      if(binding!==owner||signal?.aborted)throw error('canceled')
      check(me.owner_id===owner.id&&me.revision>=owner.floor,'identity')
      const expiry=Date.parse(r.expires_at)
      binding={hash:fp(r.session_token),id:me.owner_id,label:me.username,expiresAt:expiry,
        floor:me.revision,prior:null,seen:null}
      return {accountId:me.owner_id,label:me.username,token:r.session_token,expiresAt:expiry}
    },
    async recoveryRequest(arg,signal){
      check(enabledCaps().recovery&&exact(arg,'username')&&username(arg.username),'capability')
      const r=await request('POST','/api/auth/recovery/request',null,arg,signal)
      check(exact(r,'ok')&&r.ok===true)
      return {accepted:true}
    },
    async recoveryReset(arg,signal){
      check(enabledCaps().recovery&&exact(arg,'recovery_token','new_password')&&tokenValid(arg.recovery_token)&&password(arg.new_password),'capability')
      const r=await request('POST','/api/auth/recovery/reset',null,arg,signal)
      check(exact(r,'ok')&&r.ok===true)
      return {reset:true}
    },
    async changePassword(token,arg,signal) {
      check(enabledCaps().changePassword&&exact(arg,'current_password','new_password')&&password(arg.current_password)&&password(arg.new_password),'capability')
      const owner=await checkOwner(token,signal)
      const r=await request('POST','/api/auth/change-password',token,arg,signal)
      if(signal?.aborted||live(token)!==owner)throw error('canceled')
      check(exact(r,'ok','reauth_required','sessions_revoked')&&r.ok===true&&r.reauth_required===false&&
        Number.isSafeInteger(r.sessions_revoked)&&r.sessions_revoked>=0)
      return {changed:true,sessionsRevoked:r.sessions_revoked}
    },
    ...(eventsOpen?{async subscribe(token,opts){
      // Verify the precise non-production identity with /me BEFORE opening SSE.
      const owner=await checkOwner(token,opts.signal)
      if(opts.signal?.aborted||owner!==live(token))throw error('canceled')
      const {onAppend,decodeAppend,...ordinary}=opts
      return eventsOpen({...ordinary,token,
        onReady:()=>{if(binding===owner)ordinary.onReady?.()},
        onOpen:()=>{if(binding===owner)ordinary.onOpen?.()},
        onRevision:revision=>{if(binding===owner)ordinary.onRevision(revision)}
      })
    }}:{}),
    login:(arg,signal)=>authenticate(arg,signal,false),
    register:(arg,signal)=>authenticate(arg,signal,true),
    revoke,sessions,revokeDevice,
    clear(){binding=null},
    async get(token,signal,known=[]){
      const candidate=live(token)
      candidate.prior=null // A failed read cannot preserve an earlier PUT permission.
      // No parallel GET: do not ask for any ledger bytes until /me has
      // verified the exact test identity.
      const owner=await checkOwner(token,signal)
      if(owner!==candidate||signal?.aborted||owner!==live(token))throw error('canceled')
      const r=await request('GET','/api/data',token,undefined,signal)
      if(signal?.aborted||live(token)!==owner)throw error('canceled')
      check(has(r,'revision','data')&&revision(r.revision)&&r.revision>=owner.floor,'revision')
      const empty=r.data===null
      check(!empty||r.revision===0,'revision')
      const doc=empty?blank():structuredClone(r.data)
      const {data,marker,present,rawMarkers,links,hashInput}=separate(doc,known)
      check(core.plan({base:null,local:blank(),remote:data}).ok)
      const hash=core.hash(hashInput)
      if(owner.seen?.revision===r.revision)check(owner.seen.hash===hash,'revision')
      owner.floor=r.revision;owner.seen={revision:r.revision,hash}
      owner.prior={data:structuredClone(data),marker,present,rawMarkers,links,rev:r.revision}
      return {accountId:owner.id,revision:r.revision,data,markers:marker,hasMarkers:present,empty,wireHash:hash,recordMutation:owner.recordMutation===true}
    },
    canContinueRead(token,reply){
      const owner=live(token)
      return owner.id===reply.accountId&&owner.recordMutation===true&&owner.prior?.rev===reply.revision&&
        owner.floor===reply.revision&&owner.seen?.hash===reply.wireHash
    },
    async mutateRecord(token,body,signal,stillCurrent,replay=false){
      const owner=live(token), pre=owner.prior
      const {entity,id,op_id,op,base_revision:base,expected,row}=body||{}
      check(records.tables.includes(entity)&&records.uuid(id)&&id===id.toLowerCase()&&
        records.uuid(op_id)&&op_id===op_id.toLowerCase()&&revision(base)&&
        (op==='delete'?exact(body,'op_id','entity','id','op','base_revision','expected'):
          op==='upsert'&&exact(body,'op_id','entity','id','op','base_revision','expected','row')))
      const key=entity==='weights'?(expected||row)?.date:id
      if(!replay){
        check(pre&&owner.recordMutation===true&&(op==='delete'?base<=pre.rev:base===pre.rev))
        const actual=records.get(pre.data,entity,key)
        check(actual!==false&&records.same(core,actual,expected))
      }
      check(expected===null?op==='upsert':records.uuid(expected?.id)&&expected.id.toLowerCase()===id)
      if(op==='upsert')check(records.validRow(core,entity,row)&&typeof row.id==='string'&&row.id.toLowerCase()===id&&
        (entity!=='weights'||row.date===key))
      check(!JSON.stringify(body).includes(token))
      const same=await checkOwner(token,signal)
      if(signal?.aborted||same!==owner||live(token)!==owner)throw error('canceled')
      if(owner.recordMutation!==true)throw error('capability')
      stillCurrent()
      const receipt=await request('POST',RECORD_PATH,token,body,signal)
      if(signal?.aborted||live(token)!==owner)throw error('canceled')
      check(exact(receipt,'ok','op_id','entity','id','revision','changed')&&receipt.ok===true&&
        ['op_id','entity','id'].every(k=>receipt[k]===body[k])&&revision(receipt.revision)&&
        receipt.revision>=base&&typeof receipt.changed==='boolean'&&
        (!receipt.changed||receipt.revision>base),'revision')
      owner.floor=Math.max(owner.floor,receipt.revision)
      return receipt
    },
    async deleteMeal(token,op,baseRevision,signal,stillCurrent){
      // Only sync-session can request this; never export a generic deletion IPC.
      const owner=live(token), pre=owner.prior
      owner.prior=null
      check(pre?.rev===baseRevision&&revision(baseRevision)&&revision(baseRevision+1))
      check(op?.table==='meals'&&op.intentVersion===1&&typeof op.id==='string'&&
        /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(op.id))
      const id=op.id.toLowerCase()
      const rows=pre.data.meals.filter(r=>String(r?.id).toLowerCase()===id)
      check(rows.length===1&&rows[0].id===op.id&&
        core.hash(['lean.pending-delete.v1','meals',op.id,rows[0]])===op.hash)
      const body={base_revision:pre.rev,id,expected:rows[0]}
      check(!JSON.stringify(body).includes(token))
      const same=await checkOwner(token,signal)
      if(signal?.aborted||same!==owner||live(token)!==owner)throw error('canceled')
      if(owner.floor!==pre.rev)throw Object.assign(error('observed_advance'),{revision:owner.floor})
      stillCurrent()
      let result
      try{result=await request('POST','/api/data/meals/delete',token,body,signal)}
      catch(e){
        if(e?.status===404||e?.status===405)throw error('deletion_not_supported',e.status)
        throw e
      }
      if(signal?.aborted||live(token)!==owner)throw error('canceled')
      check(exact(result,'ok','revision')&&result.ok===true&&revision(result.revision)&&
        result.revision>baseRevision,'revision')
      owner.floor=result.revision
      return result
    },
    async patchSettings(token,op,baseRevision,signal){
      const chosen=live(token),pre=chosen.prior
      check(pre?.rev===baseRevision&&revision(baseRevision),'protocol')
      chosen.prior=null
      const owner=await checkOwner(token,signal)
      if(signal?.aborted||owner!==chosen||live(token)!==owner)throw error('canceled')
      if(owner.floor!==baseRevision)throw Object.assign(error('stale_settings',409),{revision:owner.floor})
      const body=settings.requestBody(settings.normalize(op,settings.ledgerDate(clock())),baseRevision)
      const r=await request('PATCH','/api/data/settings',token,body,signal)
      if(signal?.aborted||live(token)!==owner)throw error('canceled')
      check(exact(r,'ok','revision','changed')&&r.ok===true&&typeof r.changed==='boolean'&&revision(r.revision)&&
         r.revision===baseRevision+(r.changed?1:0),'settings_unknown')
      owner.floor=r.revision
      return r
    },
    async put(token,body,signal){
      const authorized=live(token),pre=authorized.prior
      authorized.prior=null
      return sendPut(token,body,signal,authorized,pre)
    },
  })
}
module.exports={RELEASE_ONLINE,create,wire}
