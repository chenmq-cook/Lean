/* The renderer is an offline planner. No credentials, addresses or HTTP here. */
;(() => {
  'use strict'
  const sync=window.lean && window.lean.sync, core=window.LeanSyncCore
  const el=k=>document.getElementById('sync'+k)
  const action=el('Action'), cancel=el('Cancel'), logout=el('Logout')
  const messages={
    recovered:['已打开云端账本','云端记录已读取。原本机离线账本未改动。'],
    cloudEmpty:['云端账本暂无记录','已登录，之后可以在这个云端账本记账。'],
    localReview:['仍在使用本机离线账本','这次未能打开云端账本。可以登录重试。'],
    loginLocalUnreadable:['暂时无法读取本机账本','原记录未改动。请不要卸载或清除应用数据。'],
    cloudAreaUnavailable:['暂时无法打开云端账本','本机记录未改动。请登录重试。'],
    cloudAreaSwitching:['正在切换账本','请稍候。'],
    cloudAreaOfferExpired:['登录尚未完成','可以登录重试。本机记录未改动。'],
    cloudAreaRecoveryUnconfirmed:['未能打开云端账本','仍在使用本机离线账本。请检查网络后登录重试。'],
    cloudAreaSwitchFailed:['未切换账本','当前账本没有切换。请稍后重试。'],
    cloudAreaActivationPending:['正在读取云端账本','尚未打开云端账本。'],
    loginLocalChanged:['本机账本已变化','没有打开云端账本。请登录重试。'],
    loginWindowUnavailable:['未能打开登录窗口','请点「登录」重试。'],
    loginBusy:['正在登录','请先完成或关闭登录窗口。'],
    loginOpening:['正在登录','请在登录窗口继续。'],
    loggingOut:['正在退出账号','退出确认后返回本机离线账本。'],
    legacyPreviewPresent:['登录尚未完成','未打开云端账本，请登录重试。'],
    legacyPreviewEmpty:['登录尚未完成','未打开云端账本，请登录重试。'],
    legacyPreviewNoRecords:['登录尚未完成','未打开云端账本，请登录重试。'],
    legacyPreviewUnknown:['登录未完成','未打开云端账本，请检查网络后重试。'],
    legacyPreviewSessionUnknown:['登录未完成','这次没有切换账本。若担心临时会话，可在已登录设备查看。'],
    localBoundReauthenticate:['请重新登录','登录会话未能安全保存。当前账本未被覆盖。'],
    readOnly:['已打开云端账本','联网时自动同步这个账号的记录。'],
    logoutNeedsReview:['已退出 · 本机清理待核','云端已确认撤销会话。本机已阻止自动登录，但未能完成全部清理。'],
    logoutPersistenceUnknown:['退出未确认','当前会话已停止，但未能确认重开后不会自动登录，也未确认云端撤销。请在其他设备核对并撤销这台设备。'],
    logoutRemoteOnly:['云端已撤销 · 本机清理待核','云端已确认撤销；未能确认本机退出状态已保存。'],
    noConflict:['核对完成','未发现待处理冲突。本次没有同步账本。'],
    disabled:['仅本机','这个构建未接入账号服务。本机记录、照片和备份仍可正常使用。'],
    off:['未登录','可以继续在本机记录。登录后再核对云端。'],
    fixtureSignedOut:['已退出登录','已确认本机不能自动恢复会话，云端会话也已撤销。'],
    fixtureLogoutUnknown:['退出状态未核验','未能核对退出结果。本机记录保留，请重新核对。'],
    registered:['注册成功','请登录后同步。注册时没有上传记录。'],
    taken:['账号已存在','已注册过，请直接登录。'],
    badInvite:['邀请码无效','请核对邀请码，再试一次。'],
    invalidRegistration:['注册未完成','请检查邀请码和密码。密码至少 8 个字符。'],
    localLogout:['本机已退出','暂时无法确认云端撤销。请在其他设备的「已登录设备」里核对。'],
    pending:['待同步','手机已保存。恢复连接后打开 Lean 会继续同步。'],
    held:['部分删除待同步','删除和取消常吃已保存在手机上，云端仍保留原记录。其他改动可继续自动同步。'],
    dayConflict:['同日体重冲突','同一天只能保留一条体重。尚未提交，请重新核对，选择接受云端记录；同步前手机会保留快照。'],
    synced:['已同步','同一账号的记录自动同步。照片只保存在拍摄或导入它的设备上。'],
    checking:['正在核对','正在对比手机与云端记录。你可以继续记账。'],
    sending:['正在同步','手机上的修改会先保存到本地。'],
    lagging:['等待云端更新','已收到更新通知，正在等云端提供对应的账本版本。'],
    preview:['有冲突','请逐项选择要保留的版本。选好前不会覆盖任一端。'],
    review:['待核对','同步已暂停。请重新核对记录再继续。'],
    conflict:['需核对','发现不支持的记录或字段。两端均未覆盖。请核对后重新同步。'],
    snapshotReview:['账本需核对','云端拒绝了这次更新。手机未同步的记录仍保留，请先核对两端账本。'],
    deleteUnsupported:['云端不支持同步删除','本次更新未提交。手机记录仍保留，云端原记录未删除。'],
    putConflict:['更新需核对','无法确认云端拒绝更新的原因。手机记录仍保留，不会自动重试。'],
    wrongAccount:['账号不符','这本账绑定的是另一个账号。请用原账号登录；本机记录未改动。'],
    limited:['稍后重试','请求过于频繁，请稍后再试。'],
    rejected:['登录失败','请核对登录信息后重试。'],
    revoked:['登录已失效','请用原账号重新登录。记录仍保存在手机上。'],
    offline:['离线 · 未核验','本机记录已保留。现在无法核验云端，不代表云端没有记录。'],
    changed:['待核对','云端版本异常，已暂停同步。请稍后重新核对。'],
    locked:['暂不合并','请先保存当前编辑，或完成本地记录恢复。'],
    stale:['待同步','记录刚刚发生变化，请重新核对最新内容。'],
    error:['同步暂停','未能确认同步结果。请检查手机存储空间，稍后重新核对。'],
    checkpoint:['待核对','手机记录已保存，未能保存同步进度。请重新核对。']
  }
  const rejectionCodes=['snapshotReview','deleteUnsupported','putConflict']
  let ready=false, live=false, signed=false, blocked=false, busy=false, preview=null
  messages.foregroundApplied=['云端记录已更新','本次只拉取并保存到本机，没有上传。']
  messages.foregroundReview=['云端有更新待核','目前不能安全应用此更新。本机记录和草稿已保留。']
  messages.foregroundPending=['本机有改动待核','先保留本机改动，本次没有覆盖账本。']
  let nativeStateSequence=0
  window.leanForegroundState=code=>{
    if(!readOnlyFixture||!visible||document.hidden)return
    const state={applied:'foregroundApplied',review:'foregroundReview',localPending:'foregroundPending',
      current:'readOnly',offline:'offline',wrongAccount:'wrongAccount',off:'off'}[code]
    if(!state)return
    const sequence=++nativeStateSequence, opened=run
    if(['offline','wrongAccount','off'].includes(code)){
      signed=false;show(state);return
    }
    // A native status read is local-only. It neither fetches nor authorizes a
    // ledger. A cold saved session may become verified after the first render.
    void sync.status().then(status=>{
      if(sequence!==nativeStateSequence||opened!==run||!visible||document.hidden)return
      if(status.nativeManagedSync!==true||status.available!==true){
        signed=false;fixtureCanSignOut=false;show('disabled');return
      }
      signed=status.active===true
      rememberNativeLedger(status)
      fixtureCanSignOut=status.canSignOut===true
      if(!signed){
        show(status.code==='wrongAccount'?'wrongAccount':fixtureCanSignOut?'offline':'off');return
      }
      show(code==='current'&&status.code==='cloudEmpty'?'cloudEmpty':state)
    }).catch(()=>{
      if(sequence===nativeStateSequence&&opened===run&&visible&&!document.hidden){
        signed=false;show('offline')
      }
    })
  }
  let readOnlyFixture=false, fixtureEditorKinds=new Set(), fixtureCanSignOut=false, nativeLedgerStatus=null
  let fixtureRecordEditorKinds=new Set()
  const knownRecordEditorKinds=new Set(['exercise','weight','customFood','customExercise','feedText'])
  window.leanUseFixtureRecordEditors=kind=>readOnlyFixture&&fixtureRecordEditorKinds.has(kind)
  const knownEditorKinds=new Set(['meal', 'sex', 'birthday', 'age', 'height', 'activity', 'tdeeOverride', 'deficit', 'exerciseCredit', 'proTarget', 'carbTarget', 'carbRange', 'kcalFuzz', 'kcalLow', 'targetWeight', 'weightGoal', 'resetAuto'])
  window.leanUseFixtureEditors=kind=>readOnlyFixture&&fixtureEditorKinds.has(kind)
  window.leanInReadOnlyFixture=()=>readOnlyFixture
  window.leanCanRedrawFromNative=()=>readOnlyFixture&&visible&&!preview&&!editing()&&!dirty()
  window.leanNativeSyncResult=(code,receipt)=>{
    if(!readOnlyFixture||document.hidden)return
    const text={
      REVIEW:'云端需重新核对，本次未确认同步。',
      UNCONFIRMED:'本机记录保留，云端结果未确认。',
      OUTCOME_UNKNOWN:'本机记录保留，云端结果未确认。',
      STALE:'账本已变化，请重新核对。',
      DATE:'目标日期已过，本次没有确认同步。'
    }
    if(Object.hasOwn(text,code)&&text[code])toast(text[code])
    if(['REVIEW','APPLIED_CLOUD','ALREADY_VISIBLE','BACKGROUND_RECORDS_CONFIRMED'].includes(code))
      window.leanRefreshScopedDeleteReviews?.()
  }
  function fixtureExitCode(result){
    if(result?.code==='canceled'||result?.code==='cancelled')return null
    const expected={
      off:[true,false,'fixtureSignedOut'],
      localLogout:[true,true,'localLogout'],
      logoutNeedsReview:[true,false,'logoutNeedsReview'],
      logoutPersistenceUnknown:[false,true,'logoutPersistenceUnknown'],
      logoutRemoteOnly:[false,false,'logoutRemoteOnly']
    }
    const e=Object.hasOwn(expected,result?.code)?expected[result.code]:null
    return e&&result.localRestoreBlocked===e[0]&&result.revokeUnconfirmed===e[1]?e[2]:'fixtureLogoutUnknown'
  }
  let run=0, edits=0, failures=0, timer, visible=true, verifiedView=null, verifiedFinish=false
  let viewExpiry, lastViewCode='off'
  const VIEW_TTL=60000
  // Staging opt-in only: no push route or benchmark code in the offline build.
  const realtime=typeof sync?.events==='function'
  let high=-1, applied=-1, refreshCount=0, refreshed=0, afterSave=null
  let retryAt=0,hintTime=null,due=Infinity
  let transport=0, proof=-1, fallbackTimer, attempts=0, expectedRetries=0, nextTrigger=''
  function active() {return !readOnlyFixture&&realtime&&ready&&live&&signed&&visible&&!document.hidden}
  function showTransport() {
    const line=el('Push')
    if(!line)return
    line.hidden=!active()
    const text=transport===2?'推送未连接 · 前台定时同步':
      transport===1&&proof>0&&refreshed>=proof?'实时推送已连接':
      transport===1?'已收到推送 · 正在核对':'正在连接，等待推送'
    if(line.textContent!==text)line.textContent=text
  }
  function quietTransport() {
    clearTimeout(fallbackTimer);fallbackTimer=undefined;attempts=0;transport=0;proof=-1
    showTransport()
  }
  function fallback() {
    if(!active()||transport!==2||fallbackTimer!==undefined)return
    const delay=Math.min(120000,30000*2**Math.min(2,attempts++))+Math.floor(Math.random()*2000)
    fallbackTimer=setTimeout(()=>{
      fallbackTimer=undefined
      if(!active()||transport!==2)return
      if(!blocked&&!preview){nextTrigger='fallback';++refreshCount;instant()}
      fallback()
    },delay)
  }
  window.leanSyncTransport=(status)=>{
    if(!active()||![0,1,2].includes(status))return
    transport=status
    proof=-1
    if(status===2) fallback()
    else if(status===0){clearTimeout(fallbackTimer);fallbackTimer=undefined;attempts=0}
    else {
      // Real heartbeat/event was seen. Only claim realtime after catch-up GET.
      // If prior fallback exists, it remains armed until the authoritative read.
      clearTimeout(fallbackTimer);fallbackTimer=undefined
      proof=++refreshCount;nextTrigger='reconnect';retryAt=0;instant()
    }
    showTransport()
  }
  const now=()=>performance.now()
  const wanted=()=>high>applied || refreshCount>refreshed || !!afterSave
  function instant() {
    if(!realtime || !wanted() || busy || blocked || preview) return
    // Coalesce a foreground hint within one turn, not a fixed display frame.
    // Real retry deadlines and edit/visibility checks remain in force.
    schedule(Math.max(0,retryAt-now()))
  }
  // Stage instrumentation only; no record/account identifiers, remote telemetry,
  // cross-device clock assumptions or text. Optional inert test listener.
  const metric=(phase,revision,ms)=>{
    if(!realtime || !Number.isFinite(ms) || ms<0)return
    if(typeof window.leanRealtimeMeasure==='function')window.leanRealtimeMeasure(phase,revision,ms)
  }
  const choices=el('Choices'), apply=el('Apply'), saveDraft=el('SaveDraft')
  const draftStatus=el('DraftStatus'), progress=el('Progress'), conflictNote=el('ConflictNote')
  const draftKey='lean.sync.conflict-drafts.v1'
  const scopeShape=/^[A-Za-z0-9_-]{43}$/, digestShape=/^[a-f0-9]{64}$/
  const draftChoice=v=>v==='local'||v==='remote'
  const evidence=c=>c.evidence && digestShape.test(c.evidence.record) && digestShape.test(c.evidence.fingerprint) ? c.evidence:null
  let rendered=null
  const transient=new Map()
  function memory(j){
    const scope=j.data.scope
    if(!scopeShape.test(scope))return null
    if(!transient.has(scope)){
      if(transient.size>=8)transient.delete(transient.keys().next().value)
      transient.set(scope,new Map())
    }
    return transient.get(scope)
  }
  function drafts(){
    try {
      const text=localStorage.getItem(draftKey)
      if(!text)return {version:1,owners:{}}
      if(text.length>128*1024)return null
      const d=JSON.parse(text)
      if(!d||d.version!==1||!d.owners||Array.isArray(d.owners)||typeof d.owners!=='object')return null
      return d
    }catch{return null}
  }
  function mutateDraft(j,edit){
    if(!scopeShape.test(j.data.scope))return false
    const d=drafts()
    if(!d)return false
    const owner=d.owners[j.data.scope]
    const current=owner&&typeof owner==='object'&&!Array.isArray(owner)?owner:{}
    d.owners[j.data.scope]=current
    edit(current)
    if(!Object.keys(current).length)delete d.owners[j.data.scope]
    const all=Object.keys(d.owners)
    if(all.length>8){
      for(const key of all)if(key!==j.data.scope&&Object.keys(d.owners).length>8)delete d.owners[key]
    }
    if(Object.keys(current).length>350)return false
    try {
      if(!Object.keys(d.owners).length){localStorage.removeItem(draftKey);return true}
      const text=JSON.stringify(d)
      if(text.length>128*1024)return false
      localStorage.setItem(draftKey,text)
      return true
    }catch{return false}
  }
  function resumeChoices(j){
    if(!scopeShape.test(j.data.scope))return 0
    const owner=drafts()?.owners[j.data.scope]||{}
    const memo=memory(j)
    let count=0
    const outdated=[]
    for(const issue of j.plan.conflicts){
      const e=evidence(issue)
      if(!e)continue
      const local=memo.get(e.record),saved=owner[e.record]
      if(local&&local.fingerprint!==e.fingerprint)memo.delete(e.record)
      if(saved&&saved.fingerprint!==e.fingerprint)outdated.push(e.record)
      const match=[local,saved].find(v=>v?.fingerprint===e.fingerprint&&draftChoice(v.side))
      if(match){j.choices[issue.key]=match.side;++count}
    }
    if(outdated.length)mutateDraft(j,current=>{for(const n of outdated)delete current[n]})
    return count
  }
  function recordDraft(j){
    return mutateDraft(j,current=>{
      for(const c of j.plan.conflicts){
        const e=evidence(c),side=j.choices[c.key]
        if(e&&draftChoice(side))current[e.record]={fingerprint:e.fingerprint,side}
      }
    })
  }
  function forgetApplied(j){
    const memo=memory(j)
    for(const c of j.plan.conflicts){
      const e=evidence(c)
      if(e&&memo?.get(e.record)?.fingerprint===e.fingerprint)memo.delete(e.record)
    }
    mutateDraft(j,current=>{
      for(const c of j.plan.conflicts){
        const e=evidence(c)
        if(e&&current[e.record]?.fingerprint===e.fingerprint)delete current[e.record]
      }
    })
  }
  window.leanSyncBeforeRestore=()=>{
    try {
      // The unchanged 1.5.18 native bridge has no restore epoch. Drop this
      // generation before entering its sole explicit restore/import command.
      localStorage.removeItem(draftKey)
      if(localStorage.getItem(draftKey)!==null)return false
    }catch{return false}
    transient.clear()
    invalidate();return true
  }
  const node=(tag,cls,text)=>{
    const n=document.createElement(tag)
    if(cls)n.className=cls
    if(text!==undefined)n.textContent=text
    return n
  }
  function updateProgress(j){
    const n=j.plan.conflicts.filter(c=>draftChoice(j.choices[c.key])).length
    progress.textContent='已选 '+n+' / '+j.plan.conflicts.length
    apply.disabled=busy||n!==j.plan.conflicts.length
    const eligible=j.plan.conflicts.filter(c=>evidence(c)&&scopeShape.test(j.data.scope)&&draftChoice(j.choices[c.key])).length
    saveDraft.textContent='保存选择（'+eligible+' 项）'
    saveDraft.disabled=busy||eligible===0
    return n
  }
  function fields(parent,rows,side){
    const detail=node('span','sync-fields')
    for(const row of rows){
      const part=node('span','sync-field')
      if(row.label)part.append(node('span','sync-field-label',row.label))
      part.append(node('span','sync-field-value',row[side]))
      detail.append(part)
    }
    parent.append(detail)
  }
  function renderChoices(j) {
    for(const issue of j.plan.conflicts) {
      const pair=node('fieldset','sync-pair')
      pair.append(node('legend','',issue.label||'同一条记录的不同版本'))
      const comparison=node('div','sync-choice-grid')
      comparison.setAttribute('role','radiogroup');comparison.setAttribute('aria-label','保留版本')
      const rows=issue.fields?.length?issue.fields:[
        {label:'',local:String(issue.local),remote:String(issue.remote),different:true}]
      const delta=rows.filter(row=>row.different),same=rows.filter(row=>!row.different)
      const buttons=[]
      for(const side of ['local','remote']) {
        const button=node('button','sync-choice')
        button.type='button'
        button.setAttribute('role','radio')
        button.dataset.choice=side
        const header=node('span','sync-choice-header')
        const mark=node('span','sync-choice-selected','✓ 已选')
        header.append(node('strong','',side==='local'?'这台手机':'云端'),mark)
        button.append(header)
        fields(button,delta,side)
        buttons.push({button,mark,side})
        button.onclick=()=>{
          if(preview!==j||!stable(j)){
            draftStatus.textContent='记录刚刚改变。请先保存编辑，再重新核对。'
            return
          }
          j.choices[issue.key]=side
          paint()
          updateProgress(j)
          const e=evidence(issue),memo=memory(j)
          if(e&&memo){
            memo.set(e.record,{fingerprint:e.fingerprint,side})
            draftStatus.textContent='选择尚未保存。账本未同步。'
          }else draftStatus.textContent='此项只能在本轮保留，重新核对后需要再选。'
        }
        button.onkeydown=event=>{
          if(!['ArrowLeft','ArrowUp','ArrowRight','ArrowDown'].includes(event.key))return
          event.preventDefault()
          const other=buttons.find(b=>b.side!==side).button
          other.focus();other.click()
        }
        comparison.append(button)
      }
      const paint=()=>{
        for(const {button,mark,side} of buttons){
          const on=j.choices[issue.key]===side
          button.setAttribute('aria-checked',String(on))
          button.tabIndex=on||(!draftChoice(j.choices[issue.key])&&side==='local')?0:-1
          mark.hidden=!on
        }
      }
      paint()
      pair.append(comparison)
      if(same.length){
        const details=node('details','sync-unchanged')
        details.append(node('summary','','未变字段（'+same.length+'）'))
        const grid=node('div','sync-unchanged-grid')
        fields(grid,same,'local');fields(grid,same,'remote')
        details.append(grid);pair.append(details)
      }
      choices.append(pair)
    }
  }
  const dirty=()=>$('saveText').classList.contains('err') || $('saveText').textContent==='保存中…'
  const onScreen=e=>e&&e.getClientRects().length>0&&getComputedStyle(e).visibility!=='hidden'
  const editing=()=>!bootOk || inspecting || restoring || window.lean.reloaded ||
    [...document.querySelectorAll('.modal.on,dialog[open],#restoreModal.on,#view-weight.active #goalForm:not([hidden])')].some(onScreen) ||
    (!!document.activeElement?.matches('input,textarea,[contenteditable]') && !!onScreen(document.activeElement))
  const stable=j=>j.run===run && j.edits===edits && visible && !document.hidden && !editing() && !dirty()
  const plain=x=>x!==null && typeof x==='object' && !Array.isArray(x)
  const ledgerId=/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i
  function provedFoodMovementEmpty(doc){
    return plain(doc)&&doc.version===3&&Array.isArray(doc.meals)&&doc.meals.length===0&&
      Array.isArray(doc.exercises)&&doc.exercises.length===0
  }
  function recordVerifiedView(d){
    resetVerifiedView()
    if(!scopeShape.test(d.scope)||!Number.isSafeInteger(d.revision)||d.revision<0||!plain(d.remote))return
    verifiedView={scope:d.scope,revision:d.revision,empty:provedFoodMovementEmpty(d.remote),
      expires:now()+VIEW_TTL,stale:false}
    const proof=verifiedView
    viewExpiry=setTimeout(()=>{if(verifiedView===proof)markViewStale()},VIEW_TTL)
  }
  function resetVerifiedView(){
    clearTimeout(viewExpiry)
    verifiedView=null;verifiedFinish=false
  }
  function freshEvidence(){
    return verifiedView&&!verifiedView.stale&&now()<verifiedView.expires&&visible&&!document.hidden&&
      navigator.onLine!==false&&high<=verifiedView.revision
  }
  function markViewStale(){
    if(!verifiedView||verifiedView.stale)return
    verifiedView.stale=true
    show(lastViewCode)
  }
  const unknownIdentity=['off','disabled','offline','revoked','wrongAccount','rejected','localLogout','logoutNeedsReview','logoutPersistenceUnknown','logoutRemoteOnly','error']
  function stableRows(doc,table) {
    if(!plain(doc)||!Array.isArray(doc[table]))return null
    const ids=new Set()
    for(const row of doc[table]){
      if(!plain(row)||typeof row.id!=='string'||row.id.length!==36||!ledgerId.test(row.id))return null
      const id=row.id.toLowerCase()
      if(ids.has(id))return null
      ids.add(id)
    }
    return ids
  }
  function possibleLocalAdditions(j){
    // The existing native plan removes the verified union of tombstones from
    // these projections, and refuses ambiguous holds. Count only the subset
    // with an intact confirmed base and no pending/hidden/repair evidence.
    const d=j.data
    if(j.plan.ok||j.run!==run||j.edits!==edits||!freshEvidence()||
        verifiedView.scope!==d.scope||verifiedView.revision!==d.revision||
        !plain(d.base)||d.pending!=null||d.repairMarkers!==false||
        !Array.isArray(d.hidden)||d.hidden.length||
        !Array.isArray(d.deletionConflicts)||d.deletionConflicts.length)return null
    let certain=0
    for(const table of ['meals','exercises']){
      const b=stableRows(d.base,table),l=stableRows(d.local,table),r=stableRows(d.remote,table)
      if(!b||!l||!r)continue
      for(const row of j.input[table]||[]){
        if(typeof row.id!=='string')continue
        const id=row.id.toLowerCase()
        if(l.has(id)&&!b.has(id)&&!r.has(id))++certain
      }
    }
    return certain||null
  }
  // Presentation only. Native owns the selected ledger and any account identity.
  function rememberNativeLedger(value){
    nativeLedgerStatus=value&&typeof value==='object'?value:null
  }
  const accountDisplayName=value=>typeof value==='string'&&/^[A-Za-z0-9_-]{1,64}$/.test(value)?value:''
  function ledgerUI(code,hasReview,fresh){
    let area
    try{area=sync?.cloudAreaInfo?.()}catch{}
    const info=nativeLedgerStatus||{}
    const source=area||info
    const mode=source.ledgerMode==='cloud'||(source.ledgerMode!=='guest'&&source.cloud===true&&source.ready===true)?'cloud':'guest'
    const pull=info.pullState||source.pullState
    const unavailable=!!source.selectionNeedsReview
    const isCloud=mode==='cloud', authentic=isCloud&&signed&&pull!=='pulling'&&pull!=='failed'
    const name=isCloud&&!unavailable&&!['wrongAccount','revoked','off'].includes(code)?accountDisplayName(info.accountName||source.accountName):''
    const quick=authentic?(window.leanQuickReviewRows?.()||[]):[]
    const typed=authentic&&readOnlyFixture&&visible&&!document.hidden?
      (window.leanScopedDeleteReviewRows?.()||[]):[]
    const actual=hasReview||quick.length>0||typed.length>0||
      (authentic&&info.conflictState==='confirmed'&&info.conflictSameAccount===true)
    const unknown=!authentic||['offline','wrongAccount','error','revoked','changed','foregroundReview','foregroundPending','review'].includes(code)||info.conflictState==='unknown'||(info.conflictState==='confirmed'&&info.conflictSameAccount!==true)
    const verifiedClean=authentic&&!actual&&!unknown&&(info.conflictState==='clear'||['readOnly','cloudEmpty','synced','foregroundApplied','noConflict'].includes(code))
    const readyToLogin=live&&!busy&&!unavailable&&(!isCloud||(!signed&&['revoked','wrongAccount','localBoundReauthenticate','rejected','off'].includes(code)))
    const canLeave=isCloud&&(signed||fixtureCanSignOut)
    const pending=pull==='pulling'&&!authentic
    const now=isCloud?'云端账本':'本机离线账本'
    document.getElementById('myCloudAreaLabel').hidden=false
    document.getElementById('myCloudAreaLabel').textContent='当前：'+now
    el('CloudMode').dataset.selected=String(isCloud)
    el('LocalMode').dataset.selected=String(!isCloud)
    el('CloudCurrent').hidden=!isCloud;el('LocalCurrent').hidden=isCloud
    el('AccountName').hidden=!name;el('AccountName').textContent=name?'账号：'+name:''
    el('LocalDescription').textContent=isCloud?'退出账号后返回本机离线账本，原本机记录仍保留。':'记录只保存在这台手机上，不参与云同步。'
    el('UseLocal').hidden=isCloud;el('UseLocal').disabled=busy
    el('CloudDescription').textContent=pending?'正在读取云端记录。当前账本不会被覆盖。':
      !isCloud&&source.reauthenticate?'请重新登录原账号继续核对未同步的修改。现在新增的记录仅保存在独立的本机离线账本。':
      isCloud?(pull==='offline'||code==='offline'?'离线时可查看已保存在手机上的云端记录。':
      pull==='failed'?'本次连接未完成。上次保存在手机上的记录仍可查看。':'联网时自动同步这个账号的记录。'):
      live?'登录后，自动读取这个账号的云端记录。':'暂不能连接云端，仍可使用本机离线账本。'
    action.hidden=!readyToLogin||pending
    action.disabled=busy
    action.textContent='登录'
    const retry=el('CloudRetry')
    retry.hidden=!(isCloud&&!busy&&live&&typeof sync?.read==='function'&&
      (pull==='failed'||pull==='offline'||['offline','error','foregroundReview'].includes(code))&&!readyToLogin&&(signed||fixtureCanSignOut))
    retry.disabled=busy
    el('Security').hidden=!(authentic&&!busy&&info.securityAvailable!==false&&typeof sync?.security==='function')
    logout.hidden=!canLeave
    logout.disabled=busy
    const conflictLogin=el('ConflictLogin')
    conflictLogin.hidden=!readyToLogin||pending
    conflictLogin.disabled=busy
    el('ConflictMenuHint').textContent=actual?'有同步冲突待处理':verifiedClean?'没有待处理的同步冲突':!isCloud?'登录后才能查看':'同步冲突状态待核对'
    return {isCloud,actual,verifiedClean,unknown,pending,now,name,canLeave,unavailable,quick,typed}
  }
  el('UseLocal').onclick=event=>{
    if(!event.isTrusted||el('UseLocal').hidden||el('UseLocal').disabled)return
    if(typeof window.activateView==='function')window.activateView('today')
    document.querySelector('.nav [data-view=today]')?.focus({preventScroll:true})
  }
  el('CloudRetry').onclick=event=>{
    if(event.isTrusted&&!busy&&!el('CloudRetry').hidden)void accountAction('read')
  }
  el('ConflictLogin').onclick=event=>{
    if(event.isTrusted&&!busy&&!el('ConflictLogin').hidden)void accountAction('login')
  }
  function show(code) {
    lastViewCode=code
    if(unknownIdentity.includes(code))resetVerifiedView()
    const fresh=!!freshEvidence()
    const review=signed&&preview&&verifiedView?preview:null
    const mode=ledgerUI(code,!!(review&&fresh),fresh)
    const [title,note]=messages[code]||messages.error
    const quiet=['off','disabled','readOnly','recovered','synced','noConflict'].includes(code)&&!mode.unavailable
    el('Identity').textContent='选择账本'
    el('Status').textContent='当前：'+mode.now
    el('MenuState').textContent=mode.now
    el('Note').hidden=quiet&&!mode.pending
    el('Note').textContent=mode.unavailable?'账本状态需核对。原记录未改动。':
      mode.pending?'正在读取云端记录，请稍候。':title+'。'+note
    const cloud=el('CloudState')
    cloud.hidden=!(mode.isCloud&&(code==='cloudEmpty'||(fresh&&verifiedView.empty)))
    cloud.textContent=cloud.hidden?'':'这个云端账本还没有记录。'
    conflictNote.textContent=review?(fresh?'选择要保留的版本。保存进度不会同步账本。':
      '这是先前核对的差异。应用前请重新核对。'):
      mode.typed.length?'这些删除需要逐条核对。不处理它们也不影响其他记录同步。':
      mode.actual?'同一账号的记录有差异，已暂停对应改动的同步。请重新核对。':
      !mode.isCloud?'登录云端账本后，可以查看同一账号的同步冲突。':
      mode.verifiedClean?'没有待处理的同步冲突。':
      '当前未能核对同步冲突。已有记录未改动。'
    let quick=document.getElementById('syncQuickReviews')
    if(!quick){
      quick=document.createElement('div');quick.id='syncQuickReviews'
      conflictNote.after(quick)
    }
    quick.replaceChildren()
    if(mode.quick.length){
      for(const row of mode.quick){
        const action=document.createElement('button')
        action.type='button';action.className='ghost-btn'
        action.textContent=row.date+' · '+row.name+'  核对份数 ›'
        action.style.cssText='display:block;max-width:100%;white-space:normal;overflow-wrap:anywhere;margin:7px 0;text-align:left'
        action.onclick=event=>window.leanOpenQuickReview?.(event,row)
        quick.append(action)
      }
    }
    let typed=document.getElementById('syncScopedDeleteReviews')
    if(!typed){
      typed=document.createElement('div');typed.id='syncScopedDeleteReviews'
      typed.setAttribute('aria-label','待核对的删除')
      quick.after(typed)
    }
    typed.replaceChildren();typed.hidden=mode.typed.length===0
    for(const row of mode.typed){
      const button=document.createElement('button')
      button.type='button';button.className='ghost-btn'
      const kind={exercises:'运动',weights:'体重',customFoods:'自建食物'}[row.table]
      button.textContent=[kind,row.date,row.label].filter(Boolean).join(' · ')+'　核对删除 ›'
      button.style.cssText='display:block;max-width:100%;white-space:normal;overflow-wrap:anywhere;margin:7px 0;text-align:left'
      button.onclick=event=>window.leanOpenScopedDeleteReview?.(event,row)
      typed.append(button)
    }
    const my=k=>document.getElementById('my'+k)
    my('AccountIdentity').textContent=mode.name||'账号与账本'
    my('AccountStatus').textContent=mode.now
    const ordinary=review?new Set(review.plan.conflicts.map(c=>c.key)).size:
      mode.actual&&Number.isSafeInteger(nativeLedgerStatus?.conflictCount)&&nativeLedgerStatus.conflictCount>0?
        nativeLedgerStatus.conflictCount:0
    const count=Math.max(ordinary,mode.quick.length+mode.typed.length)
    my('ConflictLink').hidden=el('ConflictLink').hidden=!mode.actual
    my('ConflictCount').textContent=el('AccountConflictCount').textContent=!mode.actual?'':count?count+' 处待处理':'有记录待核对'
    const totals=el('ConflictTotals')
    totals.hidden=!(review&&fresh)
    const unuploaded=review&&fresh?possibleLocalAdditions(review):null
    totals.textContent=totals.hidden?'':count+' 处冲突，'+
      (unuploaded===null?'本机新增未上传数量待核。':'至少 '+unuploaded+' 条本机新增尚未上传（仅计饮食和运动）。')
    choices.hidden=progress.hidden=apply.hidden=saveDraft.hidden=!(review&&fresh)
    draftStatus.hidden=!(review&&fresh)
    if(rendered!==(fresh?review:null)){
      choices.replaceChildren();rendered=fresh?review:null
      draftStatus.textContent=''
      if(rendered){
        renderChoices(review)
        if(review.restored)draftStatus.textContent='已保留 '+review.restored+' 项相同差异的选择。'
      }
    }
    if(review&&fresh)updateProgress(review)
    cancel.hidden=!(mode.isCloud&&!busy&&(mode.actual||mode.unknown)&&(signed||fixtureCanSignOut))
    cancel.disabled=busy
    showTransport()
  }
  window.leanRefreshScopedDeleteReviews=()=>{
    if(ready&&readOnlyFixture&&visible&&!document.hidden)show(lastViewCode)
  }
  function schedule(ms) {
    if(!readOnlyFixture && ready && live && signed && visible && !document.hidden && !blocked && !preview) {
      const at=now()+Math.max(0,ms)
      if(realtime && at>=due)return // window begins with the first hint, never starve frequent saves
      clearTimeout(timer);due=at
      const fire=()=>{
        if(due!==at)return
        due=Infinity;start(true)
      }
      // saveData notifies synchronously after native commit, before saveNow
      // clears 'saving'. Wait until its continuation ran; never race this CAS.
      if(ms===0 && realtime && !afterSave && !dirty() && !editing())Promise.resolve().then(fire)
      else timer=setTimeout(fire,Math.max(0,ms))
    }
  }
  async function refresh(id,initial=false) {
    const s=await sync.status()
    if(id!==run) return false
    live=!!s.available && !!core
    readOnlyFixture=s.nativeManagedSync===true && live
    rememberNativeLedger(s)
    fixtureEditorKinds=new Set(readOnlyFixture&&s.nativeEditors===true&&Array.isArray(s.nativeEditorKinds)?
      s.nativeEditorKinds.filter(kind=>knownEditorKinds.has(kind)):[])
    const exerciseEditorWasReady=fixtureRecordEditorKinds.has('exercise')
    fixtureRecordEditorKinds=new Set(readOnlyFixture&&Array.isArray(s.recordEditorKinds)?
      s.recordEditorKinds.filter(kind=>knownRecordEditorKinds.has(kind)):[])
    if(exerciseEditorWasReady!==fixtureRecordEditorKinds.has('exercise'))window.leanRefreshFixtureExerciseList?.()
    window.leanRefreshFixtureWeightEditor?.()
    window.leanRefreshFixtureFeedEntry?.()
    window.leanSetNativeFavoriteHeader?.(readOnlyFixture&&s.nativeFavoriteHeader===true)
    fixtureCanSignOut=readOnlyFixture&&s.canSignOut===true
    window.leanRefreshBudgetAgeEntry?.()
    signed=s.active===true && live
    if(readOnlyFixture&&visible&&!document.hidden){
      try{
        const first=sync.foregroundRendererReady()
        if(first)queueMicrotask(()=>{if(readOnlyFixture&&visible)window.leanForegroundOffer?.(first)})
      }catch{}
    }
    if(initial||!signed)resetVerifiedView()
    blocked=s.code==='review' || s.code==='locked' || rejectionCodes.includes(s.code)
    if(initial) {
      if(realtime && !signed) {high=applied=-1;refreshCount=refreshed=0;afterSave=hintTime=null;retryAt=0;quietTransport()}
      show(live?s.code:s.code==='error'?'error':'disabled')
      if(!readOnlyFixture && signed && !blocked) {
        if(realtime) {nextTrigger="foreground";++refreshCount;subscribe();instant()}
        else schedule(1200)
      }
    }
    return true
  }
  function subscribe(restart=false){
    if(active())(restart&&sync.restartEvents?sync.restartEvents():sync.events()).catch(()=>{})
  }
  async function stop(j,code) {
    if(j.run!==run) return
    busy=false; preview=null
    if(!await refresh(j.run)) return
    if(['conflict','review','error','changed','checkpoint','locked','wrongAccount','dayConflict',...rejectionCodes].includes(code)) blocked=true
    show(code)
    if(code==='synced'||code==='held') {
      failures=0;retryAt=0;expectedRetries=0
      if(proof>0&&refreshed>=proof)attempts=0
      if(realtime){subscribe();instant()}
    }
    if(!signed)quietTransport()
    if(code==='lagging') {
      const ms=Math.min(10000,300*2**Math.min(5,expectedRetries++))
      retryAt=now()+ms
      schedule(ms);return
    }
    if(['offline','stale','pending'].includes(code)) {
      const ms=code==='stale'&&realtime&&wanted()?50:Math.min(60000,1500*2**Math.min(6,failures++))
      if(realtime)retryAt=now()+ms
      schedule(ms)
    }
  }
  function invalidate(notifyNative=true) {
    ++run; busy=false; preview=null; clearTimeout(timer);due=Infinity
    if(live && notifyNative) sync.cancel()
  }
  const same=(a,b)=>core.canonical(a)===core.canonical(b)
  async function start(auto=false,attempt=0,onlyPreview=false) {
    if(readOnlyFixture || !ready || !live || busy || !visible || document.hidden || (auto && (!signed || blocked || preview))) return
    clearTimeout(timer);due=Infinity
    if(editing()) { if(auto) schedule(realtime?300:5000); else show('locked'); return }
    if(onlyPreview&&dirty())return show('locked')
    if(dirty()) { // Local CAS first; do not race a second start during save.
      busy=true
      const saved=await saveNow(true).catch(()=>false)
      busy=false
      if(!saved || editing() || !visible || document.hidden)return show('locked')
    }
    const j={run:++run,edits,attempt,force:refreshCount,target:high,upload:afterSave,signal:hintTime,
      trigger:auto?(afterSave?'save':nextTrigger||'auto'):'manual',started:now()}
    nextTrigger=''
    busy=true; preview=null
    resetVerifiedView()
    if(!auto||afterSave)show('checking')
    try {
      const d=signed?await sync.read(auto):await sync.login()
      if(j.run!==run) return
      if(d.code!=='plan') return await stop(j,d.code)
      if(j.signal)metric('hint-to-get',d.revision,now()-j.signal.time)
      metric('read-'+j.trigger,d.revision,now()-j.started)
      if(realtime&&d.revision<j.target){sync.cancel();return await stop(j,'lagging')}
      if(!stable(j)) { sync.cancel(); return await stop(j,'stale') }
      if(d.sameRevision && d.base && !same(d.remote,d.base)) {
        sync.cancel(); return await stop(j,'changed')
      }
      recordVerifiedView(d)
      // Only an exact, incremented, same-account ACK can rebase edits made
      // during a lost response. Never assume a network failure means "not sent".
      const exact=d.pending && d.revision===d.pending.revision+1 && same(d.pending.desired,d.remote)
      const base=exact ? d.pending.input : d.base || null
      // A lost ACK's input excludes local-only holds. Reinsert ONLY verified
      // unchanged held baseline rows before the three-way merge.
      if(exact && d.hidden?.length) for(const {table,id} of d.hidden) {
        const key=row=>table==='favorites'?row:table==='weights'?row.date:String(row.id)
        const original=d.remote[table].find(row=>key(row)===id)
        if(original===undefined)throw Error('missing held baseline')
        if(!base[table])base[table]=[]
        if(!base[table].some(row=>key(row)===id))base[table].push(original)
      }
      signed=true
      const options={base,local:d.local,remote:d.remote,hidden:d.hidden||[],today:todayKey(),revision:d.revision,accountId:d.scope}
      const plan=core.plan(options)
      if(!plan.ok && (!plan.conflicts.length || !plan.conflicts.every(c=>c.canChoose && c.key))) {
        sync.cancel(); return await stop(j,'conflict')
      }
      if(d.deletionConflicts?.length) {
        plan.conflicts.push(...d.deletionConflicts)
        plan.ok=false
      }
      Object.assign(j,{data:d,plan,input:core.project(d.local),options,choices:Object.create(null)})
      if(!plan.ok) { j.restored=resumeChoices(j); busy=false; preview=j; show('preview') }
      else if(onlyPreview){sync.cancel();await stop(j,'noConflict')}
      else await commit(j,false)
    } catch(_) { if(j.run===run) await stop(j,'error') }
  }
  async function commit(j,resolved) {
    if(!stable(j)) { sync.cancel(); return stop(j,'stale') }
    preview=null; busy=true
    if(j.trigger==='manual'||j.upload||resolved)show('sending')
    try {
      const {data,input}=j
      const removed={}, choices={...j.choices}
      for(const issue of data.deletionConflicts||[]) {
        removed[issue.key]=choices[issue.key]
        delete choices[issue.key]
      }
      const plan=resolved?core.plan({...j.options,choices}):j.plan
      if(!plan.ok) { sync.cancel(); return await stop(j,'conflict') }
      // A weight is compared by date; carry its server UUID on insertion
      // so a later deletion marker still addresses that row on either device.
      for(const [to,source,flag] of [[plan.local,data.remote,'needsApply'],[plan.remote,data.local,'needsPut']]) {
        const weights=new Map((source.weights||[]).map(w=>[w.date,w.id]))
        for(const row of to.weights||[]) {
          const id=weights.get(row.date)
          if(!row.id && typeof id==='string' && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(id)) {
            row.id=id; plan[flag]=true
          }
        }
      }
      if(typeof reconcileFavorites==='function')reconcileFavorites(plan.local,data.local,data.base)
      plan.needsApply=plan.needsApply||!same(plan.local,data.local)
      if(j.upload && (plan.needsPut || data.repairMarkers))metric('save-to-prepare',data.revision,now()-j.upload.time)
      const r=await sync.prepare(data.ticket,resolved,plan.needsPut || !!data.repairMarkers,plan.remote,input,removed,plan.local)
      if(j.run!==run) return
      // A failed apply always builds a fresh preview. Matching items can
      // show their saved choice, but never apply automatically.
      if(r.code==='retry') {
        if(j.attempt>=2) return await stop(j,'changed')
        if(!await refresh(j.run)) return
        busy=false
        return await start(false,j.attempt+1,resolved)
      }
      if(r.code!=='prepared') return await stop(j,r.code)
      if(j.upload && (plan.needsPut || data.repairMarkers))metric('save-to-ack',data.revision+1,now()-j.upload.time)
      if(!stable(j)) { sync.cancel(); return await stop(j,'stale') }
      // JS has no await between the edit check, native disk CAS and UI update.
      const done=sync.finish(data.ticket,plan.local,plan.needsApply)
      if(verifiedView&&(done.code==='synced'||done.code==='held')){
        verifiedFinish=true
        if(plan.needsPut||data.repairMarkers)verifiedView.empty=provedFoodMovementEmpty(plan.remote)
      }
      if((done.code==='synced'||done.code==='held'||done.code==='checkpoint') && (plan.needsApply || done.adjustedLocal)) {
        if(typeof removedWeights!=='undefined'&&!data.hidden?.some(x=>x.table==='weights'))removedWeights.clear()
        const appliedLocal=done.adjustedLocal||plan.local
        observeMyArchivedHeight(appliedLocal)
        state=migrateData(appliedLocal); foodNames=null
        if($('view-my').classList.contains('active'))renderMyMeasurements()
        // Tab activation rebuilds Weight/Stats/Settings from canonical state.
        // Do not redraw three hidden views between durable CAS and first paint.
        renderToday()
        if($('view-weight').classList.contains('active'))renderWeight()
        if($('view-stats').classList.contains('active'))renderStats()
        if($('view-settings').classList.contains('active'))renderSettings()
        if($('view-feed').classList.contains('active')) renderFeed()
        setSaveStatus('saved')
      }
      if(realtime && (done.code==='synced'||done.code==='held')) {
        if(j.upload===afterSave)afterSave=null
        refreshed=Math.max(refreshed,j.force)
        showTransport()
        applied=Math.max(applied,done.revision??data.revision)
        if(hintTime && hintTime.revision<=applied)hintTime=null
        if(j.signal && j.signal.revision<=applied) {
          metric('hint-to-view-update',applied,now()-j.signal.time)
          if(typeof requestAnimationFrame==='function')
            requestAnimationFrame(()=>requestAnimationFrame(()=>metric('hint-to-frame',applied,now()-j.signal.time)))
        }
      }
      if(resolved&&(done.code==='synced'||done.code==='held'))forgetApplied(j)
      await stop(j,done.code)
    } catch(_) { if(j.run===run) await stop(j,'error') }
  }
  const previewNavigate=source=>{
    if(!el('ConflictLink').hidden)window.leanPreviewOpenConflict?.(source)
  }
  document.getElementById('myConflictLink').onclick=()=>previewNavigate('my')
  el('ConflictLink').onclick=()=>previewNavigate('account')
  action.onclick=event=>{
    if(!event.isTrusted||busy||action.hidden)return
    void accountAction('login')
  }
  apply.onclick=()=>{
    const j=preview
    if(!j||j.plan.conflicts.some(c=>!draftChoice(j.choices[c.key])))return
    if(!stable(j)){
      draftStatus.textContent='请先完成并保存当前编辑，再应用选择。账本尚未同步。'
      return
    }
    commit(j,true)
  }
  saveDraft.onclick=()=>{
    const j=preview
    if(!j)return
    if(!stable(j)){
      draftStatus.textContent='记录已改变。请先保存编辑，再重新核对后保存选择。'
      return
    }
    const n=j.plan.conflicts.filter(c=>evidence(c)&&draftChoice(j.choices[c.key])).length
    draftStatus.textContent=recordDraft(j)?
      n?'已保存 '+n+' 项到本机。账本未同步。':'本轮选择只在当前核对中有效，账本未同步。':
      '暂时无法保存到本机。账本未同步。'
  }
  cancel.onclick=event=>{
    if(!event.isTrusted||busy||cancel.hidden)return
    if(readOnlyFixture){void accountAction('read');return}
    invalidate();start(false,0,true)
  }
  let pendingNativeLogin=-1
  async function accountAction(name) {
    invalidate()
    const token=run
    if(readOnlyFixture&&name==="login")pendingNativeLogin=token
    busy=true;show(name==='login'?'loginOpening':name==='logout'?'loggingOut':'checking')
    try {
      // Commit a pending debounce to the current origin before native can
      // publish another ledger. A failed write leaves this screen editable.
      if((name==='login'||name==='logout')&&dirty()){
        const saved=await saveNow(true)
        if(token!==run)return
        if(!saved||dirty()){busy=false;show('locked');toast('当前修改未保存，请先重试');return}
      }
      const fixture=readOnlyFixture
      const result=name==='read'?await sync.read(false):await sync[name]()
      if(token!==run) return
      busy=false
      if(!await refresh(token))return
      if(fixture&&name==='login'&&result.code==='loginCanceled'){
        await refresh(token,true);return
      }
      if(fixture&&name==='logout'){
        high=applied=-1;refreshCount=refreshed=0;afterSave=hintTime=null;retryAt=0;quietTransport()
        const code=fixtureExitCode(result)
        if(code===null)await refresh(token,true)
        else show(code)
        return
      }
      if(result.code==='devices') {
        const status=await sync.status()
        if(token===run){show(status.code);instant()}
      } else {
        if(name==='logout'){high=applied=-1;refreshCount=refreshed=0;afterSave=hintTime=null;quietTransport()}
        show(result.code)
        if(fixture&&name==='login'&&['offline','localReview','loginBusy','loginWindowUnavailable','loginLocalChanged','loginLocalUnreadable'].includes(result.code))
          toast(messages[result.code][0]+'。'+messages[result.code][1])
      }
    }catch(_) {if(token===run){busy=false;show('error')}}
    finally{if(pendingNativeLogin===token)pendingNativeLogin=-1}
  }
  logout.onclick=event=>{
    if(!event.isTrusted||busy||logout.hidden)return
    void accountAction('logout')
  }
  el('Security').onclick=async event=>{
    if(!event.isTrusted||el('Security').hidden||editing()||preview||busy)return
    try{
      const result=await sync.security()
      const why={busy:'请先关闭当前账号操作。',needsVerification:'请联网重新核验本机会话，或先退出账号。',
        disabled:'此版本暂未开通账号安全操作。本机记录仍保留。'}[result.code]
      if(why){el('Note').textContent=why;el('Note').hidden=false}
    }catch(_){show('error')}
  }


  window.leanNativeLoginStatus=code=>{
    if(!ready||!readOnlyFixture||!Object.prototype.hasOwnProperty.call(messages,code))return
    show(code)
  }
  window.leanSyncReady=()=>{
    if(!sync || !core) return show('disabled')
    ready=true; refresh(++run,true).catch(()=>show('error'))
  }
  window.leanSyncFast=()=>active()&&!blocked&&!preview&&
    !$('saveText').classList.contains('err')&&window.lean.canAutoSaveGoals()
  window.leanSyncSaved=()=>{
    ++edits
    if(readOnlyFixture)return
    if(realtime&&signed)afterSave={time:now()}
    if(!live) return
    if(preview) { invalidate(); blocked=false; show('pending'); schedule(500); return }
    if(!signed || busy || blocked) return
    show('pending'); if(realtime)instant();else schedule(1800)
  }
  window.leanSyncLifecycle=foreground=>{
    visible=foreground
    if(!foreground)window.leanScopedDeleteReviewInvalidate?.()
    if(!ready || !live) return
    if(readOnlyFixture&&busy&&!(pendingNativeLogin===run&&!visible))return
    // Android invalidates synchronously in onPause/onPageStarted. Hidden
    // documents should not make any calls back into a vanishing WebView.
    invalidate(visible)
    resetVerifiedView()
    if(!visible) {
      quietTransport()
      if(readOnlyFixture){
        ++nativeStateSequence;const hadSession=signed||fixtureCanSignOut
        signed=false;show(hadSession?'offline':'off')
      }else show(signed?'pending':'off')
    }
    if(visible) refresh(run,true).catch(()=>show('error'))
  }
  window.leanSyncHint=(revision,reconnect,revoked)=>{
    if(!realtime || !ready || !visible || document.hidden)return
    if(revoked){
      invalidate();signed=false;blocked=true;quietTransport();show('revoked');return
    }
    if(!signed || !Number.isSafeInteger(revision) || revision<0)return
    if(reconnect){
      if(transport!==1) {++refreshCount;retryAt=0;nextTrigger='reconnect'}
      if(!hintTime)hintTime={revision,time:now()}
    }else if(revision>Math.max(applied,high)){
      high=revision;hintTime={revision,time:now()};nextTrigger='push'
      if(verifiedView&&revision>verifiedView.revision) markViewStale()
    }else return
    instant()
  }
  document.addEventListener('visibilitychange',()=>window.leanSyncLifecycle(!document.hidden))
  window.addEventListener('offline',markViewStale)
  window.addEventListener('online',()=>{
    if(realtime && active()) {
      quietTransport();++refreshCount;retryAt=0;nextTrigger='online';subscribe(true);instant()
    }else if(!realtime) schedule(700)
  })
  document.addEventListener('focusout',()=>{if(realtime)instant()})
})()
