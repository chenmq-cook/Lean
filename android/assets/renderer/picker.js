// Profile choices use the original select values and the app's existing onchange handlers.
;(() => {
  'use strict'
  const byId = id => document.getElementById(id)
  const dialog = byId('profilePicker')
  if (typeof dialog.showModal !== 'function') return // Keep the native controls on legacy WebViews.
  const list = byId('pickerOptions')
  const choices = []
  let active = null
  const parts = option => (option?.textContent || '请选择').replace(/）$/, '').split('（')
  const create = (tag, cls, text) => {
    const el = document.createElement(tag)
    el.className = cls
    if (text) el.textContent = text
    return el
  }
  function refresh() {
    for (const c of choices) {
      const option = c.select.selectedOptions[0]
      c.label.textContent = parts(option)[0]
      c.trigger.setAttribute('aria-label', c.title + '，' + (option?.textContent || '请选择'))
    }
  }
  function dismiss() {
    if (!dialog.open) return false
    const src = active
    active = null
    dialog.close()
    src.trigger.setAttribute('aria-expanded','false')
    src.trigger.focus({preventScroll:true})
    return true
  }
  function open(c) {
    if (dialog.open) return
    active = c
    byId('pickerTitle').textContent = c.title
    list.textContent = ''
    for (const opt of c.select.options) {
      const item = create('button','lean-picker-option')
      item.type = 'button'
      item.dataset.value = opt.value
      item.disabled = opt.disabled
      item.setAttribute('aria-pressed', String(opt.selected))
      const [main, detail] = parts(opt)
      const lines = create('span','lean-picker-lines')
      lines.append(create('span','lean-picker-name',main))
      if (detail) lines.append(create('span','lean-picker-detail',detail))
      item.append(lines)
      if (opt.selected) {
        const check = create('span','lean-picker-check')
        check.setAttribute('aria-hidden','true')
        check.innerHTML = '<svg viewBox="0 0 20 20"><path d="M4 10l4 4 8-8"/></svg>'
        item.append(check)
      }
      item.onclick = () => {
        const prev = c.select.value
        dismiss()
        if (prev === opt.value) return
        c.select.value = opt.value
        c.select.dispatchEvent(new Event('input', {bubbles:true}))
        c.select.dispatchEvent(new Event('change', {bubbles:true}))
        refresh()
      }
      list.append(item)
    }
    c.trigger.setAttribute('aria-expanded','true')
    dialog.showModal()
    const selected = list.querySelector('[aria-pressed="true"]') || list.firstElementChild
    if (selected) selected.focus()
  }
  for (const [id, title, cls] of [['sActivity','活动水平','activity'],['sSex','性别','sex']]) {
    const select = byId(id)
    const trigger = create('button','lean-picker-trigger '+cls+'-picker-trigger')
    trigger.type = 'button'
    trigger.id = id + 'Trigger'
    trigger.setAttribute('aria-haspopup','dialog')
    trigger.setAttribute('aria-controls',dialog.id)
    trigger.setAttribute('aria-expanded','false')
    const label = create('span','lean-picker-label')
    trigger.append(label)
    const arrow = create('span','lean-picker-caret')
    arrow.setAttribute('aria-hidden','true')
    arrow.innerHTML = '<svg viewBox="0 0 20 20"><path d="M5 7.5l5 5 5-5"/></svg>'
    trigger.append(arrow)
    select.hidden = true
    select.after(trigger)
    select.closest('.field').querySelector('label').htmlFor = trigger.id
    const choice = {select, trigger, title, label}
    choices.push(choice)
    trigger.onclick = () => open(choice)
    select.addEventListener('change',refresh)
  }
  byId('pickerClose').onclick = dismiss
  dialog.addEventListener('cancel', e => { e.preventDefault(); dismiss() })
  dialog.addEventListener('click', e => { if (e.target === dialog) dismiss() })
  dialog.addEventListener('keydown', e => {
    if (e.key === 'Escape') {
      e.stopPropagation()
      e.preventDefault()
      dismiss()
      return
    }
    const items = Array.from(list.querySelectorAll('button:not(:disabled)'))
    if (e.key === 'Tab') {
      const first = byId('pickerClose'), last = items[items.length-1]
      if (e.shiftKey && document.activeElement === first) { e.preventDefault(); last.focus() }
      else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus() }
      return
    }
    const i = items.indexOf(document.activeElement)
    if (i < 0) return
    const n = items.length
    const targets = {ArrowUp:(i+n-1)%n, ArrowDown:(i+1)%n, Home:0, End:n-1}
    if (Object.prototype.hasOwnProperty.call(targets,e.key)) {
      e.preventDefault()
      items[targets[e.key]].focus()
    }
  })
  window.leanPicker = Object.freeze({refresh,dismiss})
  refresh()
})()
