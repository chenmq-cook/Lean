/* Lean account presentation only. No network, storage, credentials or account APIs. */
;(() => {
  'use strict'
  const states=Object.freeze({
    signedout:['同步未开启','登录后，两台设备的记录会自动同步。','登录同步','先在本机记录'],
    offline:['仅在本机','记录保存在这台设备。需要同步时，可以再登录。','登录同步',''],
    unavailable:['仅在本机','当前版本暂不支持联网同步。记录仍可在这台设备查看。','查看说明',''],
    checking:['正在核对','正在确认账号和同步状态。你可以继续查看本机记录。','查看状态',''],
    syncing:['正在同步','本机记录已保留，正在与另一台设备同步。','查看状态',''],
    synced:['已同步','这台设备的记录已同步。','账号与同步',''],
    reconnecting:['等待联网','本机记录已保留。连接恢复后会继续尝试同步。','查看状态',''],
    signedin:['已登录','记录有改动时会自动同步。','账号与同步',''],
    expired:['登录已失效','本机记录仍在。重新登录后可继续同步。','重新登录','先在本机记录'],
    attention:['同步需处理','本机记录仍在。查看详情后再决定下一步。','查看详情',''],
  })
  const mountKeys=new WeakMap()
  const helperKeys=new WeakMap()
  const normalize=s=>typeof s==='string'?{state:s}:(s??{})
  function child(parent,tag,className,value){
    const el=document.createElement(tag)
    if(className)el.className=className
    if(value!==undefined)el.textContent=value
    parent.append(el)
    return el
  }
  function makeIcon(box){
    const N='http://www.w3.org/2000/svg'
    const svg=document.createElementNS(N,'svg')
    svg.setAttribute('viewBox','0 0 24 24');svg.setAttribute('fill','none')
    svg.setAttribute('aria-hidden','true');svg.setAttribute('focusable','false')
    const path=document.createElementNS(N,'path')
    path.setAttribute('d','M4.5 8.5h13.7m-3.9-4 4 4-4 4m5.2 3H5.8m3.9-4-4 4 4 4')
    path.setAttribute('stroke','currentColor');path.setAttribute('stroke-width','1.75')
    path.setAttribute('stroke-linecap','round');path.setAttribute('stroke-linejoin','round')
    svg.append(path);box.append(svg)
  }
  function attachPanel(panel){
    if(!panel?.querySelector)throw new TypeError('Expected a Lean account panel')
    if(helperKeys.has(panel))return helperKeys.get(panel)
    const viewport=window.visualViewport
    let timer=0,opened=null
    const inputs='input:not([type="hidden"]),textarea,[contenteditable="true"]'
    const inPanel=node=>node?.nodeType===1&&panel.contains(node)
    function canScroll(el){
      return el.scrollHeight>el.clientHeight+1&&/^(auto|scroll|overlay)$/.test(getComputedStyle(el).overflowY)
    }
    function bounds(active){
      const v=viewport||{offsetTop:0,height:innerHeight}
      let top=v.offsetTop+12,bottom=v.offsetTop+v.height-12
      for(let e=active.parentElement;e&&e!==document.documentElement;e=e.parentElement){
        if(!canScroll(e))continue
        const r=e.getBoundingClientRect()
        top=Math.max(top,r.top+8);bottom=Math.min(bottom,r.bottom-8)
      }
      return [top,bottom]
    }
    function reveal(node,includeHint=true){
      if(!inPanel(node)||!node.getClientRects().length)return false
      const [t,b]=bounds(node),  r=node.getBoundingClientRect()
      if(b<=t)return false
      let bottom=r.bottom
      if(includeHint){
        for(const id of (node.getAttribute('aria-describedby')||'').trim().split(/\s+/)){
          const note=id&&panel.ownerDocument.getElementById(id)
          if(!inPanel(note)||!note.getClientRects().length)continue
          const box=note.getBoundingClientRect()
          const candidate=Math.max(bottom,box.bottom)
          if(box.top>=r.top-4&&candidate-r.top<b-t)bottom=candidate
        }
      }
      // When there is room, show submit controls together with the focused
      // field and its inline message. Otherwise leave the whole form scrollable.
      const group=node.closest('[data-lean-account-form]')?.querySelector('[data-lean-account-actions]')
      if(inPanel(group)&&group.getClientRects().length){
        const box=group.getBoundingClientRect()
        if(box.top>=r.top&&box.bottom-r.top<=b-t)
          bottom=Math.max(bottom,box.bottom)
      }
      let dy=r.top<t?r.top-t:bottom>b?bottom-b:0
      if(Math.abs(dy)<2)return true
      for(let e=node.parentElement;e&&e!==document.documentElement&&Math.abs(dy)>1;e=e.parentElement){
        if(!canScroll(e))continue
        const y=e.scrollTop
        e.scrollTop+=dy
        dy-=e.scrollTop-y
      }
      if(Math.abs(dy)>1)window.scrollBy(0,dy)
      return true
    }
    function viewportChanged(){
      clearTimeout(timer)
      const active=document.activeElement
      if(inPanel(active)&&active.matches(inputs)){
        timer=setTimeout(()=>{if(document.activeElement===active)reveal(active)},95)
      }
    }
    function onFocus(e){
      if(e.target.matches?.(inputs))viewportChanged()
    }
    function markOpener(btn){opened=btn?.isConnected?btn:null}
    function returnToOpener(){
      if(opened?.isConnected&&opened.getClientRects().length&&!opened.disabled)opened.focus({preventScroll:true})
      opened=null
    }
    panel.addEventListener('focusin',onFocus)
    viewport?.addEventListener('resize',viewportChanged,{passive:true})
    window.addEventListener('resize',viewportChanged,{passive:true})
    const api=Object.freeze({reveal,markOpener,returnToOpener,destroy(){
      clearTimeout(timer)
      panel.removeEventListener('focusin',onFocus)
      viewport?.removeEventListener('resize',viewportChanged)
      window.removeEventListener('resize',viewportChanged)
      helperKeys.delete(panel)
    }})
    helperKeys.set(panel,api)
    return api
  }
  function mount(options={}){
    const home=options.home??document.querySelector('[data-lean-account-home]')
    const panel=options.panel??document.querySelector('[data-lean-account-panel]')
    if(!home?.replaceChildren)throw new TypeError('Missing [data-lean-account-home]')
    if(mountKeys.has(home))return mountKeys.get(home)
    if(typeof options.open!=='function')throw new TypeError('Lean account entry needs an existing-route open callback')
    const canOffline=typeof options.offline==='function'
    home.classList.add('leanAcct')
    home.replaceChildren()
    const top=child(home,'div','leanAcct-top')
    const icon=child(top,'span','leanAcct-icon')
    makeIcon(icon)
    const copy=child(top,'div','leanAcct-copy')
    child(copy,'div','leanAcct-category','账号与同步')
    const live=child(copy,'div','leanAcct-state')
    live.setAttribute('role','status');live.setAttribute('aria-atomic','true')
    const name=child(live,'span','leanAcct-pill')
    const desc=child(live,'p','leanAcct-note')
    const controls=child(home,'div','leanAcct-actions')
    const primary=child(controls,'button','leanAcct-button leanAcct-primary')
    const offline=child(controls,'button','leanAcct-button leanAcct-secondary')
    primary.type=offline.type='button'
    const view=attachPanelIfAny()
    function attachPanelIfAny(){return panel?attachPanel(panel):null}
    let selected='signedout'
    function update(status){
      const p=normalize(status)
      const next=typeof p.state==='string'&&Object.hasOwn(states,p.state)?p.state:'signedout'
      selected=next
      const values=states[next]
      home.dataset.state=next
      const set=(el,v)=>{if(el.textContent!==v)el.textContent=v}
      set(name,values[0]);set(desc,values[1])
      set(primary,values[2]);set(offline,values[3])
      offline.hidden=!values[3]||!canOffline
    }
    function action(e){
      view?.markOpener(e.currentTarget)
      options.open(selected)
    }
    primary.addEventListener('click',action)
    function stay(){options.offline();update('offline')}
    if(canOffline)offline.addEventListener('click',stay)
    const api=Object.freeze({update,panel:view,destroy(){
      primary.removeEventListener('click',action)
      if(canOffline)offline.removeEventListener('click',stay)
      view?.destroy()
      home.replaceChildren();home.classList.remove('leanAcct')
      delete home.dataset.state
      mountKeys.delete(home)
    }})
    mountKeys.set(home,api)
    update(options.status)
    return api
  }
  window.LeanAccountUI=Object.freeze({mount,attachPanel})
})()
