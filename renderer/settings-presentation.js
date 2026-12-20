'use strict'
;(() => {
  const root = document.documentElement
  const preference = 'lean.ui.font-size.v1'
  const sizes = Object.freeze({small:'小', standard:'标准', large:'大'})
  let size = 'standard', temporary = false
  try {
    const stored = localStorage.getItem(preference)
    if (Object.hasOwn(sizes, stored)) size = stored
  } catch {
    temporary = true
  }
  root.dataset.leanFontSize = size

  const id = name => document.getElementById(name)
  const config = Object.freeze({
    '0':['profileSettingsPage','个人资料'],
    '1':['goalsSettingsPage','个人目标'],
    '2':['catalogSettingsPage','食物与运动'],
    '3':['backupSettingsPage','数据备份'],
    '4':['syncConflictPage','同步冲突'],
    '5':['accountSettingsPage','账号登录'],
    '6':['appearanceSettingsPage','外观']
  })
  const row = key => id('settingsMenu').querySelector('button[data-group="'+key+'"]')
  let group = null, returnToAccount = false, leaveConflict = () => {}, bound = false
  const changeText = (node, text) => { if (node.textContent !== text) node.textContent = text }
  const drawSize = () => {
    for (const input of id('fontSizeOptions').querySelectorAll('input[name="lean-font-size"]')) {
      input.checked = input.value === size
    }
    changeText(id('settingsFontSummary'), sizes[size])
    changeText(id('fontSizePersistence'), temporary ? '暂时无法保存字体大小，仅本次生效。' : '')
  }

  function open(next, {focus=false, fromAccount=false}={}) {
    if (!Object.hasOwn(config, next)) next = null
    group = next
    returnToAccount = next==='4' && fromAccount
    const child = next!==null
    id('settingsHeading').hidden = child
    id('settingsMenu').hidden = child
    id('settingsSubhead').hidden = !child
    for(const [key,[which]] of Object.entries(config)){
      id(which).hidden = key!==next
      row(key).setAttribute('aria-pressed',String(key===next))
    }
    if(child) {
      changeText(id('settingsGroupTitle'),next==='4'?reviewHeading():config[next][1])
      changeText(id('settingsBack'),returnToAccount?'‹ 返回账号登录':'‹ 返回设置')
    }
    document.querySelector('main').scrollTop=0
    leaveConflict(next==='4')
    if(child&&focus)id('settingsGroupTitle').focus()
  }

  function back() {
    if(group===null) return
    const previous=group
    if(returnToAccount) {
      open('5')
      if(!id('syncRepairConflicts').hidden) id('syncRepairConflicts').focus()
      else id('settingsGroupTitle').focus()
    } else {
      open(null)
      row(previous).focus()
    }
  }

  function reviewHeading() {
    const pane=id('syncConflictPage')
    const settingsOnly=!id('syncSettingsOutbox').hidden&&
      !['conflict','review'].includes(pane.dataset.recordReview)&&
      !id('syncGrid').querySelector('.conflict-card')
    const mode=String(settingsOnly)
    if(pane.dataset.settingsOnly!==mode)pane.dataset.settingsOnly=mode
    return settingsOnly?'设置核对':'同步冲突'
  }
  function reflectAccount() {
    if(group==='4')changeText(id('settingsGroupTitle'),reviewHeading())
    // Read only what the existing account/conflict views already disclose.
    // No inferred upload confirmation or cloud-empty claim.
    const connected = !id('syncControls').hidden
    const claim = !id('syncClaimPanel').hidden
    const verifiedChoice = connected && !id('syncConflictActions').hidden &&
      !!id('syncGrid').querySelector('input[type="radio"]:not(:disabled)')
    const account = claim?'待确认':connected?'':id('syncBadge').title.includes('失效')?'登录失效':
      id('syncBadge').hasAttribute('title')?'未登录':''
    const record = connected?id('syncConflictPage').dataset.recordReview:''
    const settings = id('syncSettingsOutbox').dataset.menuStage
    const deletion = connected && id('syncConflictPage').dataset.deletePending==='yes'
    const attention = id('syncAttention')
    const action = record==='conflict'?'同步待处理':record==='review'?'同步待核对':deletion?'删除待同步':''
    changeText(attention,action)
    attention.hidden = !action
    const sync = record==='conflict'?'待处理':
      record==='review'||settings==='review'?'待核对':deletion||settings==='pending'?'待同步':
      settings==='local'?'本机草稿':''
    changeText(id('syncAccountMenuState'),account)
    changeText(id('syncConflictMenuState'),sync)
    id('syncRepairConflicts').hidden = !verifiedChoice
  }

  function bind(onConflict) {
    if(bound)return
    bound=true
    leaveConflict = onConflict
    for(const key of Object.keys(config)) row(key).addEventListener('click',()=>open(key,{focus:true}))
    id('settingsBack').addEventListener('click',back)
    id('syncRepairConflicts').addEventListener('click',()=>{
      if(!id('syncRepairConflicts').hidden)open('4',{focus:true,fromAccount:true})
    })
    document.addEventListener('keydown',e=>{
      if(e.key!=='Escape'||e.defaultPrevented||group===null||!id('view-settings').classList.contains('active')||
        document.querySelector('.modal.on,dialog[open],.datepop.on,.lightbox[style*="block"]'))return
      e.preventDefault()
      back()
    })
    drawSize()
    id('fontSizeOptions').addEventListener('change',e=>{
      const x=e.target
      if(!x.matches('input[type="radio"][name="lean-font-size"]:checked')||!Object.hasOwn(sizes,x.value))return
      size=x.value
      root.dataset.leanFontSize=size
      try{
        localStorage.setItem(preference,size)
        temporary=localStorage.getItem(preference)!==size
      }catch{
        temporary=true
      }
      drawSize()
    })
    const observer=new MutationObserver(reflectAccount)
    for(const node of ['syncControls','syncClaimPanel','syncBadge','syncConflictActions','syncGrid','syncConflictPage','syncSettingsOutbox']){
      observer.observe(id(node),{childList:true,characterData:true,subtree:true,attributes:true,attributeFilter:['hidden','disabled','title','data-menu-stage','data-record-review','data-delete-pending']})
    }
    reflectAccount()
  }
  window.LeanSettingsView = Object.freeze({open, bind})
})()
