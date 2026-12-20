'use strict'
;(()=>{
  const dom=(tag,cls,text)=>{
    const el=document.createElement(tag)
    if(cls)el.className=cls
    if(text!==undefined)el.textContent=text
    return el
  }
  function mount({grid,actions,progress,note,check,save,apply,onSave,onApply,onAlign,onRefresh,onIdle}){
    let view=null, choices=Object.create(null), saved=Object.create(null), busy=false, stale=false
    let confirming=false,confirmRow=null
    const cloud=dom('button','primary','跟云端保持一致'),review=dom('div','conflict-card'),lines=dom('ul')
    const confirmCloud=dom('button','primary','确认应用到这台电脑'),cancelCloud=dom('button','ghost-btn','取消')
    cloud.type=confirmCloud.type=cancelCloud.type='button'
    cloud.id='syncConflictAlignCloud';confirmCloud.id='syncConflictConfirmCloud'
    review.setAttribute('role','group');review.setAttribute('aria-label','确认跟云端保持一致')
    const controls=dom('div','conflict-controls')
    controls.append(cancelCloud,confirmCloud)
    review.append(dom('p','','下列变更仅应用到这台电脑。先备份，不上传；其他记录不动。'),lines,controls)
    cloud.hidden=review.hidden=true
    const rule=document.getElementById('syncRule')
    grid.after(cloud,review)
    const total=()=>view?.items?.filter(x=>x.canChoose).length||0
    const count=()=>Object.keys(choices).length
    const draftable=()=>{
      const counts=new Map()
      for(const x of view?.items||[])if(typeof x.evidence==='string')counts.set(x.evidence,1+(counts.get(x.evidence)||0))
      return (view?.items||[]).filter(x=>x.canChoose&&counts.get(x.evidence)===1)
    }
    const draftPayload=()=>Object.fromEntries(draftable().flatMap(x=>Object.hasOwn(choices,x.key)?[[x.key,choices[x.key]]]:[]))
    const dirty=()=>Object.keys({...draftPayload(),...saved}).some(k=>choices[k]!==saved[k])
    const setNote=(text,warning=false)=>{
      note.textContent=text
      note.dataset.warning=warning?'yes':'no'
    }
    function update(){
      const selectable=!!view?.id&&!stale&&total()>0
      const alignable=!!view?.id&&!stale&&Array.isArray(view.alignment?.lines)&&view.alignment.lines.length>0
      cloud.hidden=!alignable||confirming
      cloud.disabled=busy
      review.hidden=!alignable||!confirming
      confirmCloud.disabled=cancelCloud.disabled=busy
      if(rule)rule.hidden=!selectable
      actions.hidden=!selectable
      progress.textContent='已选 '+count()+'/'+total()+(selectable&&dirty()?' · 未保存草稿':'')
      const persistCount=Object.keys(draftPayload()).length
      save.disabled=!selectable||!persistCount||!dirty()||busy
      save.textContent='保存选择（'+persistCount+' 项）'
      apply.hidden=!view?.fullResolution
      apply.disabled=!selectable||!view.fullResolution||count()!==total()||busy
      grid.querySelectorAll('[data-scoped-apply]').forEach(btn=>{
        const selected=choices[btn.dataset.scopedApply]
        btn.disabled=busy||stale||!selected
        btn.textContent=selected==='remote'?'跟云端保持一致':selected==='local'?'应用这台电脑的选择':'应用这条选择'
      })
      check.disabled=busy
      grid.querySelectorAll('input').forEach(r=>r.disabled=busy||!selectable)
    }
    const chosen=Object.freeze(['local','remote'])
    const caption={local:'这台电脑',remote:'云端'}
    const isChoice=x=>chosen.includes(x)
    function fields(card,side,complete){
      const lines=dom('div','conflict-lines')
      const rows=Array.isArray(card.fields)?card.fields:[]
      const visible=complete?rows:rows.filter(f=>f.changed)
      if(!visible.length){lines.append(dom('span','',card[side]||'无可展示字段'));return lines}
      for(const item of visible){
        const line=dom('div','conflict-field')
        line.append(dom('strong','',item.label),dom('span','',item[side]))
        lines.append(line)
      }
      return lines
    }
    function render(result){
      const previous=new Map(draftable().filter(x=>Object.hasOwn(choices,x.key))
        .map(x=>[x.evidence,[choices[x.key],saved[x.key]]]))
      view=result
      stale=false
      confirming=false
      confirmRow=null
      lines.replaceChildren()
      for(const label of result?.alignment?.lines||[])lines.append(dom('li','',label))
      if(result?.alignment?.unresolved)lines.append(dom('li','','另有 '+result.alignment.unresolved+' 项仍待核对，不会改动。'))
      choices=Object.create(null)
      const supplied=result?.draft||{}
      if(view?.id)for(const item of view.items)
        if(Object.hasOwn(supplied,item.key)&&isChoice(supplied[item.key]))choices[item.key]=supplied[item.key]
      saved={...choices}
      if(view?.id)for(const item of draftable()){
        const prior=previous.get(item.evidence)
        if(item.canChoose&&prior&&prior[0]!==prior[1]&&isChoice(prior[0]))choices[item.key]=prior[0]
      }
      grid.replaceChildren()
      if(!result?.summary?.blocked){setNote(result?.notice||'记录状态待核对。');update();return}
      setNote(result.draftWarning||result.summary.notice||(result.alignment?'可把已核实的记录一次对齐到云端版本，其他记录不动。':!view.id?'有记录需要先核对：未改账，也未覆盖任何一端。':count()?'已恢复保存的草稿。':'先选择想保留的版本，可只保存部分选择。'))
      result.items?.forEach((item,i)=>{
        const group=dom('fieldset','conflict-card')
        group.append(dom('legend','',item.label||'记录 '+(i+1)))
        const row=dom('div','conflict-pair')
        for(const side of chosen){
          const box=dom(view.id&&item.canChoose?'label':'div','conflict-side')
          const title=dom('span','conflict-side-title')
          if(view.id&&item.canChoose&&(!item.allowed||item.allowed.includes(side))){
            const radio=dom('input')
            radio.type='radio'
            radio.name='sync-conflict-'+i
            radio.value=side
            radio.setAttribute('aria-label',caption[side])
            radio.checked=choices[item.key]===side
            radio.addEventListener('change',()=>{
              if(!radio.checked||busy)return
              confirmRow?.()
              choices[item.key]=side
              update()
              setNote(item.scoped?'选定了这条记录，可保存草稿或确认应用；不影响其他冲突。':count()===total()?'已选齐。点击「应用选择」后才会按这些选择处理冲突，并继续同步。':
                typeof item.evidence==='string'?'选择已记录在当前页，可点击「保存选择」。':'这条记录缺少稳定标识，只能在本次核对中选择。')
            })
            title.append(radio)
          }
          title.append(dom('span','',caption[side]),dom('span','choice-mark','已选'))
          box.append(title,fields(item,side,false))
          row.append(box)
        }
        group.append(row)
        if(view.id&&item.scoped){
          const button=dom('button','primary','应用这条选择'),defer=dom('button','ghost-btn','暂不处理')
          const confirm=dom('div','conflict-controls'),yes=dom('button','primary','确认应用这条记录')
          const cancel=dom('button','ghost-btn','返回')
          const explanation=dom('p','')
          let confirmedChoice=null
          button.type=defer.type=yes.type=cancel.type='button'
          button.dataset.scopedApply=item.key
          confirm.hidden=true
          confirm.append(explanation,cancel,yes)
          button.onclick=()=>{
            if(stale||busy||!choices[item.key])return
            confirmRow?.()
            confirmation(true)
          }
          const confirmation=show=>{
            confirmedChoice=show?choices[item.key]:null
            confirm.hidden=!show
            button.hidden=show
            if(show){
              confirmRow=()=>confirmation(false)
              explanation.textContent=(choices[item.key]==='remote'?item.remote:item.local)+'。只处理这一条。'
              cancel.focus()
            }else{confirmRow=null}
          }
          cancel.onclick=()=>{confirmation(false);button.focus();onIdle?.()}
          defer.onclick=()=>{
            confirmRow?.()
            if(saved[item.key])choices[item.key]=saved[item.key]
            else delete choices[item.key]
            group.querySelectorAll('input').forEach(r=>r.checked=r.value===choices[item.key])
            update()
            setNote('这条记录暂不处理，保留原有草稿，不会改动两端。')
            onIdle?.()
          }
          yes.onclick=()=>wrap(async()=>{
            const choice=confirmedChoice
            if(stale||!view?.id||choice!==choices[item.key]||!item.allowed?.includes(choice))return
            const active=view
            confirmation(false)
            const result=await onApply({id:active.id,choices:{[item.key]:choice}})
            if(result&&view===active)render({notice:'已应用这条选择。'})
          })
          const localControls=dom('div','conflict-controls')
          localControls.append(defer,button)
          group.append(localControls,confirm)
        }
        if(item.fields?.length){
          const details=dom('details','conflict-details')
          const more=dom('div','conflict-pair')
          details.append(dom('summary','','查看完整记录'),more)
          for(const side of chosen){
            const box=dom('div','conflict-side')
            box.append(dom('strong','conflict-side-title',caption[side]),fields(item,side,true))
            more.append(box)
          }
          group.append(details)
        }
        grid.append(group)
      })
      update()
    }
    async function wrap(fn){
      if(busy)return
      busy=true;update()
      try{await fn()}catch(e){setNote(e?.message||'处理失败，未改账。',true)}
      finally{busy=false;update();onIdle?.()}
    }
    cloud.onclick=()=>{
      if(busy||stale||!view?.id||!view.alignment)return
      if(dirty()){setNote('请先保存其他冲突的选择草稿。未修改记录。',true);return}
      confirming=true;update();cancelCloud.focus()
    }
    cancelCloud.onclick=()=>{confirming=false;update();cloud.focus();onIdle?.()}
    confirmCloud.onclick=()=>wrap(async()=>{
      if(stale||!view?.id||!confirming||!view.alignment||dirty())return
      const active=view
      confirming=false
      await onAlign({id:active.id})
    })
    check.onclick=()=>wrap(async()=>{
      if(dirty()&&!stale)throw Error('请先保存选择，再重新核对。')
      await onRefresh()
    })
    save.onclick=()=>wrap(async()=>{
      const chosenDraft=draftPayload()
      if(stale||!view?.id||!Object.keys(chosenDraft).length)return
      const active=view
      await onSave({id:active.id,choices:chosenDraft})
      if(view===active){saved=chosenDraft;setNote('草稿已保存。没有修改记录，也没有上传。')}
    })
    apply.onclick=()=>wrap(async()=>{
      if(stale||!view?.id||!view.fullResolution||count()!==total())return
      const active=view,result=await onApply({id:active.id,choices:{...choices}})
      if(result&&view===active){render({notice:'选择已应用。'})}
    })
    return Object.freeze({render,dirty,note:setNote,canReceive:()=>!confirming&&!confirmRow&&!busy,
      stale(message){stale=true;confirming=false;confirmRow?.();update();setNote(message,true)},
      forget(value){view=null;choices=Object.create(null);saved=Object.create(null);render(value)}
    })
  }
  window.LeanConflictUI=Object.freeze({mount})
})()
