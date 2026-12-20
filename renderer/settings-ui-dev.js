;(() => {
'use strict'
const budgetFields=new Set(['sex','age','height','activity','tdeeOverride','deficit','exerciseCredit','kcalFuzz','kcalLow','birthday'])
function create(host) {
  const api=window.lean.sync,$=id=>document.getElementById(id)
  let view,scopeEpoch=-1,editSerial=0,staging=0,pumping=false,runAgain=false,arm='',verifyText='',checking=false
  let retryTimer=null,retryDelay=400
  function retrySoon(){
    if(retryTimer)return
    retryTimer=setTimeout(()=>{retryTimer=null;void pump()},retryDelay)
    retryDelay=Math.min(5000,retryDelay*2)
  }
  const redraw=()=>host.redraw()
  function viewText(result) {
    const r=result.review, lines=[]
    if(result.count){
      const reason=result.localOnly?'未关联账号。':
        result.state==='date'?'账本已换日。原目标日：'+result.effectiveDate+'。':
        result.deferred?'请先核对记录。':
        result.state==='unknown'?'上次同步结果未知。':
        result.state==='review'?'需核对云端设置。':
        result.state==='denied'?'服务器未接受这笔设置。':'等待同步。'
      lines.push('草稿仍在本机。'+reason)
    }
    if(r&&(r.profile||r.historical||r.today))lines.push('已有设置不同，已保留本机值和历史。')
    if(result.unassigned)lines.push('未关联账号的草稿仍在本机，不会发到当前账号。')
    return lines.join(' ')
  }
  function show(result,signed) {
    const group=$('syncSettingsOutbox'), text=$('syncSettingsDraftStatus'), feedback=$('syncSettingsReadbackStatus')
    const check=$('syncSettingsRecheck'), archive=$('syncSettingsArchive')
    const message=viewText(result)
    const previous=result.review
    const review=(previous&&(previous.profile||previous.historical||previous.today))||
      (result.count&&['date','unknown','review','denied'].includes(result.state))
    group.dataset.menuStage=review?'review':result.count&&!result.localOnly?'pending':
      result.count&&result.localOnly||result.unassigned?'local':''
    $('syncSettingsHeading').textContent=result.count||result.unassigned?'设置草稿':'设置待核对'
    group.hidden=!message
    const date=result.state==='date'&&result.effectiveDate
    const part=date&&message.indexOf(date)
    if(typeof part==='number'&&part>=0){
      const time=document.createElement('time')
      time.dateTime=date
      time.textContent=date
      text.replaceChildren(message.slice(0,part),time,message.slice(part+date.length))
    }else text.textContent=message
    const caution=arm===result.head&&arm&&['unknown','review'].includes(result.state)?
      '不能撤回已发出的请求。':''
    feedback.hidden=!(verifyText||caution)
    feedback.textContent=[verifyText,caution].filter(Boolean).join(' ')
    check.hidden=!result.count||!signed||result.localOnly
    check.setAttribute('aria-disabled',String(checking))
    check.textContent=checking?'核对中…':'核对设置'
    archive.hidden=!result.head
    archive.textContent=arm===result.head?'确认保留，不再同步':'保留草稿'
  }
  function accept(result,force=false) {
    if(!result?.ok||!result.settings||!Number.isSafeInteger(result.epoch)||result.epoch<scopeEpoch)return false
    if(result.epoch!==scopeEpoch||result.settings.head!==view?.head){arm='';verifyText=''}
    scopeEpoch=result.epoch
    const values=result.settings.values||{}
    const changed=JSON.stringify(values)!==JSON.stringify(view?.values||{})||!!result.appliedSettings
    view=result.settings
    if(changed||force)host.present(values,result.appliedSettings)
    show(view,result.loggedIn)
    return true
  }
  async function pump(){
    if(!host.ready())return
    if(pumping||staging){runAgain=true;return}
    pumping=true
    const started=editSerial
    try{
      const result=await api.settingsStatus()
      if(started!==editSerial||staging||!accept(result))return
      if(result.loggedIn&&view.count&&view.deferred){retrySoon();return}
      const actionable=view.actionable??['pending','unknown'].includes(view.state)
      if(result.loggedIn&&view.count&&!view.localOnly&&actionable){
        const confirmed=await api.syncSettings()
        if(!confirmed?.ok&&typeof confirmed?.message==='string'&&confirmed.message.includes('正在处理上次操作')){
          retrySoon();return
        }
        retryDelay=400
        if(started===editSerial&&accept(confirmed)&&view.count&&
           (view.head!==result.settings.head||view.count!==result.settings.count))runAgain=true
      }
    }catch{if(view?.count)retrySoon()}
    finally{
      pumping=false
      if(runAgain){runAgain=false;setTimeout(()=>void pump(),120)}
    }
  }
  async function edit(values,event){
    if(!event?.isTrusted||!host.ready())return
    const previous=host.goal(),serial=++editSerial
    host.preview(values)
    const next=host.goal(),op={values}
    if(Object.keys(values).some(k=>budgetFields.has(k))&&JSON.stringify(previous)!==JSON.stringify(next)&&window.LeanGoals.valid(next)){
      op.goal={date:new Date(Date.now()+8*3600000).toISOString().slice(0,10),value:next}
    }
    staging++
    try{
      const result=await api.stageSettings(op)
      if(serial!==editSerial)return
      if(!accept(result,true)){host.present(view?.values||{});host.toast(result?.message||'无法保存设置草稿');return}
    }catch{
      if(serial===editSerial){host.present(view?.values||{});host.toast('无法保存设置草稿')}
    }finally{staging--;void pump()}
  }
  function bind(){
    $('syncSettingsRecheck').onclick=async e=>{
      if(!e.isTrusted||checking||!view)return
      const requestedEpoch=scopeEpoch, requestedDraft=view.head
      const ownsResult=()=>requestedEpoch===scopeEpoch&&requestedDraft===view?.head
      checking=true
      show(view,!$('syncControls').hidden)
      try{
        const result=await api.reviewSettings()
        if(!ownsResult()||(Number.isSafeInteger(result?.epoch)&&result.epoch!==requestedEpoch))return
        if(!result?.ok){
          const reason=result?.epoch===scopeEpoch&&result.message
          verifyText=reason?.startsWith?.('连接中断')?'连接中断，未能核对。':reason||'未能核对设置，请稍后再试。'
          show(view,!$('syncControls').hidden);return
        }
        if(!accept(result)||!ownsResult())return
        verifyText=result.settingsReadback==='matches'?'云端与草稿一致。本次只读取。':
          result.settingsReadback==='different'?'云端与草稿不同。本次只读取。':'未能核对设置。'
        show(view,result.loggedIn)
      }catch{
        if(ownsResult())verifyText='未能核对设置，请稍后再试。'
      }finally{
        checking=false
        if(view)show(view,!$('syncControls').hidden)
      }
    }
    $('syncSettingsArchive').onclick=async e=>{
      if(!e.isTrusted||!view?.head)return
      if(arm!==view.head){
        arm=view.head
        show(view,!$('syncControls').hidden)
        return
      }
      try{
        const result=await api.archiveSettings(arm)
        if(!accept(result,true)){host.toast(result?.message||'草稿未更改');return}
        if($('syncSettingsOutbox').hidden&&!$('syncConflictPage').hidden)$('settingsGroupTitle').focus()
        void pump()
      }catch{host.toast('未能更新草稿，未改两端记录')}
    }
    api.onSignal(v=>{if(v?.settings||v?.auth||v?.refresh||v?.revision!=null||v?.pushState==='live')void pump()})
    window.addEventListener('online',()=>void pump())
    window.addEventListener('lean-settings-context',()=>void pump())
    setInterval(()=>{if(!document.hidden||view?.count)void pump()},5000)
    void pump()
  }
  return {edit,bind,pump}
}
window.LeanSettingsDrafts=Object.freeze({create})
})()
