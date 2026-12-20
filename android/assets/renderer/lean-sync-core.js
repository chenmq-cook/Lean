/* Lean v3 merge. Only accepts parsed JSON. No I/O, account, network or clock. */
;(function(root,make) {
  'use strict'
  const api=make()
  if(typeof module==='object'&&module.exports) module.exports=api
  else root.LeanSyncCore=api
})(globalThis,function(){
  'use strict'
  const has=(o,k)=>Object.prototype.hasOwnProperty.call(o,k)
  const obj=o=>o!==null&&typeof o==='object'&&!Array.isArray(o)
  const text=v=>typeof v==='string'&&v.trim()!==''
  const num=v=>Number.isFinite(v)&&Math.abs(v)<=Number.MAX_SAFE_INTEGER
  const day=s=>typeof s==='string'&&/^\d{4}-\d\d-\d\d$/.test(s)&&Number.isFinite(Date.parse(s))&&new Date(s).toISOString().slice(0,10)===s
  const pick=(v,keys)=>Object.fromEntries(keys.filter(k=>has(v,k)).map(k=>[k,v[k]]))
  const copy=o=>JSON.parse(JSON.stringify(o))
  function fail(reason,table='snapshot',id=''){
    const err=new Error(reason)
    err.issue={table,id,reason}
    throw err
  }
  function canonical(o,depth=0){
    if(depth>64) fail('too-deep')
    if(o===null||typeof o==='boolean'||typeof o==='string'||num(o)) return JSON.stringify(o)
    if(Array.isArray(o)){
      const parts=[]
      for(let i=0;i<o.length;i++) parts.push(canonical(o[i],depth+1))
      return '['+parts.join(',')+']'
    }
    if(!obj(o)||Object.prototype.toString.call(o)!=='[object Object]') fail('unsafe-json')
    return '{'+Object.keys(o).sort().map(k=>{
      if(['__proto__','prototype','constructor'].includes(k)) fail('unsafe-key')
      return JSON.stringify(k)+':'+canonical(o[k],depth+1)
    }).join(',')+'}'
  }
  const eq=(a,b)=>a===b||(a!==undefined&&b!==undefined&&canonical(a)===canonical(b))
  // Synchronous SHA-256 for local-file WebViews, used only as a checksum.
  const K=[
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
  ]
  const rot=(a,b)=>(a>>>b)|(a<<(32-b))
  function hash(o){
    const msg=new TextEncoder().encode(canonical(o))
    const buf=new Uint8Array(Math.ceil((msg.length+9)/64)*64)
    buf.set(msg);buf[msg.length]=128
    const view=new DataView(buf.buffer)
    view.setUint32(buf.length-8,Math.floor(msg.length/0x20000000))
    view.setUint32(buf.length-4,msg.length*8)
    const w=new Uint32Array(64)
    const s=new Uint32Array([0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19])
    for(let off=0;off<buf.length;off+=64){
      for(let i=0;i<16;i++)w[i]=view.getUint32(off+i*4)
      for(let i=16;i<64;i++){
        const x=w[i-15],y=w[i-2]
        w[i]=w[i-16]+(rot(x,7)^rot(x,18)^(x>>>3))+w[i-7]+(rot(y,17)^rot(y,19)^(y>>>10))
      }
      let [a,b,c,d,e,f,g,h]=s
      for(let i=0;i<64;i++){
        const t=h+(rot(e,6)^rot(e,11)^rot(e,25))+((e&f)^(~e&g))+K[i]+w[i]
        const v=(rot(a,2)^rot(a,13)^rot(a,22))+((a&b)^(a&c)^(b&c))
        h=g;g=f;f=e;e=(d+t)>>>0;d=c;c=b;b=a;a=(t+v)>>>0
      }
      s[0]+=a;s[1]+=b;s[2]+=c;s[3]+=d;s[4]+=e;s[5]+=f;s[6]+=g;s[7]+=h
    }
    return Array.from(s,x=>x.toString(16).padStart(8,'0')).join('')
  }
  const fields={
    meals:'date ts meal name grams servings unit kcal carbs fat protein'.split(' '),
    exercises:'date ts name minutes qty unit kcal'.split(' '),
    weights:['date','kg'],customFoods:'n k c f p g'.split(' '),
    customExercises:'n per kcalPer unit kcalPerHour'.split(' '),
    feed:['ts','text','kg'],favorites:[]
  }
  const required=['meals','exercises','weights','customFoods']
  const tables=Object.keys(fields)
  const pf='sex age birthday height activity tdeeOverride deficit exerciseCredit proTarget carbTarget carbRange kcalFuzz kcalLow targetWeight'.split(' ')
  const gf='baseline deficit exerciseCredit kcalFuzz kcalLow'.split(' ')
  const strings=new Set(['date','name','meal','unit','text','n'])
  const unsafe=/(?:data:\s*(?:image|application)\/|file:\/\/|content:\/\/|\b[a-z]:[\\/]|^\\\\|^\/(?:storage|home|data|sdcard|users|tmp)\/|\bbearer\s+\S+)/i
  const secret=/(?:password|credential|authorization|token|secret|privatekey|apikey|localpath|filepath|photopath|cookie|sessionkey|private_key|api_key|(?:^|_)(?:photo|img|images|photos|path|base64|attachments?|auth|session)(?:$|_))/i
  function safeWire(v){
    if(typeof v==='string'&&unsafe.test(v))fail('unsafe-wire-value')
    if(Array.isArray(v)){for(const x of v)safeWire(x)}
    else if(obj(v))for(const k of Object.keys(v)){
      if(/^(?:tombstones?|deleted_?at|is_?deleted|_?sync(?:meta|version)?|schema_?version)$/i.test(k))fail('unsupported-protocol')
      if(unsafe.test(k)||(secret.test(k)&&v[k]!==''&&v[k]!==null))fail('unsupported-private-field')
      safeWire(v[k])
    }
  }
  function validate(d,remote){
    canonical(d)
    if(!obj(d)||d.version!==3)fail('unsupported-version')
    if(remote){if(has(d,deferredKey))fail('unsupported-private-field');safeWire(d)}
    for(const t of tables)if((required.includes(t)||has(d,t))&&!Array.isArray(d[t]))fail('invalid-table',t)
    for(const t of ['profile','goalHistory'])if(has(d,t)&&!obj(d[t]))fail('invalid-object',t)
    const p=d.profile||{}
    for(const k of pf)if(has(p,k)){
      const v=p[k]
      const valid=k==='birthday'?v===null||day(v):k==='sex'?['male','female'].includes(v):
        (v===null&&['tdeeOverride','targetWeight','proTarget'].includes(k))||
        (num(v)&&(k==='deficit'||v>=0)&&(k!=='exerciseCredit'||v<=1)&&(k!=='kcalLow'||v<=100))
      if(!valid)fail('invalid-profile','profile',k)
    }
    if(has(p,'calTarget'))fail('unmigrated-profile','profile')
    for(const [date,g] of Object.entries(d.goalHistory||{})){
      if(!day(date)||!(g===null||(obj(g)&&gf.every(k=>num(g[k])&&(k==='deficit'||g[k]>=0))&&g.exerciseCredit<=1&&g.kcalLow<=100)))fail('invalid-goal','goalHistory')
    }
  }
  function body(t,row){
    if(t==='favorites'){if(!text(row))fail('invalid-favorite',t);return row}
    if(!obj(row))fail('invalid-item',t)
    const out=pick(row,fields[t])
    if(fields[t].includes('date')&&!day(out.date))fail('invalid-date',t)
    for(const [k,v] of Object.entries(out)){
      if(strings.has(k)){
        if(typeof v!=='string'||(['date','unit','meal'].includes(k)&&/[<>]/.test(v)))fail('invalid-text',t)
      }else if(v===null&&t==='feed'&&k==='kg')continue
      else if(!num(v)||v<0)fail('invalid-number',t)
    }
    if(t==='weights'){
      if(!num(out.kg))fail('invalid-weight',t)
      if(out.kg===0)return null
    }
    if(t.startsWith('custom')&&!text(out.n))fail('invalid-name',t)
    if(t==='feed'&&!text(out.text))return null
    if((t==='meals'||t==='exercises')&&!text(out.name)&&!['kcal','grams','servings','carbs','protein','fat','minutes','qty'].some(k=>out[k]>0))return null
    return out
  }
  function index(d,t){
    const rows=d[t]||[],idx=new Map(),counts=new Map(),blank=new Map()
    const natural=t==='weights'||t==='favorites'
    for(let i=0;i<rows.length;i++){
      const raw=rows[i],value=body(t,raw)
      const explicit=natural||(has(raw,'id')&&raw.id!==null&&raw.id!=='')
      if(explicit&&!natural&&!((text(raw.id)&&raw.id.length<=256&&!unsafe.test(raw.id))||Number.isSafeInteger(raw.id)))fail('invalid-id',t)
      let key=t==='weights'?raw.date:t==='favorites'?raw:explicit?String(raw.id):null
      if(value===null){
        if(key!==null){if(blank.has(key))fail('duplicate-id',t,key);blank.set(key,i)}
        continue
      }
      if(!explicit){
        const sig=hash([t,value]),nth=(counts.get(sig)||0)+1
        counts.set(sig,nth);key='legacy-sync-'+sig+'-'+nth
      }
      if(idx.has(key))fail('duplicate-id',t,key)
      idx.set(key,{value,i,explicit,id:natural?null:explicit?raw.id:key})
    }
    for(const key of blank.keys())if(idx.has(key))fail('duplicate-id',t,key)
    return {idx,blank}
  }
  // Match a previously imported ID only when an ID-less counterpart is unique.
  // Existing distinct IDs never collapse simply because two meals look alike.
  function align(t,left,right){
    const other=new Map(),pending=new Map()
    for(const [key,row] of left.idx)if(!row.explicit&&!right.idx.has(key)){
      const s=canonical(row.value)
      if(!pending.has(s))pending.set(s,[])
      pending.get(s).push(row)
    }
    if(!pending.size)return
    for(const [key,row] of right.idx)if(row.explicit&&!left.idx.has(key)){
      const s=canonical(row.value)
      if(!other.has(s))other.set(s,[])
      other.get(s).push(row)
    }
    for(const [s,missing] of pending){
      const known=other.get(s)
      if(!known)continue
      if(known.length!==1||missing.length!==1)fail('ambiguous-legacy',t)
      const row=missing[0],key=String(known[0].id)
      if(left.blank.has(key))fail('duplicate-id',t,key)
      left.idx.delete(row.id);row.id=known[0].id;row.explicit=true;left.idx.set(key,row)
    }
  }
  const wire=row=>row.id===null?row.value:{...row.value,id:row.id}
  function project(d){
    validate(d,false)
    const out={version:3}
    for(const t of tables)if(has(d,t))out[t]=Array.from(index(d,t).idx.values(),wire)
    if(d.profile)out.profile=pick(d.profile,pf)
    if(d.goalHistory)out.goalHistory=Object.fromEntries(Object.entries(d.goalHistory).map(([k,g])=>[k,g===null?null:pick(g,gf)]))
    safeWire(out)
    return out
  }
  function stage(d,t,side,key,row){
    const old=side.idx.get(key),slot=old?old.i:side.blank.get(key)
    if(slot!==undefined&&!old&&t!=='weights')fail('blank-collision',t,key)
    if(!has(d,t))d[t]=[]
    const list=d[t],value=wire(row)
    if(slot===undefined){list.push(value);return}
    if(t==='favorites')return
    const prev=list[slot]
    // Preserve original device extensions on their own replica only.
    for(const name of fields[t])if(!has(value,name))delete prev[name]
    Object.assign(prev,value)
  }
  function checkExtras(base,remote,managed,t,id=''){
    for(const k of Object.keys(base||{})){
      if(managed.includes(k)||t==='customFoods'&&k==='uses'||base[k]===''||base[k]===null)continue
      if(!remote||!has(remote,k)||remote[k]===null)fail('missing-extension',t,id)
    }
  }
  function adoptFreshDevice(l,r,today){
    const defaults={sex:'male',age:25,height:175,activity:1.375,tdeeOverride:null,deficit:500,
      exerciseCredit:0.8,proTarget:null,carbTarget:150,carbRange:25,kcalFuzz:100,kcalLow:70,targetWeight:null}
    if(!day(today)||!eq(l.profile,defaults)||tables.some(t=>l[t]?.length)||
        Object.keys(l.tipByDate||{}).length||has(l,'legacyFavorites'))return false
    const keys=Object.keys(l.goalHistory||{})
    const factoryGoal={baseline:Math.round((10*70+6.25*175-5*25+5)*1.375),deficit:500,
      exerciseCredit:0.8,kcalFuzz:100,kcalLow:70}
    if(keys.length&&(keys.length!==1||keys[0]!==today||!eq(l.goalHistory[today],factoryGoal)))return false
    if(!Object.keys(r.goalHistory||{}).length&&!Object.keys(r.profile||{}).length)return false
    l.profile={...defaults,...pick(r.profile||{},pf)}
    if(keys.length)delete l.goalHistory[today]
    return true
  }
  function profiles(b,l,r,choose){
    for(const k of pf){
      const v=choose('profile',k,b.profile?.[k],l.profile?.[k],r.profile?.[k])
      if(v!==undefined){
        if(!l.profile)l.profile={}
        if(!r.profile)r.profile={}
        l.profile[k]=r.profile[k]=v
      }else if(b.profile&&has(b.profile,k)&&!(r.profile&&has(r.profile,k))&&
          eq(l.profile?.[k],b.profile[k])&&l.profile){
        // Cloud dropped the field and local never diverged: drop it here
        // too, or the next plan would push the stale value back.
        delete l.profile[k]
      }
    }
  }
  function goals(b,l,r,choose,issue){
    const a=b.goalHistory||{},x=l.goalHistory||{},y=r.goalHistory||{}
    const keys=[...new Set([...Object.keys(a),...Object.keys(x),...Object.keys(y)])].sort()
    // A goal owns an interval until the next change. Compare active intervals.
    let bv,lv,rv,be,le,re
    const allowed=g=>g===null?null:pick(g,gf)
    for(const k of keys){
      const prev=[bv,lv,rv,be,le,re]
      if(has(a,k)){bv=allowed(a[k]);be=[k,a[k]]}
      if(has(x,k)){lv=allowed(x[k]);le=[k,x[k]]}
      if(has(y,k)){rv=allowed(y[k]);re=[k,y[k]]}
      // Cloud deleted this marker and the local copy is unchanged from
      // the base (or both sides already deleted it): follow the
      // deletion, or the stale local marker resurrects on a later
      // upload. Rebase the active interval to the previous marker on
      // every side. A locally diverged marker is a genuine conflict
      // and stays below.
      if(has(a,k)&&!has(y,k)&&(!has(x,k)||eq(allowed(x[k]),allowed(a[k])))){
        if(has(x,k))delete x[k]
        ;[bv,lv,rv,be,le,re]=prev
        continue
      }
      if(has(a,k)&&(!has(x,k)||!has(y,k))){issue('goalHistory',k,'missing-marker');continue}
      if(has(a,k))checkExtras(a[k],y[k],gf,'goalHistory',k)
      if(obj(bv)&&(lv===null||rv===null)){issue('goalHistory',k,'empty-marker');continue}
      const g=choose('goalHistory',k,bv,lv,rv,[be,le,re])
      if(g===undefined)continue
      for(const history of [x,y]){
        if(g===null){
          if(obj(history[k])&&Object.keys(history[k]).some(f=>!gf.includes(f)))issue('goalHistory',k,'opaque-marker')
          history[k]=null
        }else history[k]={...history[k],...g}
      }
    }
    if(keys.length){l.goalHistory=x;r.goalHistory=y}
  }
  const tableNames={
    meals:'饮食',exercises:'运动',weights:'体重',feed:'动态',customExercises:'自建运动',
    customFoods:'自建食物',favorites:'常吃',goalHistory:'历史目标',profile:'个人设置'
  }
  const fieldNames={
    date:'日期',ts:'记录时间',meal:'餐次',name:'名称',grams:'克数',servings:'份数',unit:'单位',kcal:'热量',
    carbs:'碳水',fat:'脂肪',protein:'蛋白质',kg:'体重',minutes:'分钟',qty:'数量',n:'名称',
    k:'热量',c:'碳水',f:'脂肪',p:'蛋白质',g:'克数',per:'每单位数量',kcalPer:'每单位消耗',
    kcalPerHour:'每小时消耗',text:'内容',sex:'性别',age:'年龄',birthday:'生日',height:'身高',
    activity:'活动系数',tdeeOverride:'手填消耗',deficit:'热量缺口',exerciseCredit:'运动抵扣比例',
    proTarget:'蛋白质目标',carbTarget:'碳水目标',carbRange:'碳水范围',kcalFuzz:'热量浮动',
    kcalLow:'低热量阈值',targetWeight:'目标体重',baseline:'基础消耗'
  }
  const labels={breakfast:'早餐',lunch:'午餐',dinner:'晚餐',snack:'加餐',male:'男',female:'女'}
  function shown(v,k,full=false){
    if(v===null)return '未设定'
    if(v===undefined)return '缺失'
    if(typeof v==='string'&&unsafe.test(v))return '内容含本机引用，已隐藏'
    if((k==='meal'||k==='sex')&&has(labels,v))return labels[v]
    // Plain text for textContent only; never return a path, a photo or a raw extension.
    if(k==='ts'&&Number.isSafeInteger(v)&&v>=0){
      const d=new Date(v),p=n=>String(n).padStart(2,'0')
      if(Number.isFinite(d.getTime()))return p(d.getMonth()+1)+'月'+p(d.getDate())+'日 '+p(d.getHours())+':'+p(d.getMinutes())+':'+p(d.getSeconds())
    }
    if(num(v)&&['kcal','k','kcalPer','kcalPerHour','baseline','deficit','kcalFuzz','tdeeOverride'].includes(k))
      return v+' kcal'
    if(num(v)&&['kg','targetWeight'].includes(k))return v+' kg'
    const safe=String(v).replace(/[\x00-\x1f\u202a-\u202e\u2066-\u2069]/g,' ')
    return full?safe:safe.slice(0,300)
  }
  function describe(table,id,v,other){
    if(!obj(v))return shown(v,id)
    const keys=Object.keys(v).filter(k=>has(fieldNames,k)&&!(k==='ts'&&eq(v[k],other?.[k]))).sort((a,b)=>
      Number(eq(v[a],other?.[a]))-Number(eq(v[b],other?.[b])))
    const values=keys.map(k=>fieldNames[k]+' '+shown(v[k],k))
    if(table==='goalHistory') values.unshift('基础预算 '+Math.max(0,v.baseline-v.deficit)+' kcal')
    return values.join(' · ').slice(0,650)
  }
  // UI-only evidence. Never use this to authorize a merge; the fresh ticket's
  // original decision key is still required and remains snapshot-bound.
  const uuid=/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i
  function decisionEvidence(table,id,reason,values){
    const safeId=v=>Number.isSafeInteger(v)||(typeof v==='string'&&v.length>0&&v.length<=256&&!unsafe.test(v))
    if(!['profile','goalHistory','favorites'].includes(table) &&
      values.some(v=>v!==undefined&&(!obj(v)||!safeId(v.id)||(table==='weights'&&!uuid.test(String(v.id))))))return null
    const encode=v=>v===undefined?[0]:[1,v]
    try{return {record:hash(['draft-record-v1',table,id,reason]),
      fingerprint:hash(['draft-values-v1',table,id,reason,...values.map(encode)])}}
    catch{return null} // Legacy/opaque input is selectable only this round.
  }
  function decisionFields(table,id,left,right){
    const out=[]
    if(!obj(left)&&!obj(right)){
      out.push({label:fieldNames[id]||'记录',local:shown(left,id),remote:shown(right,id),different:true})
    }else{
      const keys=[...new Set([...Object.keys(obj(left)?left:{}),...Object.keys(obj(right)?right:{})])]
      for(const k of keys){
        if(!has(fieldNames,k))continue
        const same=eq(left?.[k],right?.[k])
        const full=same&&(k==='name'||k==='n')
        out.push({label:fieldNames[k],local:shown(left?.[k],k,full),remote:shown(right?.[k],k,full),
          different:!same})
      }
    }
    return out
  }
  function decisionContext(options,conflicts){
    const choices=options.choices===undefined?{}:options.choices
    if(!obj(choices)||Object.keys(choices).some(k=>!/^[0-9a-f]{64}$/.test(k)||!['local','remote'].includes(choices[k])))
      fail('invalid-choice')
    const used=new Set()
    let fingerprint
    function decide(table,id,reason,left,right,rawValues){
      if(!fingerprint)fingerprint=hash([options.accountId??null,options.revision??null,options.today??null,
        options.base,options.local,options.remote,options.hidden??[]])
      const key=hash([fingerprint,table,id,reason])
      if(has(choices,key)){
        used.add(key)
        return choices[key]==='local'?left:right
      }
      const nameKey=table.startsWith('custom')?'n':'name'
      const commonName=obj(left)&&obj(right)&&text(left[nameKey])&&eq(left[nameKey],right[nameKey])?
        shown(left[nameKey],nameKey,true):''
      const compactName=commonName.length>58?commonName.slice(0,57)+'…':commonName
      const suffix=table==='profile'?fieldNames[id]:table==='goalHistory'||table==='weights'?id:
        left?.date||right?.date||''
      conflicts.push({table,id,reason,key,canChoose:true,
        label:[tableNames[table]||'同步项目',compactName,suffix&&shown(suffix)].filter(Boolean).join(' · '),
        local:describe(table,id,left,right),remote:describe(table,id,right,left),
        evidence:decisionEvidence(table,id,reason,rawValues),
        fields:decisionFields(table,id,left,right)})
    }
    function check(){
      if(Object.keys(choices).some(k=>!used.has(k)))fail('stale-choice')
    }
    return {decide,check}
  }
  function blockedIssue(c){
    if(c.canChoose)return c
    return {...c,key:'',canChoose:false,label:tableNames[c.table]||'同步数据',local:'暂停同步',remote:'请核对数据后重试'}
  }
  // A name in the custom library is unique. If two devices created the same
  // name independently, preserve the established cloud identity and target
  // each replica's original slot. Never re-key an item already in the base.
  function alignCustom(t,B,L,R){
    const renamed=new Set()
    if(!t.startsWith('custom'))return renamed
    const collect=side=>{
      const names=new Map()
      for(const [key,x] of side.idx){
        const name=x.value.n.trim()
        if(names.has(name))fail('same-name',t,key)
        names.set(name,key)
      }
      return names
    }
    const names=collect(L),other=collect(R)
    for(const [name,key] of names){
      const right=other.get(name)
      if(!right||right===key||R.idx.has(key)||L.idx.has(right)||B.idx.has(key)||B.idx.has(right))continue
      const row=L.idx.get(key)
      L.idx.delete(key);row.id=R.idx.get(right).id;L.idx.set(right,row);renamed.add(right)
    }
    return renamed
  }
  // Local pending removals are a private journal, not a wire extension. These
  // helpers only make rows invisible on the device which confirmed a removal.
  // No missing row, backup, date, name or unknown capability authorizes a PUT
  // which removes a server row.
  function validBind(v){
    return text(v)&&v.length<=256&&!unsafe.test(v)
  }
  function validRevision(v){return Number.isSafeInteger(v)&&v>=0}
  function validKey(table,id){
    return tables.includes(table)&&(text(id)||Number.isSafeInteger(id))&&
      !unsafe.test(String(id))&&(table!=='weights'||day(id))
  }
  function intentIndex(snapshot,table,cache){
    if(!cache.has(snapshot))cache.set(snapshot,new Map())
    const byTable=cache.get(snapshot)
    if(!byTable.has(table))byTable.set(table,index(snapshot,table))
    return byTable.get(table)
  }
  function intentRow(snapshot,table,id,cache){
    const {idx,blank}=intentIndex(snapshot,table,cache)
    if(blank.has(id))fail('empty-identity',table,id)
    const row=idx.get(id)
    if(!row)return undefined
    if(!row.explicit)fail('unstable-identity',table,id)
    return snapshot[table][row.i]
  }
  function identity(table,row){
    if(table==='favorites')return row
    return row?.id??null
  }
  function deletionStamp(table,id,row){
    // The *entire* accepted server row, including extensions and UUID, is
    // covered. A later changed row must not be mistaken for the same version.
    return hash(['lean.pending-delete.v1',table,id,row])
  }
  function captureDeletion({base,local,revision,owner,epoch,table,id}={}){
    try{
      if(!base||!validBind(owner)||!validBind(epoch)||!validRevision(revision)||!validKey(table,id))return null
      id=String(id)
      validate(base,true);validate(local,false)
      const cache=new Map(),before=intentRow(base,table,id,cache),visible=intentRow(local,table,id,cache)
      if(!before||!visible)return null
      const stable=identity(table,before),active=identity(table,visible)
      // Some v3 devices only ever stored {date,kg}. They may hide a row
      // locally by day, but cannot manufacture a UUID or publish its deletion.
      if(stable!==active&&!(table==='weights'&&(stable===null||active===null)))return null
      return {table,id,hash:deletionStamp(table,id,before),owner,epoch,revision}
    }catch{return null}
  }
  function pendingDeletions({base,local,remote,revision,owner,epoch,intents=[]}={}){
    const hidden=[],pending=[],cleared=[],blocked=[],cache=new Map(),seen=new Set()
    const stop=(intent,reason)=>blocked.push({intent,reason})
    if(!Array.isArray(intents))stop(null,'invalid-intents')
    else if(intents.length){
      try{
        if(!base||!validBind(owner)||!validBind(epoch)||!validRevision(revision))fail('invalid-binding')
        validate(base,true);validate(local,false);validate(remote,true)
        for(const op of intents){
          if(!obj(op)||!validKey(op.table,op.id)||typeof op.id!=='string'||
            !validRevision(op.revision)||op.revision>revision||op.owner!==owner||op.epoch!==epoch||
            typeof op.hash!=='string'||!/^[0-9a-f]{64}$/.test(op.hash)){
            stop(op,'invalid-intent');continue
          }
          const {table,id}=op,k=canonical([table,id])
          if(seen.has(k)){stop(op,'duplicate-intent');continue}
          seen.add(k)
          const before=intentRow(base,table,id,cache),visible=intentRow(local,table,id,cache),
            actual=intentRow(remote,table,id,cache)
          if(before&&deletionStamp(table,id,before)!==op.hash){stop(op,'changed-baseline');continue}
          if(visible){
            if(before&&identity(table,before)!==identity(table,visible)&&
              !(table==='weights'&&identity(table,visible)===null))stop(op,'recreated')
            else cleared.push(op) // undo: the row exists, so never send the delete
            continue
          }
          // Caller has already partitioned verified remote tombstones out of
          // BOTH snapshots before planning. A newer full snapshot can also settle an absent row.
          if(!before&&!actual){cleared.push(op);continue}
          if(!before){stop(op,'changed-baseline');continue}
          if(!actual){if(revision>op.revision)cleared.push(op);else stop(op,'unmarked-loss');continue}
          if(deletionStamp(table,id,actual)!==op.hash){stop(op,'changed-remotely');continue}
          hidden.push({table,id}); pending.push(op)
        }
      }catch(e){stop(null,e.issue?.reason||'invalid-snapshot')}
    }
    return {hidden,pending,cleared,blocked}
  }
  function checkWeightIdentity(b,l,r){
    const byDay=new Map(),used=new Map()
    for(const snap of [b,l,r]){
      for(const w of snap.weights||[]){
        if(!w?.kg||w.id==null)continue
        if(!(text(w.id)||Number.isSafeInteger(w.id))||unsafe.test(String(w.id)))fail('invalid-id','weights',w.date)
        const key=String(w.id).toLowerCase()
        if((byDay.has(w.date)&&byDay.get(w.date)!==key)||(used.has(key)&&used.get(key)!==w.date))
          fail('weight-identity-conflict','weights',w.date)
        used.set(key,w.date);byDay.set(w.date,key)
      }
    }
  }

  // Do not push a fallback (e.g. 70 kg) into the other device's goal while
  // that device and the server still have the explicitly held weight. Compute
  // today's automatic baseline on each side using the weights seen there.
  // Manual targets never enter this branch. Only computed totals, never a
  // weight, on-disk path, user ID or deletion operation are stored here.
  const deferredKey='_leanHeldBaselinesV1'
  function autoGoal(profile,weights,k){
    if(!profile||profile.tdeeOverride!=null||!['male','female'].includes(profile.sex)||
       !num(profile.age)||!num(profile.height)||!num(profile.activity))return null
    let current=null
    for(const w of weights)if(w.date<=k&&w.kg>0&&(!current||current.date<w.date))current=w
    const kg=current?.kg??70
    const basal=Math.round(10*kg+6.25*profile.height-5*profile.age+(profile.sex==='male'?5:-161))
    const result=Math.round(basal*profile.activity)
    return num(result)&&result>=0?result:null
  }
  function budgetGuard(b,l,r,local,today,heldDates){
    const past={},prior=local[deferredKey]
    if(!day(today))return ()=>{}
    delete l[deferredKey]
    // Across midnight, a previous pending day must not be overwritten on
    // *either* device merely because a later ordinary diary entry is saved.
    if(obj(prior))for(const [d,pair] of Object.entries(prior)){
      if(!day(d)||d>=today||!obj(pair)||!num(pair.here)||!num(pair.there)||
         l.goalHistory?.[d]?.baseline!==pair.here||b.goalHistory?.[d]?.baseline!==pair.there||
         r.goalHistory?.[d]?.baseline!==pair.there)continue
      l.goalHistory[d].baseline=pair.there
      past[d]={here:pair.here,there:pair.there}
    }
    const held=heldDates?b.weights.filter(w=>heldDates.has(w.date)):[]
    const g=l.goalHistory?.[today]
    if(held.length&&g&&g.baseline===autoGoal(local.profile,local.weights,today)){
      const expected=autoGoal(local.profile,[...local.weights,...held],today)
      if(expected!==null)g.baseline=expected
    }
    return ()=>{
      const map={}
      for(const [d,pair] of Object.entries(past)){
        if(l.goalHistory?.[d]?.baseline===pair.there&&r.goalHistory?.[d]?.baseline===pair.there){
          l.goalHistory[d].baseline=pair.here
          map[d]=pair
        }
      }
      if(held.length&&l.goalHistory?.[today]&&r.goalHistory?.[today]){
        const here=autoGoal(l.profile,l.weights,today),there=autoGoal(r.profile,r.weights,today)
        // A hand-entered/non-derived baseline must never be rewritten here.
        if(here!==null&&there!==null&&here!==there&&r.goalHistory[today].baseline===there){
          l.goalHistory[today].baseline=here
          map[today]={here,there}
        }
      }
      if(Object.keys(map).length)l[deferredKey]=map
    }
  }

  function plan(options){
    const first=options?.base===null,conflicts=[]
    const closed=()=>({ok:false,first,conflicts:conflicts.map(blockedIssue),local:null,remote:null,needsApply:false,needsPut:false})
    try{
      if(!obj(options)||!has(options,'base'))fail('missing-baseline')
      const {base,local,remote,hidden=[]}=options
      validate(local,false);validate(remote,true)
      const decision=decisionContext(options,conflicts)
      if(!first)validate(base,true)
      const l=copy(local),r=copy(remote),b=base||{}
      checkWeightIdentity(b,l,r)
      const adoptedDefaults=first&&adoptFreshDevice(l,r,options.today)
      checkExtras(b,r,['version','profile','goalHistory',...tables],'snapshot')
      checkExtras(b.profile,r.profile,pf,'profile')
      const hiddenIds=new Map()
      if(!Array.isArray(hidden))fail('invalid-hidden')
      for(const h of hidden){
        if(!obj(h)||!tables.includes(h.table)||!(text(h.id)||Number.isSafeInteger(h.id)))fail('invalid-hidden')
        if(!hiddenIds.has(h.table))hiddenIds.set(h.table,new Set())
        hiddenIds.get(h.table).add(String(h.id))
      }
      const issue=(table,id,reason)=>{conflicts.push({table,id,reason})}
      const choose=(table,id,old,left,right,rawValues=[old,left,right])=>{
        if(old!==undefined&&left===undefined&&right===undefined)return undefined // both deleted
        if(old!==undefined&&left===undefined){
          issue(table,id,'missing-local')
          return undefined
        }
        // Record deletions are authenticated and filtered before the merge.
        // A missing row by itself is never consent to erase a local record.
        if(old!==undefined&&right===undefined&&(required.includes(table)||!eq(left,old))){
          issue(table,id,'missing-remote')
          return undefined
        }
        if(eq(left,right))return left
        if(eq(left,old))return right
        if(eq(right,old))return left
        return decision.decide(table,id,first?'first-divergence':'concurrent-edit',left,right,rawValues)
      }
      for(const t of tables){
        const B=index(b,t),L=index(l,t),R=index(r,t)
        if(!first&&Array.from(B.idx.values()).some(v=>!v.explicit))fail('unstable-baseline',t)
        align(t,L,R);align(t,R,L)
        const renamed=alignCustom(t,B,L,R)
        const keys=new Set([...B.idx.keys(),...R.idx.keys(),...L.idx.keys()])
        const names=new Set(),dropLocal=[],dropRemote=[]
        for(const id of keys){
          const old=B.idx.get(id),left=L.idx.get(id),right=R.idx.get(id)
          if(old&&right&&t!=='favorites')checkExtras(b[t][old.i],r[t][right.i],['id',...fields[t]],t,id)
          if(hiddenIds.get(t)?.has(id)){
            if(left||!old||!right||!eq(old.value,right.value))issue(t,id,'hidden-divergence')
            // Tables with no record-mutation lane upload an explicit,
            // hash-bound deletion through the whole snapshot: the cloud
            // row is unchanged from the base, so dropping it from the
            // merged remote is exactly the consented delete. Without
            // this the intent hid the row locally forever.
            else if(['customExercises','feed','favorites'].includes(t))dropRemote.push(right.i)
            if(right&&t.startsWith('custom')){
              const n=right.value.n.trim()
              if(names.has(n))issue(t,id,'same-name')
              names.add(n)
            }
            continue
          }
          // Use the original rows and IDs, not L/R's normalized spelling or the
          // indices after name alignment. A same-date weight is not an identity.
          const raw=(doc,row)=>row?doc?.[t]?.[row.i]:undefined
          const evidence=[raw(base,old),raw(local,left),raw(remote,right)]
          const v=renamed.has(id)&&!eq(left.value,right.value)?
            decision.decide(t,id,'same-name',left.value,right.value,evidence):
            choose(t,id,old?.value,left?.value,right?.value,evidence)
          if(v===undefined){
            // Only snapshot-only lists use absence as a deletion signal.
            if(!required.includes(t)&&old&&left&&!right&&eq(left.value,old.value))dropLocal.push(left.i)
            continue
          }
          if(t.startsWith('custom')){
            const name=v.n.trim()
            if(names.has(name)){issue(t,id,'same-name');continue}
            names.add(name)
          }
          // Deleting an optional field (grams -> servings, qty ->
          // minutes, a cleared nutrient) is an ordinary edit, and the
          // cloud version wins when the local row is unchanged. Only a
          // row stripped of its essential identity/content is partial.
          const essential={meals:['date','name'],exercises:['date','name'],
            weights:['date','kg'],customFoods:['n'],customExercises:['n'],feed:['text']}[t]||[]
          if(old&&essential.some(k=>has(old.value,k)&&(!has(v,k)||(text(old.value[k])&&!text(v[k]))))){
            issue(t,id,'partial-item');continue
          }
          const row={value:v,id:(right||left).id}
          stage(l,t,L,id,row);stage(r,t,R,id,row)
        }
        // Drop after staging so original slot indices stay valid above.
        if(dropLocal.length&&Array.isArray(l[t])){
          const drop=new Set(dropLocal)
          l[t]=l[t].filter((_,i)=>!drop.has(i))
        }
        if(dropRemote.length&&Array.isArray(r[t])){
          const drop=new Set(dropRemote)
          r[t]=r[t].filter((_,i)=>!drop.has(i))
        }
      }
      for(const [source,merged] of [[local,l],[remote,r]]){
        if((merged.feed||[]).length>(source.feed||[]).length)merged.feed.sort((x,y)=>(y.ts||0)-(x.ts||0))
      }
      const finishBudget=budgetGuard(b,l,r,local,options.today,hiddenIds.get('weights'))
      profiles(b,l,r,choose)
      goals(b,l,r,choose,issue)
      finishBudget()
      decision.check()
      if(conflicts.length)return closed()
      validate(r,true);validate(l,false)
      for(const t of tables){index(l,t);index(r,t)}
      return {ok:true,first,adoptedDefaults,conflicts,local:l,remote:r,needsApply:!eq(local,l),needsPut:!eq(remote,r)}
    }catch(e){
      conflicts.push(e.issue||{table:'snapshot',id:'',reason:'invalid-input'})
      return closed()
    }
  }
  return Object.freeze({plan,project,canonical,hash,captureDeletion,pendingDeletions})
})

