/* Calendar dates are plain local YYYY-MM-DD, never UTC timestamps. */
;(() => {
  'use strict'
  const id = k => document.getElementById(k)
  const trigger = id('sBirthday')
  const dialog = id('birthdayPicker')
  const list = id('birthOptions')
  const labels = ['年', '月', '日']
  const steps = Array.from(dialog.querySelectorAll('[data-birth-part]'))
  const firstYear = 1900
  const pageSize = 24
  let part, fields, lastYear, onApply

  function days(year, month) { return new Date(Date.UTC(year, month, 0)).getUTCDate() }
  function completedYears(key, today = todayKey()) {
    if (typeof key !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(key) || key > today) return null
    const [y, m, d] = key.split('-').map(Number)
    if (y < firstYear || m < 1 || m > 12 || d < 1 || d > days(y, m)) return null
    // By month/day comparison, a leap-day birthday rolls over on March 1 in ordinary years.
    return Number(today.slice(0, 4)) - y - Number(today.slice(5) < key.slice(5))
  }
  function savedAge(profile){
    const value=profile.age
    return Number.isInteger(value)&&value>=0&&value<=150?value:null
  }
  function age(profile) {
    return savedAge(profile) ?? completedYears(profile.birthday) ?? 25
  }
  function render(profile) {
    const value = completedYears(profile.birthday)
    const auto = value !== null
    const invalid = !auto && profile.birthday != null && profile.birthday !== ''
    const text = auto ? profile.birthday : (invalid ? '重新选择' : '选择日期')
    id('birthText').textContent = text
    id('birthHint').textContent = invalid ? '日期无效，暂用手填年龄' : (auto ? '轻触修改或清除' : '选填，自动计算年龄')
    trigger.setAttribute('aria-label', '生日，' + text)
    id('sAge').disabled = auto
    const manual=savedAge(profile)
    const source=id('birthAuto')
    source.hidden=!auto&&manual!==null
    source.textContent=auto?(manual===null?
      '按生日推算，未保存为手填年龄。':
      '生日推算 '+value+' 岁；预算按已记录 '+manual+' 岁。'):
      manual===null?'未填写，预算暂按 25 岁估算。':''
    return auto?value:manual??''
  }
  function draftKey() { return fields[0] + '-' + pad(fields[1]) + '-' + pad(fields[2]) }
  function draw() {
    const today = todayKey()
    const [ty,tm,td] = today.split('-').map(Number)
    const [y,m] = fields
    const earliest = Math.max(firstYear,lastYear-pageSize+1)
    steps.forEach((el,i) => {
      el.textContent = fields[i] ? fields[i] + labels[i] : '选' + labels[i]
      el.setAttribute('aria-pressed',String(i===part))
      el.disabled = i>0 && !fields[i-1]
    })
    id('birthPages').hidden = part!==0
    id('birthYears').textContent = earliest + ' – ' + lastYear
    id('birthEarlier').disabled = earliest <= firstYear
    id('birthLater').disabled = lastYear >= ty
    const min = part===0 ? earliest : 1
    const max = part===0 ? lastYear : (part===1 ? 12 : days(y,m))
    list.dataset.part = String(part)
    list.setAttribute('aria-label','选择'+labels[part])
    list.replaceChildren()
    for(let i=min; i<=max; i++) {
      const cell=document.createElement('button')
      cell.type='button'
      cell.dataset.value=String(i)
      cell.textContent=part===1 ? i+'月' : String(i)
      cell.setAttribute('aria-label',i+labels[part])
      cell.setAttribute('aria-pressed', String(i===fields[part]))
      cell.disabled = part===1 ? y===ty && i>tm : part===2 && y===ty && m===tm && i>td
      cell.onclick=()=>{
        fields[part]=i
        if(fields[0]===ty && fields[1]>tm) fields[1]=0
        if(!fields[1] || fields[2]>days(fields[0], fields[1]) || draftKey()>todayKey()) fields[2]=0
        const advance = part<2
        if(advance) part++
        draw()
        const focusTo = advance ? steps[part] : list.querySelector('[aria-pressed="true"]')
        focusTo?.focus({preventScroll:true})
        if (advance) dialog.querySelector('.birth-scroll').scrollTop = 0
      }
      list.append(cell)
    }
    const n = completedYears(draftKey(),today)
    id('birthApply').disabled = n===null
    id('birthPreview').textContent = n===null ? '请选择出生年月日' : '当前年龄：' + n + ' 岁'
  }
  function show(profile, commit) {
    onApply=commit
    const ty=Number(todayKey().slice(0,4))
    fields = completedYears(profile.birthday)===null ? [0,0,0] : profile.birthday.split('-').map(Number)
    lastYear = ty - Math.floor((ty-(fields[0] || ty))/pageSize)*pageSize
    part=0
    id('birthClear').hidden=profile.birthday == null || profile.birthday===''
    draw()
    if(typeof dialog.showModal==='function') dialog.showModal()
    else dialog.setAttribute('open','')
    dialog.querySelector('.birth-scroll').scrollTop=0
  }
  function dismiss() {
    if(!dialog.hasAttribute('open')) return false
    if(typeof dialog.close==='function') dialog.close()
    else dialog.removeAttribute('open')
    trigger.focus({preventScroll:true})
    return true
  }
  steps.forEach((el,i)=>{el.onclick=()=>{part=i;draw();dialog.querySelector('.birth-scroll').scrollTop=0}})
  id('birthEarlier').onclick=()=>{lastYear-=pageSize;draw()}
  id('birthLater').onclick=()=>{lastYear+=pageSize;draw()}
  id('birthCancel').onclick=dismiss
  id('birthClear').onclick=()=>{if(dismiss()) onApply(null)}
  id('birthApply').onclick=()=>{
    const key=draftKey()
    const n=completedYears(key)
    if(n===null){draw(); return}
    if(dismiss()) onApply(key)
  }
  dialog.addEventListener('cancel',e=>{e.preventDefault();dismiss()})
  dialog.addEventListener('click',e=>{if(e.target===dialog)dismiss()})
  dialog.addEventListener('keydown',e=>{
    if(e.key==='Escape'){e.preventDefault(); e.stopPropagation(); dismiss()}
  })
  window.leanBirthday=Object.freeze({age,render,show,dismiss})
})()

