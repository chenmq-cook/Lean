// No network or journal writes here. Only a user-reviewed text draft may cross the GPT bridge.
(() => {
  'use strict'
  const MAX=32000
  const labels={low:'低',medium:'中',high:'高',xhigh:'特高',max:'最高'}
  const templates=[
    ['饮食复盘','请根据我选中的记录分析饮食结构，区分记录不完整和真实变化。先说一个最值得注意的现象，再给两条容易做到的调整建议。'],
    ['运动回顾','请结合有记录的运动天数、时长和估算消耗，给出下周运动安排的思路。不要把漏记当作没运动，也不要用运动惩罚进食。'],
    ['体重趋势','请判断记录是否足以看出体重变化趋势，解释短期波动和长期变化的区别，列出下一步值得继续记录的指标。'],
    ['下周计划','请用已经提供的资料给我一份简单的下周计划，按饮食、活动和记录习惯列三件事。不设极端目标，资料不足时先指出缺口。']
  ]
  const scopes=[
    ['meals','饮食','日均热量与三大营养素'],
    ['exercises','运动','次数、时长和估算消耗'],
    ['weights','体重趋势','平均体重和首末变化'],
    ['goals','当前目标','含目标体重、热量和营养设置']
  ]
  const pick=(el,key)=>el.querySelector('[data-gpt-'+key+']')
  let ui
  function modal(title,html,actions,{dirty,onClose,kind=''}={}) {
    const el=document.createElement('dialog')
    el.className='lg-modal '+kind
    el.setAttribute('aria-label',title)
    el.innerHTML=`<header><h2>${title}</h2><button type="button" class="lg-x" aria-label="关闭" data-lg-close>×</button></header>
      <div class="lg-body">${html}</div><footer>${actions}</footer>`
    let asking=false
    function close(){
      if(!el.open)return
      el.close();el.remove();onClose?.()
    }
    async function requestClose(){
      if(asking)return
      if(dirty?.()){
        asking=true
        const ok=await confirmChoice('关闭 GPT 助手？','当前提问和回复不会保留。若已发送，关闭只能停止等待，不能撤回请求。','关闭助手')
        asking=false
        if(!ok)return
      }
      close()
    }
    el.addEventListener('keydown',e=>e.stopPropagation())
    el.addEventListener('cancel',e=>{e.preventDefault();requestClose()})
    el.querySelectorAll('[data-lg-close]').forEach(btn=>btn.onclick=requestClose)
    document.body.append(el);el.showModal()
    return {el,close,get:key=>pick(el,key)}
  }
  function confirmChoice(title,message,label){
    return new Promise(resolve=>{
      let ok=false
      const box=modal(title,'<p>'+message+'</p>','<button data-lg-close>取消</button><button class="lg-primary" data-gpt-accept>'+label+'</button>',
        {kind:'lg-confirm',onClose:()=>resolve(ok)})
      box.get('accept').onclick=()=>{ok=true;box.close()}
    })
  }
  function chooseSummary(add,days,ending){
    const box=modal('选择记录摘要',`
      <div class="lg-tools">
        <label>时间范围<select data-gpt-days aria-label="时间范围"><option value="1">仅当天</option><option value="7">近 7 天</option><option value="14">近 14 天</option><option value="30">近 30 天</option></select></label>
        <label>截至<input type="date" data-gpt-end aria-label="截至日期"></label>
        <button data-gpt-all>全选</button><button data-gpt-none>清空勾选</button>
      </div>
      <div class="lg-scopes" role="group" aria-label="记录范围">
        ${scopes.map(([key,name,hint])=>`<label><input type="checkbox" data-gpt-scope="${key}"><span><strong>${name}</strong><small>${hint}</small></span></label>`).join('')}
      </div>
      <label class="lg-detail"><input type="checkbox" data-gpt-daily>附上每日汇总和具体日期（可选）</label>
      <div class="lg-line"><strong>摘要全文</strong><span data-gpt-length class="lg-hint" role="status"></span></div>
      <textarea data-gpt-preview readonly rows="6" aria-label="摘要全文" placeholder="勾选后在本机预览。默认仅汇总，不附具体日期。"></textarea>
      <p class="lg-hint">不附名称、图片、动态、个人档案或自建库。勾选饮食或运动时，已记录的自建项目数值计入合计。插入后仍可编辑。</p>`,
      '<span role="status" data-gpt-alert class="lg-error"></span><button data-lg-close>取消</button><button data-gpt-apply class="lg-primary" disabled>插入提问框</button>',{kind:'lg-pick'})
    const {get}=box,checks=[...box.el.querySelectorAll('[data-gpt-scope]')]
    get('days').value=days;get('end').value=ending;get('end').max=ui.today()
    function update(){
      const selected=checks.filter(c=>c.checked).map(c=>c.dataset.gptScope)
      const period=selected.some(k=>k!=='goals')
      const preview=get('preview')
      preview.value='';get('alert').textContent=''
      get('end').disabled=get('days').disabled=selected.length>0&&!period
      get('daily').disabled=!period
      if(!period)get('daily').checked=false
      try {
        const end=period?get('end').value:ui.today()
        if(period&&(!end||!get('end').checkValidity()))throw Error('请选择不晚于今天的日期。')
        preview.value=ui.summarize({selected,days:Number(get('days').value),end,daily:get('daily').checked})
      } catch {get('alert').textContent='请检查日期和记录，再试一次。'}
      preview.scrollTop=0
      get('length').textContent=selected.length?'已选 '+selected.length+' 项 · '+preview.value.length+' 字符':'尚未勾选'
      get('apply').disabled=!preview.value
    }
    for(const c of [...checks,get('days'),get('end'),get('daily')])c.addEventListener('input',update)
    const all=value=>{for(const c of checks)c.checked=value;update()}
    get('all').onclick=()=>all(true)
    get('none').onclick=()=>all(false)
    get('apply').onclick=()=>{
      if(!get('preview').value)return
      if(!add(get('preview').value)){get('alert').textContent='提问和摘要合计不能超过 32,000 个字符。';return}
      box.close()
    }
    update()
  }
  function open(stats=false){
    const native=window.lean
    let live=true,busy=false,ready=false,checked=false,config,answer='',copied=false
    const box=modal('Lean · GPT 助手',`
      <div class="lg-line lg-setup-row"><span data-gpt-status role="status">正在检查本机设置…</span><button data-gpt-choose>选择 codex.exe</button></div>
      <details data-gpt-setup>
        <summary>首次使用 · 单独登录 Codex CLI</summary>
        <p>已通过 npm 安装 0.173.0？Lean 会在常用目录查找原生 codex.exe，无需降级。未找到时可手动选择。尚未安装可从 OpenAI 下载 Windows x64 版，解压后选择 codex-x86_64-pc-windows-msvc.exe 或 codex.exe。</p>
        <button data-gpt-release>复制官方下载页地址</button>
        <p>Lean 使用独立的 Lean-Codex 目录，不会沿用其他应用的登录。复制命令，在 PowerShell 中核对并运行，完成 ChatGPT 登录后回到这里刷新。</p>
        <textarea readonly rows="3" aria-label="登录命令" data-gpt-command></textarea>
        <div class="lg-line"><button data-gpt-setup-copy>复制登录命令</button><button data-gpt-refresh>刷新</button></div>
      </details>
      <div class="lg-models">
        <label>模型<select data-gpt-model aria-label="模型"></select></label>
        <label>推理强度<select data-gpt-effort aria-label="推理强度"></select></label>
      </div>
      <div class="lg-templates">${templates.map(([t],i)=>`<button data-template="${i}">${t}</button>`).join('')}</div>
      <div class="lg-line"><strong>本次发送的内容</strong><span class="lg-hint" data-gpt-count></span></div>
      <textarea rows="5" data-gpt-input aria-label="本次发送的内容" maxlength="32000" spellcheck="false" placeholder="直接提问，或选上面的模板，再按需加入记录摘要。"></textarea>
      <div class="lg-line"><button class="lg-add" data-gpt-advice>＋ 选择记录摘要</button><button data-gpt-clear>清空内容</button></div>
      <p class="lg-hint">默认不带记录。确认发送后，Codex 会将上框文字交给 OpenAI 处理，并使用你的账号额度。每次独立提问，不自动带上次回复。</p>
      <div class="lg-result" hidden data-gpt-result><div class="lg-line"><strong>建议草稿</strong><button data-gpt-copy>复制回复</button></div>
        <div tabindex="0" data-gpt-output></div><small>仅供参考，不作医学诊断。不会改动记录或目标。关闭后 Lean 不保留对话。</small></div>`,
      '<span class="lg-message" role="status" data-gpt-message></span><button data-gpt-cancel hidden>停止</button><button data-gpt-send class="lg-primary" disabled>确认并发送…</button>',{
        dirty:()=>!!(busy||(answer&&!copied)||input.value.trim()),onClose:()=>{live=false;if(busy)native.gptCancel().catch(()=>{})}
      })
    const {get}=box,input=get('input'),model=get('model'),effort=get('effort'),send=get('send'),message=get('message')
    const presets=box.el.querySelectorAll('[data-template]')
    function tell(text='',error=false){message.textContent=text;message.classList.toggle('lg-error',error)}
    async function copy(text){
      try{await navigator.clipboard.writeText(text);tell('已复制');return true}
      catch{tell('复制失败，请选中文字后按 Ctrl+C。',true);return false}
    }
    function update(){
      get('count').textContent=input.value.length.toLocaleString('zh-CN')+' / 32,000'
      send.disabled=!ready||busy||!input.value.trim()||!model.value||!effort.value||input.value.length>MAX
      send.hidden=busy;get('cancel').hidden=!busy
      input.readOnly=busy
      model.disabled=effort.disabled=!ready||busy
      for(const b of presets)b.disabled=busy
      get('advice').disabled=busy
      get('clear').disabled=busy||!input.value
      for(const b of ['choose','refresh','copy','setup-copy','release'])get(b).disabled=busy||!checked
      get('setup-copy').disabled ||= !config?.setup
    }
    function refreshEfforts(){
      const previous=effort.value
      const levels=config?.models.find(x=>x.id===model.value)?.efforts||[]
      effort.replaceChildren(...levels.map(id=>new Option((labels[id]||id)+' · '+id,id)))
      if(levels.includes(previous))effort.value=previous
      else if(levels.includes('medium'))effort.value='medium'
      update()
    }
    model.onchange=refreshEfforts;effort.onchange=update;input.oninput=update
    async function detect(choose=false){
      if(busy)return
      checked=ready=false;update()
      const line=get('status')
      try{
        const info=await native.gptStatus(choose)
        if(!live)return
        config=info
        const previous=model.value
        model.replaceChildren(...info.models.map(x=>new Option(x.id,x.id)))
        if(info.models.some(x=>x.id===previous))model.value=previous
        ready=info.available&&info.models.length>0
        line.textContent=info.notice||(ready?'已找到 Codex CLI · 账号支持以实际调用为准':'请先选择官方原生 codex.exe')
        line.title=info.name||''
        get('command').value=info.setup||'请先选择可用的 codex.exe。'
        if(info.version)get('setup').querySelector('summary').textContent='首次使用 · 登录 Codex CLI（适配 '+info.version+'）'
        refreshEfforts();tell()
      }catch(e){
        if(!live)return
        line.textContent='暂不可用'
        tell(native?.gptStatus?e.message:'请使用 Lean Windows 桌面端。',true)
      }finally{checked=true;if(live)update()}
    }
    function add(text){
      if(!live||busy||typeof text!=='string')return false
      const next=(input.value?input.value+'\n\n':'')+text
      if(next.length>MAX)return false
      input.value=next;update();input.scrollTop=input.scrollHeight;return true
    }
    get('release').onclick=()=>copy('https://github.com/openai/codex/releases/tag/rust-v0.173.0')
    get('setup-copy').onclick=()=>config?.setup&&copy(config.setup)
    get('choose').onclick=()=>detect(true);get('refresh').onclick=()=>detect()
    get('clear').onclick=()=>{input.value='';update();input.focus()}
    get('advice').onclick=()=>chooseSummary(add,stats?ui.period():7,stats?ui.today():ui.date())
    for(const b of presets)b.onclick=()=>{if(!add(templates[Number(b.dataset.template)][1]))tell('提问不能超过 32,000 个字符。',true);else input.focus()}
    get('copy').onclick=async()=>{const current=answer;if(current&&await copy(current)&&current===answer)copied=true}
    get('cancel').onclick=async()=>{
      if(!busy)return
      tell('正在停止…')
      try{await native.gptCancel()}catch{tell('未能停止，请重试。',true)}
    }
    send.onclick=async()=>{
      if(busy||send.disabled)return
      if(answer&&!copied&&!await confirmChoice('重新提问？','新回复将替换当前草稿，建议先复制需要保留的内容。','继续'))return
      if(!live||busy)return
      busy=true;update();tell('正在等待确认或生成回复…')
      const request={model:model.value,effort:effort.value,text:input.value}
      try{
        const result=await native.gptRun(request)
        if(!live)return
        if(!result){tell('已取消');return}
        answer=result;copied=false
        get('output').textContent=answer
        get('result').hidden=false;get('result').scrollIntoView({block:'nearest'})
        tell('已生成 · '+request.model+' / '+request.effort)
      }catch(e){if(live)tell(e.message,true)}
      finally{busy=false;if(live)update()}
    }
    detect()
  }
  window.LeanGPT=Object.freeze({init(context){
    ui=context
    for(const b of document.querySelectorAll('[data-gpt-open],[data-gpt-stats]')){
      b.hidden=false;b.onclick=()=>open(b.hasAttribute('data-gpt-stats'))
    }
  }})
})()
