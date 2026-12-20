;(() => {
  'use strict'
  const $=id=>document.getElementById('sync'+id)
  const api=window.lean?.sync
  let caps={},conflict=null,conflictRoute=false,conflictResult=null,recordClear=null
  let life, session={}, edit=0, epoch=0, run=0, busy=false, ticket=null, timer, paused=false
  let direct=0,desired=0,pushRetries=0,localQueued=false,livePhase,phaseEpoch
  let refreshWanted=0,refreshApplied=0
  let inboundScanned=0,inboundAttempt=0,inboundAttemptAt=-Infinity
  let inboundMore=false,inboundTimer,inboundRetry=0,heldStimulus='',heldAt=-Infinity,heldRetry=0,laneStalled=false,laneStalledAt=-Infinity
  let inboundWake=0,inboundCoveredWake=0,inboundAttemptWake=0,busyRetry=0,manualBusyRetry=false
  // No-progress lane backoff: focus/visibility/focusout refreshes must
  // not dispatch the lane before this elapses, however often they fire.
  const laneRetryDelay=()=>inboundRetry?Math.min(30000,1000*2**Math.min(inboundRetry,5)):0
  const laneThrottled=()=>inboundRetry>0&&performance.now()-inboundAttemptAt<laneRetryDelay()
  const resetInbound=()=>{
    clearTimeout(inboundTimer);inboundMore=false;inboundRetry=0;heldStimulus='';heldAt=-Infinity;heldRetry=0;laneStalled=false;laneStalledAt=-Infinity
    inboundScanned=inboundAttempt=inboundWake=inboundCoveredWake=inboundAttemptWake=0
    inboundAttemptAt=-Infinity
  }
  // Ordinary whole-snapshot sync is gated by an open conflict / write hold,
  // but independent records must still move through the record lane.
  const laneGated=()=>!!(conflictResult||ticket||conflictRoute||session.writeBlocked)
  const phase=()=>phaseEpoch===session.epoch?livePhase:session.pushState
  function pending(){return localQueued||inboundMore||(session.recordPending||0)>0||refreshWanted>refreshApplied||desired>Math.max(session.revision??0,inboundScanned)}
  function showPush(){
    const line=$('PushState')
    const value=phase()
    line.hidden=!session.loggedIn||!session.push
    line.textContent=value==='live'?'实时推送已连接':value==='degraded'?'推送未连接 · 前台定时同步':'正在连接，等待推送'
    line.dataset.phase=value||'off'
  }
  function onSignal(v){
    if(!Number.isSafeInteger(v?.epoch)||v.epoch<(session.epoch??0))return
    if(['live','degraded','connecting'].includes(v.pushState)){
      phaseEpoch=v.epoch;livePhase=v.pushState;showPush()
    }
    if(v?.auth){
      direct=0;epoch++;run++;busy=false;paused=false;desired=0;refreshWanted=refreshApplied=0
      clearTimeout(timer);clearConflicts();resetInbound()
      api.status().then(s=>{if(s.epoch>=session.epoch){session=s;show();note('登录已失效。请重新登录，本机记录仍在。',true)}}).catch(()=>{})
      return
    }
    if(Number.isSafeInteger(v?.revision)&&v.revision>=0){
      desired=Math.max(desired,v.revision)
      if(v.revision>conflictResult?.summary?.revision)$('ConflictPage').dataset.recordReview=''
      // A notification is not a clean result for the newly observed revision.
      if(recordClear&&(v.epoch!==recordClear.epoch||v.revision>recordClear.revision)){
        recordClear=null
        conflict?.note('记录状态待核对。')
      }
    }
    if(v?.refresh===true){refreshWanted++;inboundWake++}
    if(v.direct===true&&v.epoch===session.epoch&&v.revision===desired)direct=v.revision
    // Only a real stimulus (new revision / refresh, incl. the live+refresh
    // reconnect signal) revives a stalled lane. A pushState-only signal
    // (connecting/degraded flapping) must not clear the stall or the retry
    // budgets, or flapping would defeat the no-progress backoff.
    if((Number.isSafeInteger(v?.revision)&&v.revision>=0)||v?.refresh===true){
      pushRetries=0;inboundRetry=0;laneStalled=false
    }
    notifyReady()
  }
  function note(text, warning=false) {
    $('Note').textContent=text
    $('Note').dataset.warning=warning?'yes':'no'
  }
  function clearConflicts(notice){
    recordClear=null
    ticket=null
    conflictResult=null
    $('ConflictPage').dataset.recordReview=''
    conflict?.forget(notice?{notice}:null)
  }
  function markConflictStale(){
    if(!conflictResult)return
    ticket=null
    conflictResult=null
    $('ConflictPage').dataset.recordReview=''
    conflict?.stale('本机记录已改变。请重新核对后再应用。')
  }
  function show() {
    if(recordClear&&(!session.loggedIn||session.epoch!==recordClear.epoch)){
      recordClear=null
      conflict?.note('记录状态待核对。')
    }
    window.dispatchEvent(new Event('lean-settings-context'))
    const connected=!!session.loggedIn,enabled=session.mode==='online',claim=!!session.claimId
    showPush()
    $('State').textContent=connected?(session.label||'已登录'):claim?'账本待确认':'仅本机'
    $('Hint').textContent=enabled?
      '登录后使用账号账本，退出后回到独立的离线账本。旧账本首次关联需确认，附图只存本机。':
      '可以继续使用本机账本。账号服务尚未接入，密码不会提交。'
    $('Login').hidden=true
    $('Auth').hidden=connected||claim
    $('ClaimPanel').hidden=!claim
    $('ClaimText').textContent=claim?'确认把本机账本关联到「'+session.claimLabel+'」。确认前不会上传或打开推送；原记录会先备份。':''
    $('Controls').hidden=!connected
    if(!connected)$('ConflictPage').dataset.deletePending=''
    $('Devices').hidden=!connected||!enabled
    if(!connected)hideDevices()
    $('Badge').hidden=false
    $('Capabilities').hidden=!enabled
    $('Recovery').hidden=!enabled||connected||!caps.recovery
    $('Reset').hidden=!enabled||connected||!caps.recovery
    $('Change').hidden=!enabled||!connected||!caps.changePassword
    document.querySelectorAll('.lean-account button,.lean-account input').forEach(el=>{el.disabled=(!enabled||busy)&&el!==$('Logout')})
    $('Badge').textContent=connected?($('Badge').textContent==='同步状态'?'已登录':$('Badge').textContent):
      claim?'同步 · 待确认':session.authExpired?'同步 · 请登录':'同步'
    $('Check').textContent=session.writeBlocked?'重新核对并同步':'立即同步'
    if(session.writeBlocked){
      $('Badge').textContent='同步 · 待核对'
      if(session.reviewMessage)note(session.reviewMessage,true)
    }
    $('Badge').setAttribute('title',session.authExpired?'登录已失效，请重新登录':$('Badge').textContent)
  }
  function hideDevices(){
    $('DevicePanel').hidden=true
    $('DeviceRows').replaceChildren()
    $('Devices').textContent='登录设备'
    $('Devices').setAttribute('aria-expanded','false')
  }
  async function devices(id){
    if(busy||!session.loggedIn)return
    if(!id&&!$('DevicePanel').hidden){hideDevices();if(!receiveReady()&&session.push&&!paused&&pending())schedule(0);return}
    const seq=++run
    busy=true
    show()
    try{
      if(id){
        const revoke=await api.revokeDevice(id)
        if(seq!==run)return
        if(!revoke.ok){session=revoke;hideDevices();note(revoke.message||'未能移除设备。',true);return}
        note('已移除这台设备的登录权限。')
      }
      const result=await api.sessions()
      if(seq!==run)return
      session=result
      hideDevices()
      if(!result.ok){note(result.message||'无法获取设备列表。',true);return}
      for(const device of result.devices){
        const row=document.createElement('div'),info=document.createElement('div')
        const name=document.createElement('strong'),seen=document.createElement('small')
        row.className='sync-device'
        name.textContent=(device.device_name||'未命名设备')+(device.current?' · 当前设备':'')
        const last=device.last_seen_at||device.created_at
        seen.textContent=(device.last_seen_at?'最近使用：':'登录时间：')+new Date(last).toLocaleString('zh-CN',{hour12:false})
        info.append(name,seen);row.append(info)
        if(!device.current){
          const btn=document.createElement('button')
          btn.type='button';btn.className='ghost-btn';btn.textContent='移除设备'
          btn.onclick=()=>{
            if(btn.dataset.confirm==='yes'){devices(device.session_id);return}
            btn.dataset.confirm='yes';btn.textContent='确认移除'
            setTimeout(()=>{btn.dataset.confirm='';btn.textContent='移除设备'},5000)
          }
          row.append(btn)
        }
        $('DeviceRows').append(row)
      }
      $('DevicePanel').hidden=false
      $('Devices').textContent='收起设备'
      $('Devices').setAttribute('aria-expanded','true')
    }catch{if(seq===run){hideDevices();note('暂时无法管理设备。',true)}}
    finally{if(seq===run){busy=false;show();if(pending()||session.writeBlocked)schedule(0)}}
  }
  function renderConflicts(result){
    recordClear=null
    ticket=result.id||null
    conflictResult=result
    // A row label is only evidence of a verified blocked record plan, not a
    // guess made from auth, connectivity, a badge, or an empty cloud response.
    const {summary,items}=result
    const scopedAligned=summary?.scopedAligned===true&&summary.conflicts===0&&!items?.length
    $('ConflictPage').dataset.recordReview=!scopedAligned&&Number.isSafeInteger(summary?.revision)&&summary?.blocked
      ?summary.conflicts>0&&items?.length?'conflict':'review':''
    $('Badge').textContent=scopedAligned?'本机已对齐 · 未上传':'同步 · 待核对'
    note(scopedAligned?summary.notice:'请在设置 → 同步冲突查看。',!scopedAligned)
    conflict?.render(result)
  }
  // Dispatch only external clean signals and successful saves immediately.
  // Never recurse from a failure/retry; preserve the ordinary backoff there.
  function laneStalledNow(){
    // Stall is bounded: after 5 minutes the 30s refresh tick may retry
    // once more (covers permanently-degraded push with no SSE stimulus),
    // still far from an unbounded poll.
    if(laneStalled&&performance.now()-laneStalledAt>=300000){laneStalled=false;inboundRetry=0}
    return laneStalled
  }
  function receiveReady() {
    if(laneStalledNow()||!laneGated()||!session.loggedIn||!session.push||busy||paused||
       !life?.isSaved()||!canReplace()||!conflict?.canReceive())return false
    const revisionDue=desired>Math.max(session.revision??0,inboundScanned)
    const wakeDue=inboundWake>inboundCoveredWake
    const queueDue=(session.recordPending||0)>0
    if(!(revisionDue||wakeDue||queueDue||inboundMore)||laneThrottled()||
       !inboundMore&&desired===inboundAttempt&&inboundWake===inboundAttemptWake&&performance.now()-inboundAttemptAt<3500)return false
    void act('receive-records')
    return true
  }
  function notifyReady() {
    if(receiveReady())return
    if(!session.loggedIn||paused||busy)return
    if(!pending()){if(session.writeBlocked)schedule(0);return}
    if(session.push&&localQueued&&life.writing?.())return
    // Gated by conflict/write-hold: the lane (or one held-write recheck per
    // new stimulus) is dispatched from schedule(), never silently dropped.
    if(laneGated())return schedule(0)
    if(!session.push||!life.isSaved()||!canReplace())return schedule(0)
    void act('sync')
  }
  function schedule(delay=850) {
    clearTimeout(timer)
    if(!session.loggedIn) return
    timer=setTimeout(()=>{
      if(!session.loggedIn || paused){manualBusyRetry=false;return}
      // A manual sync that collided with the main-process mutex retries
      // as manual even with nothing pending (the ordinary schedule path
      // would drop it at the pending/lane gates below).
      if(manualBusyRetry&&!busy&&canReplace()&&life.isSaved()){
        const held=manualBusyRetry==='held';manualBusyRetry=false
        void act('sync',{manual:true,held});return
      }
      if(receiveReady())return
      // The last durable acknowledgement directly dispatches saved(). A
      // modal-close observer must not force a second flush while that write
      // is pending. A failed write leaves the visible retry state untouched.
      if(session.push&&localQueued&&life.writing?.())return
      // Blocked by busy/modal/focus/unsaved: unblocking is event-driven
      // (act finally, modal observer, focusout, saved()). Only a slow
      // safety net remains here, never a 250ms busy-wait.
      if(busy || !canReplace() || !life.isSaved())
        return schedule(session.push?30000:5000)
      if(laneGated()){
        const laneDue=!laneStalledNow()&&(inboundMore||desired>Math.max(session.revision??0,inboundScanned)||
          inboundWake>inboundCoveredWake||(session.recordPending||0)>0)
        // A held snapshot write is rechecked once per new stimulus, and
        // then on a timed backoff (30s doubling to 5min) so backend
        // recovery is picked up without any edit/SSE/manual stimulus.
        // Main still refuses to resend the held attempt itself.
        if(session.writeBlocked&&!ticket&&!conflictRoute){
          const stimulus=edit+':'+desired+':'+inboundWake
          const nowMs=performance.now()
          if(stimulus!==heldStimulus){
            heldStimulus=stimulus;heldRetry=0;heldAt=nowMs
            void act('sync',{manual:true,held:true})
            return
          }
          const wait=Math.min(300000,30000*2**heldRetry)
          if(nowMs-heldAt>=wait){
            heldRetry++;heldAt=nowMs
            void act('sync',{manual:true,held:true})
            return
          }
          if(!laneDue)return schedule(wait-(nowMs-heldAt))
        }
        if(!pending())return
        // Lane stalled after repeated no-progress passes, or fully checked
        // with only whole-snapshot work left behind the gate: wait for the
        // next stimulus (edit/SSE/route close/wake/manual), do not poll.
        if(laneStalledNow()||!laneDue)return
        // Lane due but throttled by the last attempt: wake at throttle
        // expiry. Otherwise canReceive is the blocker and its onIdle
        // callback dispatches; keep only the slow safety net.
        const elapsed=performance.now()-inboundAttemptAt
        if(laneThrottled())return schedule(laneRetryDelay()-elapsed+50)
        if(!inboundMore&&desired===inboundAttempt&&inboundWake===inboundAttemptWake&&elapsed<3500)
          return schedule(3500-elapsed+50)
        return schedule(30000)
      }
      act('sync')
    },delay)
  }
  function canReplace() {
    // A hidden/minimized window retains focus in whatever input was last
    // used; that stale focus must not block inbound sync forever. Modals
    // still block (their editing state would be overwritten), and visible
    // focus still blocks.
    const active=document.activeElement
    return !document.querySelector('.modal.on, dialog[open], .datepop.on, .lightbox[style*="block"]') &&
       (document.hidden||active?.disabled||active?.readOnly||active?.closest?.('[hidden]')||
       !active?.matches('input:not([type=radio]), select, textarea, [contenteditable=true]'))
  }
  async function act(kind,arg) {
    if(busy && kind!=='logout') return
    const manual=kind==='review'||kind==='sync'&&arg?.manual===true
    if(manual&&!arg?.held){laneStalled=false;inboundRetry=0}
    if(kind==='sync'&&session.writeBlocked&&!manual)return
    clearTimeout(timer)
    const seq=++run, revision=edit
    const actionEpoch=session.epoch,reviewEpoch=kind==='review'?actionEpoch:null
    const dirty=()=>edit!==revision
    const attemptedLocal=localQueued
    let busyError=false
    // Do not repaint the old journal just to show a transient busy badge.
    // For a clean push, paint status with the committed rows; any miss or
    // error resumes the ordinary visible progress/error state.
    const quiet=kind==='sync'&&session.push&&!attemptedLocal&&direct&&direct===desired&&
      !ticket&&!paused&&$('DevicePanel').hidden&&life.isSaved()&&canReplace()&&!document.hidden
    const showBusy=()=>{
      show()
      note('处理中…')
      $('Badge').textContent='同步中'
    }
    busy=true
    if(!quiet)showBusy()
    if(kind==='logout'){clearConflicts();resetInbound();direct=0;epoch++;desired=0;refreshWanted=refreshApplied=0;localQueued=false}
    const check=()=>{
      if(seq!==run) throw Error('本次同步已取消。')
      if(dirty()) throw Error('本机记录已改变，将重新核对。')
    }
    const send=async(name,...args)=>{
      const result=await api[name](...args)
      check()
      session=result
      if(!result.ok) throw Error(result.message || '暂时无法同步。')
      return result
    }
    const flush=async()=>{
      if(!await life.flush()) throw Error('请先保存本机记录，再重新同步。')
      check()
    }
    const switchJournal=async(action,payload)=>{
      const app=document.querySelector('.app')
      const prior=app.inert
      let switching=false
      app.inert=true
      try{
        if(!life.isSaved())await flush()
        const result=await send(action,payload)
        if(result.journalChanged){
          clearTimeout(timer);clearTimeout(inboundTimer)
          paused=true
          life.reload()
          switching=true
        }
        return result
      }finally{if(!switching)app.inert=prior}
    }
    try {
      if(kind==='logout') {const r=await switchJournal('logout');if(!r.journalChanged)note(r.notice||'已退出登录，本机记录未删除。',!!r.notice);return}
      if(kind==='cancel') {paused=true;await send('cancel');note('已暂停，下次同步会重新核对。');$('Badge').textContent='同步已暂停';return}
      paused=false
      if(kind==='declineClaim'){await send('declineClaim');note('未关联本机账本。');return}
      if(kind==='capabilities'){
        const c=await send('capabilities');caps={recovery:c.recovery,changePassword:c.changePassword}
        $('Capability').textContent=caps.recovery||caps.changePassword?'仅显示服务已经确认支持的功能。':'服务未确认支持密码恢复或修改。'
        return
      }
      if(kind==='recoveryRequest'){await send(kind,arg);note('请通过约定的私密渠道联系管理员核验身份并领取恢复码。此页面不会发送验证码。');return}
      if(kind==='recoveryReset'){await send(kind,arg);note('密码已重设，请重新登录。');return}
      if(kind==='changePassword'){const r=await send(kind,arg);note('密码已更新，当前设备保持登录，已退出其他 '+r.sessionsRevoked+' 个会话。');return}
      if(kind==='login'||kind==='claim'){
        const r=await switchJournal(kind,arg)
        if(r.journalChanged)return
        resetInbound()
        epoch++
        show()
        if(r.claimRequired||session.claimId){note('请先确认归属。未上传，也未打开推送。');return}
      }
      const runRecordLane=async()=>{
        if(!life.isSaved()||!canReplace()||!conflict?.canReceive())return
        inboundAttempt=desired
        const wakeAtStart=inboundAttemptWake=inboundWake
        inboundAttemptAt=performance.now()
        inboundMore=false
        const app=document.querySelector('.app'),prior=conflictResult
        const refreshAtStart=refreshWanted
        app.inert=true
        try{
          check()
          const result=await send('preview','inbound-records')
          const checked=Number.isSafeInteger(result.checkedRevision)
          if(checked){
            inboundScanned=Math.max(inboundScanned,result.checkedRevision)
            inboundCoveredWake=Math.max(inboundCoveredWake,wakeAtStart)
            refreshApplied=Math.max(refreshApplied,refreshAtStart)
            // Only a full scan settles the local queue; an early/uncertain
            // lane result must not strand the edit it failed to move.
            localQueued=false
          }
          inboundMore=result.nextPage===true||result.moreRecords===true
          const progress=result.nextPage===true||(result.receivedRecords||0)+(result.sentRecords||0)>0
          const queueLeft=(session.recordPending||0)>0
          if(progress||checked&&!inboundMore&&!queueLeft){inboundRetry=0;pushRetries=0;laneStalled=false}
          else if(inboundMore||queueLeft){
            // No-progress lane (uncertain ack, queue cannot drain): back
            // off, then stall until a new stimulus instead of polling
            // the server forever.
            inboundRetry++
            if(inboundRetry>=6){laneStalled=true;laneStalledAt=performance.now()}
          }
          if(result.localChanged){
            epoch++
            ticket=null
            recordClear=null
            const msg='已独立同步 '+(result.receivedRecords||0)+' 条接收、'+(result.sentRecords||0)+' 条提交；其他冲突没有一并处理。'
            try{await life.refresh()}catch{
              try {sessionStorage.setItem('lean-sync-result',JSON.stringify({msg,view:conflictRoute?'settings':'today',group:'4'}))}catch{}
              life.reload()
              return
            }
            note(msg,!!prior)
          }
          try{
            const review=await send('preview','manual')
            if(review.summary?.blocked)renderConflicts(review)
            else {
              if(review.id)await send('cancel')
              clearConflicts('没有待处理的记录冲突。')
              if(!inboundMore&&!review.summary?.recordLane&&
                 (review.summary?.apply||review.summary?.upload))localQueued=true
            }
          }catch{
            if(prior)renderConflicts({...prior,id:null,alignment:null,
              summary:{...prior.summary,notice:'其他冲突仍待核对，请点「核对记录」。'}})
          }
        }finally{
          app.inert=false
          if(inboundMore&&!laneStalledNow()){
            clearTimeout(inboundTimer)
            // Pagination with progress continues at once; an uncertain
            // outcome (lost ack / unverified delete) backs off instead of
            // hammering, and the 30s refresh remains the final safety net.
            const delay=inboundRetry?Math.min(30000,1000*2**Math.min(inboundRetry,5)):50
            inboundTimer=setTimeout(()=>{
              if(busy||paused||!session.loggedIn)return
              if(receiveReady())return
              if(pending())schedule(0)
            },delay)
          }
        }
      }
      if(kind==='receive-records'){await runRecordLane();return}
      // Receiver: a known-clean visible view needs no redundant disk writes.
      // Manual/hot-start sync and dirty views still flush before preview.
      const fast=session.push && kind==='sync' && life.isSaved()
      const hadLocal=localQueued, catchUpAtStart=refreshWanted
      // Keep both reasons pending until a successful apply; a modal may open
      // mid-preview or while the network acknowledgement is in flight.
      if((kind==='review'||kind==='align')&&!life.isSaved())throw Error('本机记录仍在保存，请稍后核对。')
      if(!fast&&kind!=='review'&&kind!=='align')await flush()
      const app=document.querySelector('.app')
      const showApplied=async r=>{
        if(r.localRestore||r.singleDelete||r.cloudAligned||r.scopedRecord){
          const msg=r.remaining.summary.notice
          epoch++
          renderConflicts(r.remaining)
          $('ConflictPage').dataset.deletePending=r.pendingDeletions?'yes':''
          try{
            await life.refresh();note(msg,true)
            if(conflictRoute){
              const next=await send('preview','manual')
              if(next.summary?.blocked)renderConflicts({...next,summary:{...next.summary,notice:msg}})
              else{
                if(next.id)await send('cancel');clearConflicts(msg)
                // Remaining whole-snapshot changes must not be forgotten
                // until the idle safety pull; route close / finally
                // scheduling dispatches them via localQueued.
                if(next.summary?.apply||next.summary?.upload)localQueued=true
              }
            }
          }
          catch{
            try {sessionStorage.setItem('lean-sync-result',JSON.stringify({msg,view:'settings',group:'4'}))}catch{}
            life.reload()
          }
          return
        }
        clearConflicts(r.incomplete?'上次同步尚未核对，请重新核对。':kind==='resolve'?'选择已应用，已继续同步。':undefined)
        if(!r.incomplete){
          localQueued=r.recordFollowup===true
          refreshApplied=Math.max(refreshApplied,catchUpAtStart)
        }
        $('ConflictPage').dataset.deletePending=r.pendingDeletions?'yes':''
        const msg=(r.incomplete?'上次同步尚未核对，请重新同步。':r.pendingDeletions?
          '本机有 '+r.pendingDeletions+' 条饮食删除待同步，其他改动已同步到第 '+r.revision+' 版。':'已同步到'+(session.mode==='mock'?'模拟端':'云端')+'第 '+r.revision+' 版。')+
          (r.localHidden?'另有 '+r.localHidden+' 条仅在本机隐藏，云端仍保留。':'')
        $('Badge').textContent=r.incomplete?'同步 · 待核对':r.pendingDeletions?'部分删除待同步':session.mode==='mock'?'已同步 · 模拟':'已同步'
        if(r.applied) {
          epoch++
          if(session.push){
            const fromDisk=r.reloaded
            delete r.reloaded
            try {await life.refresh(fromDisk);note(msg,r.incomplete)}
            catch(e){life.reload()}
          } else {
            const view=document.querySelector('#settingsBtn.active')?'settings':document.querySelector('#syncBadge.active')?'sync':document.querySelector('.nav button.active')?.dataset.view
            const group=document.querySelector('.settings-nav [aria-pressed=true]')?.dataset.group
            try {sessionStorage.setItem('lean-sync-result',JSON.stringify({msg,view,group}))} catch {}
            life.reload()
          }
        } else note(msg,r.incomplete)
      }
      if(kind==='align'){
        if(!conflictRoute||!canReplace())throw Error('请结束编辑后重新核对。')
        app.inert=true
        try {
          check()
          const r=await send('resolve',arg.id,null)
          await showApplied(r)
        } finally {app.inert=false}
        return true
      }
      if(fast&&!hadLocal&&direct&&direct===desired&&canReplace()&&!document.hidden) {
        const revision=direct
        direct=0
        app.inert=true
        try {
          check()
          const r=await send('apply',{kind:'direct',epoch:session.epoch,revision})
          if(!r.fallback){await showApplied(r);return}
        } finally {app.inert=false}
      }
      if(quiet)showBusy()
      let r
      if(kind==='resolve'){
        if(!canReplace())throw Error('请结束编辑后重新核对。')
        app.inert=true
        try{
          r=await send('resolve',arg.id,arg.choices)
          if(r.scopedRecord){await showApplied(r);return true}
        }finally{app.inert=false}
      }else r=await send('preview',manual?'manual':fast?(hadLocal?'local':'wake'):undefined)
      if(kind==='sync'&&r.summary?.recordLane&&!r.summary.blocked){
        // Let the main process consume its own short-lived verified read.
        // No ledger bytes or write permissions are taken from the renderer.
        if(r.id&&(manual||r.summary.apply))await send('cancel')
        if(laneStalledNow()||laneThrottled()){schedule(laneThrottled()?laneRetryDelay()-(performance.now()-inboundAttemptAt)+50:30000);return}
        await runRecordLane()
        // The scoped delete was decided by the existing recorded gesture;
        // resume ordinary reconciliation only on a fresh authoritative result.
        if(inboundMore)schedule(80)
        return
      }
      if(kind==='review'){
        if(r.summary?.blocked)renderConflicts(r)
        else {
          if(r.summary?.blocked===false&&typeof r.id==='string'&&r.id&&r.loggedIn&&
             Number.isSafeInteger(reviewEpoch)&&r.epoch===reviewEpoch){
            // The sole renderer is still busy with this read-only preview.
            // Release its unconsumed main-process ticket, not a real conflict
            // or write hold. Do not confirm, apply, or wait before dispatch.
            check()
            const released=await api.cancel()
            check()
            if(!released?.ok)throw Error(released?.message||'暂时无法结束本次核对，请重试。')
            if(!released.loggedIn||released.epoch!==reviewEpoch)return
            session=released
          }
          const revision=r.summary?.revision
          const clean=r.summary?.blocked===false&&r.loggedIn&&r.epoch===reviewEpoch&&
            Number.isSafeInteger(revision)&&revision>=desired
          const message=(r.summary?.pendingDeletions?'仍有 '+r.summary.pendingDeletions+' 条饮食删除待同步。':clean?'没有待处理的记录冲突。':'记录状态待核对。')+
            (r.summary?.localHidden?'另有 '+r.summary.localHidden+' 条仅在本机隐藏，云端仍保留。':'')
          clearConflicts(clean?message+'核对不会自动上传。':message)
          if(clean){
            recordClear={revision,epoch:reviewEpoch}
            $('ConflictPage').dataset.deletePending=r.summary?.pendingDeletions?'yes':''
          }
          note(message)
        }
        return
      }
      // Bounded optimistic retries. A refreshed conflict always gets a new choice key.
      for(let i=0;i<3 && r.summary;i++) {
        if(r.summary.blocked) {
          renderConflicts(r)
          if(kind==='sync'&&life.isSaved()&&canReplace()&&conflict?.canReceive()&&
             !laneStalledNow()&&!laneThrottled())await runRecordLane()
          else if(kind==='sync'&&laneThrottled())
            schedule(laneRetryDelay()-(performance.now()-inboundAttemptAt)+50)
          return
        }
        if(!canReplace()) {schedule(session.push?0:850);note('编辑完成后会继续同步。');return}
        r=await send('confirm',r.id)
        if(kind==='resolve'&&r.summary&&!r.summary.blocked&&!r.mealReceipt){
          // The old Apply click reviewed one preview. A fresh, no-conflict
          // retry can be synchronized from the ordinary status entry instead.
          clearConflicts('远端版本已变化，本次未应用。请重新核对。')
          note('远端版本已变化，请重新核对。',true)
          return
        }
      }
      if(!r.applyId) {
        if(r.summary?.blocked) {renderConflicts(r);return}
        throw Error('另一台设备仍在修改，请稍后再同步。')
      }
      if(!canReplace()) {schedule(session.push?0:850);note('编辑完成后会继续同步。');return}
      app.inert=true
      try {
        if(!fast)await flush()
        check()
        r=await send('apply',r.applyId)
        await showApplied(r)
      } finally {app.inert=false}
      return true
    } catch(e) {
      busyError=typeof e?.message==='string'&&e.message.includes('正在处理上次操作')
      if(kind==='receive-records'){inboundRetry++;if(inboundRetry>=6){laneStalled=true;laneStalledAt=performance.now()}}
      if(seq===run) {
        note(e.message,true)
        if(kind==='review'||kind==='resolve'||kind==='align'){
          recordClear=null
          if(kind==='resolve'||kind==='align'){
            // Main may have consumed the choice ticket before a guarded
            // failure. Unlock recheck; neither resave nor replay that ticket.
            const prior=conflictResult
            markConflictStale()
            // Keep only a read-only receive prerequisite after an invalid
            // alignment. A newer SSE may have arrived during confirmation;
            // dropping the entire blocker here would lose that exercise wake.
            if(kind==='align'&&session.loggedIn&&session.epoch===actionEpoch&&prior?.summary?.blocked){
              conflictResult={id:null,alignment:null,items:prior.items.map(item=>({label:item.label,canChoose:false,
                local:'记录已变，需再次核对',remote:'旧选择不会生效。'})),
                summary:{...prior.summary,scopedAligned:false,notice:'情况已有变化，请重新核对。'}}
            }
            conflict?.stale(e.message+' 请点「核对记录」后再选择。')
          }else conflict?.note(e.message,true)
        }
        $('Badge').textContent='同步 · 待核对'
        if(attemptedLocal&&session.loggedIn&&session.push)localQueued=true
        if(dirty())schedule(session.push?0:850)
      }
    } finally {
      if(seq===run) {
        busy=false;show()
        // Consume a strictly newer invalidation that came while the window was
        // frozen. Never turn a refused same-revision read into a polling loop.
        if(conflictResult&&(kind==='sync'||kind==='review'||kind==='align'||
           kind==='receive-records'&&(desired>inboundAttempt||inboundWake>inboundAttemptWake)))queueMicrotask(receiveReady)
        if(session.loggedIn&&session.push&&!paused&&pending()&&(!laneStalled||session.writeBlocked)&&
           (pushRetries<3||['review','resolve','align'].includes(kind))){
          schedule(pushRetries===0?0:Math.min(2000,250*pushRetries));pushRetries++
        }
        else if(session.loggedIn&&session.writeBlocked&&!paused)schedule(30000)
        // The main-process mutex is shared with settings sync: a busy
        // collision queues a prompt retry instead of stranding the edit
        // until the 30s safety tick. A manual sync retries too, even
        // with nothing pending: the user asked for a check and a busy
        // collision must not silently drop it.
        if(busyError&&session.loggedIn&&!paused&&(pending()||manual)){
          if(manual)manualBusyRetry=arg?.held?'held':true
          schedule(Math.min(5000,400*2**busyRetry));busyRetry++
        }else if(!busyError)busyRetry=0
      }
    }
  }
  window.LeanAccount=Object.freeze({
    epoch:()=>epoch,
    previewEpoch:()=>session.push&&session.loggedIn&&!session.writeBlocked&&!paused&&!busy&&!ticket&&!conflictRoute&&
      !document.hidden&&$('DevicePanel').hidden&&canReplace()?session.epoch:undefined,
    lowLatency:()=>session.push&&session.loggedIn&&!paused,
    saved() {
      // Any pending work, inbound included: a revision that arrived while
      // a write was in flight must dispatch now that the save landed, not
      // wait for the 30s refresh tick.
      if(!receiveReady()&&pending())notifyReady()
    },
    edited() {
      edit++
      if(!session.loggedIn || paused) return
      if(session.push){localQueued=true;pushRetries=0;inboundRetry=0;laneStalled=false;inboundWake++}
      if(conflictResult){ticket=null;conflict?.stale('本机记录已改变。请重新核对后再应用。')}
      else markConflictStale()
      $('Badge').textContent='等待同步'
      note('本机记录已改变，将重新核对。')
      if(!session.push)schedule()
    },
    routeChanged(open){
      const before=conflictRoute
      conflictRoute=!!open
      if(!before&&conflictRoute&&!conflictResult&&session.loggedIn&&!busy)
        void act('review')
      if(!conflictRoute&&before){laneStalled=false;if(pending()||session.writeBlocked)notifyReady()}
      else if(conflictRoute&&pending())queueMicrotask(()=>{if(!receiveReady())schedule(0)})
    },
    init(host) {
      if(!api) return
      life=host
      window.LeanAccountUI?.attachPanel(document.querySelector('[data-lean-account-panel]'))
      conflict=window.LeanConflictUI.mount({
        grid:$('Grid'),actions:$('ConflictActions'),progress:$('ConflictProgress'),note:$('ConflictNote'),
        check:$('ConflictCheck'),save:$('DraftSave'),apply:$('ConflictApply'),
        onIdle:()=>queueMicrotask(receiveReady),
        async onRefresh(){
          if(!conflictRoute||!session.loggedIn)throw Error('请先在「设置 → 账号登录」登录。')
          if(busy)throw Error('正在核对，请稍后再试。')
          await act('review')
        },
        async onSave(arg){
          if(!conflictRoute||!session.loggedIn||busy||arg.id!==ticket)throw Error('请重新核对当前冲突。')
          const result=await api.saveConflictDraft(arg)
          if(!result?.ok)throw Error(result?.message||'草稿未保存。')
          if(conflictResult?.id===arg.id) conflictResult={...conflictResult,draft:{...arg.choices}}
        },
        async onApply(arg){
          if(!conflictRoute||!session.loggedIn||busy||arg.id!==ticket)throw Error('请重新核对当前冲突。')
          return act('resolve',arg)
        },
        async onAlign(arg){
          if(!conflictRoute||!session.loggedIn||busy||arg.id!==ticket)throw Error('请重新核对当前冲突。')
          return act('align',arg)
        }
      })
      $('Auth').onsubmit=e=>{
        e.preventDefault()
        const form={username:$('Username').value.trim(),password:$('Password').value,device_name:$('Device').value.trim()}
        $('Password').value=''
        if(!form.username||Array.from(form.password).length<8){note('请填写账号及至少 8 位的密码。',true);return}
        act('login',form)
      }
      api.onSignal?.(onSignal)
      $('Claim').onclick=()=>act('claim',session.claimId)
      $('Decline').onclick=()=>act('declineClaim')
      $('Capabilities').onclick=()=>act('capabilities')
      $('Recovery').onsubmit=e=>{
        e.preventDefault()
        act('recoveryRequest',{username:$('RecoveryName').value.trim()})
      }
      $('Reset').onsubmit=e=>{
        e.preventDefault()
        const args={recovery_token:$('ResetToken').value,new_password:$('ResetPassword').value}
        $('ResetToken').value=$('ResetPassword').value=''
        act('recoveryReset',args)
      }
      $('Change').onsubmit=e=>{
        e.preventDefault()
        const args={current_password:$('CurrentPassword').value,new_password:$('NewPassword').value}
        $('CurrentPassword').value=$('NewPassword').value=''
        act('changePassword',args)
      }
      $('Devices').onclick=()=>devices()
      $('Logout').onclick=()=>act('logout')
      $('Check').onclick=()=>act('sync',{manual:true})
      $('Badge').onclick=()=>life.enter()
      const refresh=()=>{
        if(receiveReady())return
        if(!session.loggedIn||paused||busy)return
        if(laneGated()){if(pending()||session.writeBlocked)schedule(0);return}
        schedule(session.push?0:850)
      }
      document.addEventListener('focusout',()=>{if(session.push)queueMicrotask(()=>{if(pending())refresh()})})
      const editWindows=new MutationObserver(()=>{
        if(pending()&&session.push&&canReplace())refresh()
      })
      document.querySelectorAll('.modal, dialog, .datepop, .lightbox').forEach(el=>
        editWindows.observe(el,{attributes:true,attributeFilter:['class','open','style']}))
      const wake=()=>{
        // Focus/visibility/online alone do not clear a lane stall (focus
        // flapping would defeat the backoff); only a revision/refresh
        // stimulus, an edit, or a manual sync revives it. A reconnect
        // still revives via the live+refresh signal.
        if(!document.hidden&&session.mode==='online'&&!busy&&!session.claimId){
          const at=run
          void api.probe?.().then(v=>{
            if(v?.ok&&at===run){const gained=!session.loggedIn&&v.loggedIn;session=v;show();if(gained){refreshWanted++;refresh()}}
          }).catch(()=>{})
        }
        refresh()
      }
      // A safety tick is a read request of its own, even with no SSE hint.
      // Keep the wake until a successful scan, including across a busy save.
      const safetyPull=()=>{
        if(!session.loggedIn||paused)return
        refreshWanted++;inboundWake++;pushRetries=0
        // Allow one more attempt on a stalled lane without resetting its
        // no-progress budget. Focus and push-state changes are not ticks.
        laneStalled=false
        notifyReady()
      }
      window.addEventListener('online',()=>{wake();safetyPull()})
      document.addEventListener('visibilitychange',wake)
      window.addEventListener('focus',wake)
      // A change event dispatches directly. Poll sooner only when the event
      // stream isn't ready. Keep the normal backoff for failed operations.
      let ticks=0
      setInterval(()=>{
        if(!session.loggedIn||paused){ticks=0;return}
        if(++ticks<(phase()==='live'?3:1))return
        ticks=0
        safetyPull()
      },4000)
      api.status().then(s=>{
        if(run) return
        session=s
        show()
        if(session.loggedIn){
          if(session.journalOpen){refreshWanted++;inboundWake++}
          if(pending()||session.writeBlocked)schedule(0)
        }
        if(session.mode==='online'&&!session.loggedIn)wake()
        const text=sessionStorage.getItem('lean-sync-result')
        if(text && ['mock','online'].includes(s.mode)) {
          sessionStorage.removeItem('lean-sync-result')
          const {msg,view,group}=JSON.parse(text)
          if(['today','weight','feed','stats','settings','sync'].includes(view))life.route?.(view)
          if(view==='settings' && /^[0-6]$/.test(group))
            document.querySelector('.settings-nav [data-group="'+group+'"]')?.click()
          note(msg)
          $('Badge').textContent=msg.startsWith('已同步')?(s.mode==='mock'?'已同步 · 模拟':'已同步'):'同步 · 待核对'
        }
      }).catch(()=>note('当前仅使用本机记录。'))
    }
  })
})()
