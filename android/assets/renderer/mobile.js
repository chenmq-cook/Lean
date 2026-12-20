;(() => {
  'use strict'
  const id = k => document.getElementById(k)
  const prefKey='lean.android.appearance.font-size.v1'
  const sizes=new Map([['small','小'],['standard','标准'],['large','大']])
  const options=document.querySelectorAll('#settingsAppearance input[name="lean-mobile-font-size"]')
  const font=value=>{
    const choice=sizes.has(value)?value:'standard'
    document.documentElement.dataset.leanFontSize=choice
    id('appearanceFontSummary').textContent='字体大小 · '+sizes.get(choice)
    options.forEach(input=>{input.checked=input.value===choice})
  }
  let stored
  try{stored=localStorage.getItem(prefKey)}catch{}
  font(stored)
  options.forEach(input=>input.addEventListener('change',()=>{
    if(!input.checked||!sizes.has(input.value))return
    font(input.value)
    const status=id('appearanceFontStatus')
    let saved=false
    try{localStorage.setItem(prefKey,input.value);saved=localStorage.getItem(prefKey)===input.value}catch{}
    status.hidden=saved
    status.textContent=saved?'':'已临时调整，未能保存。重新打开后可能恢复原设置。'
  }))
  id('aboutLean').onclick = () => id('leanAboutDialog').showModal()
  id('leanAboutClose').onclick = () => id('leanAboutDialog').close()
  // On Android back, dismiss only the topmost sheet before navigating away.
  window.leanBack = () => {
    if(id('leanAboutDialog').open){id('leanAboutDialog').close();return true}
    if (closeQuantityOptions()) return true
    if (window.leanBirthday?.dismiss()) return true
    if (window.leanPicker?.dismiss()) return true
    if (id('lightbox').style.display === 'flex') { closeLightbox(); return true }
    if (id('datePop').classList.contains('on')) { document.body.click(); return true }
    for (const [panel,button] of [['promptModal','promptClose'],['restoreModal','closeRestore'],['postModal','postClose'],['cfModal','closeCf'],['ceModal','closeCe'],['modal','closeModal'],['exModal','closeEx']]) {
      if (id(panel).classList.contains('on')) { id(button).click(); return true }
    }
    if (id('view-weight').classList.contains('active') && !id('goalForm').hidden) { id('cancelGoal').click(); return true }
    if (window.leanSettingsBack?.()) return true
    if (!id('view-today').classList.contains('active') && bootOk) { activateView('today'); return true }
    return false
  }
  window.leanFlush = () => {
    if (bootOk && !restoring && !window.lean.reloaded) {
      if (id('modal').classList.contains('on')) saveDraft()
      if (id('saveText').textContent === '保存中…' || id('saveText').classList.contains('err')) saveNow(true)
    }
  }
  document.addEventListener('visibilitychange', () => { if (document.hidden) window.leanFlush() })
  window.addEventListener('pagehide', window.leanFlush)
  document.querySelectorAll('input[type=number]').forEach(el => {
    if (!['sDeficit','planDeficit'].includes(el.id)) el.inputMode='decimal'
  })
  // A WebView may resize the whole page, or only its visual viewport. Both
  // are already reported in CSS pixels: never subtract the keyboard twice.
  const root = document.documentElement
  const vv = window.visualViewport
  let pending = 0
  function fitSheets() {
    pending = 0
    const top = Math.max(0, Math.round(vv?.offsetTop || 0))
    const height = Math.floor(Math.min(window.innerHeight - top, vv?.height || window.innerHeight))
    if (height <= 0) return
    root.style.setProperty('--sheet-top', top+'px')
    root.style.setProperty('--sheet-height', height+'px')
    root.classList.toggle('sheet-compact', height < 530)
    root.classList.toggle('sheet-short', height < 300)
    root.classList.toggle('sheet-tiny', height < 195)
    const field = document.activeElement
    if (!field?.matches('input,textarea')) return
    const sheet = field.closest('.modal.on')
    if (!sheet) return
    const scroller = field.closest(height < 195 ? '.modal-card' : '.sheet-fields, .sheet-search, .modal-card')
    if (!scroller) return
    const bounds = scroller.getBoundingClientRect()
    const control = field.getBoundingClientRect()
    const head = height < 195 ? null : scroller.querySelector('.modal-head')
    const upper = Math.max(bounds.top,head?.getBoundingClientRect().bottom || 0) + 5
    const lower = bounds.bottom - 5
    // Adjust only the form's own scroll position, not the page behind it.
    if (control.bottom > lower) scroller.scrollTop += Math.ceil(control.bottom-lower)
    else if (control.top < upper) scroller.scrollTop -= Math.ceil(upper-control.top)
  }
  function queueFit() {
    if (!pending) pending = requestAnimationFrame(fitSheets)
  }
  window.addEventListener('resize',queueFit)
  window.addEventListener('pageshow',queueFit)
  vv?.addEventListener('resize',queueFit)
  vv?.addEventListener('scroll',queueFit)
  document.addEventListener('focusin', e => {
    if (!e.target.matches('input,textarea')) return
    const target=e.target
    if (target.closest('.modal')) { queueFit(); return }
    setTimeout(() => { if (document.activeElement===target) target.scrollIntoView({block:'nearest'}) },300)
  })
  // Never refocus a text field on opening, changing tabs, or restoring a draft.
  const observer = new MutationObserver(entries => {
    for (const {target} of entries) {
      if (target.classList.contains('on')) {
        for (const box of target.querySelectorAll('.modal-card,.sheet-fields,.sheet-search')) box.scrollTop = 0
      } else if (target.contains(document.activeElement)) {
        document.activeElement.blur()
      }
    }
    queueFit()
  })
  for (const modal of document.querySelectorAll('.modal')) {
    observer.observe(modal,{attributes:true,attributeFilter:['class']})
  }
  // Switching panels reuses the same modal. Reset only the panel being
  // revealed. Do not clear the draft or focus an input while changing tabs.
  const panels = new MutationObserver(entries => {
    for (const { target } of entries) {
      if (target.style.display === 'none') continue
      const box = target.matches('.sheet-search') ? target : target.querySelector('.sheet-fields')
      if (box) box.scrollTop = 0
    }
    queueFit()
  })
  for (const pane of document.querySelectorAll('#paneManual,#paneSearch,#paneDetail,#paneExCustom,#paneExLib,#paneExDetail')) {
    panels.observe(pane, {attributes:true,attributeFilter:['style']})
  }
  fitSheets()
})()
