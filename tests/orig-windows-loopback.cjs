'use strict'
// Run the actual staging-source transport and user-side sync session. Only the
// network adapter is replaced; it is pinned to a temporary fixture on localhost.
const assert=require('node:assert/strict'),fs=require('node:fs'),os=require('node:os'),path=require('node:path')
const {createHash,randomUUID}=require('node:crypto')
const {spawn}=require('node:child_process')
const {createInterface}=require('node:readline')
const root=path.resolve(process.env.LEAN_WINDOWS_APP||path.join(__dirname,'../windows'))
const {create: online}=require(path.join(root,'main/sync-online.js'))
const {ledger,session}=require(path.join(root,'main/sync-session.js'))
const intentBook=require(path.join(root,'main/sync-intent-book.js'))
const core=require(path.join(root,'renderer/lean-sync-core.js'))
const id=n=>'50505050-5050-4050-8050-'+String(n).padStart(12,'0')
const DATE='2026-12-18'
const record=(n,kcal=24,date=DATE)=>({id:id(n),name:'synthetic '+n,date,kcal,minutes:7})
const meal=(n,kcal=24)=>({id:id(n),name:'synthetic '+n,date:DATE,kcal,meal:'lunch'})
const food=(n,k=11)=>({id:id(n),n:'synthetic template '+n,k})
const clone=x=>structuredClone(x)
const base=()=>({version:3,meals:[meal(3)],exercises:[record(1)],weights:[{id:id(2),date:DATE,kg:72.35}],customFoods:[food(4)],customExercises:[],feed:[],favorites:[]})
const password='synthetic-gate-only!'
const owner='own_00000000000000000000000000000001'
const pass=(text)=>console.log('PASS '+text)
function wire(port){
 const base=new URL('http://127.0.0.1:'+Number(port))
 assert.ok(Number(port)>1024)
 return async(method,p,token,data,signal)=>{
   const u=new URL(p,base)
   assert.equal(u.origin,base.origin);assert.match(u.pathname,/^\/api\/(?:auth|data|me)\b/)
   const r=await fetch(u,{method,signal,redirect:'error',
     headers:{...(token?{authorization:'Bearer '+token}:{}),...(data?{'content-type':'application/json'}:{})},
     ...(data?{body:JSON.stringify(data)}:{})})
   const j=await r.json()
   if(!r.ok){
     const e=Object.assign(Error(j.error||'http'),j,{status:r.status,kind:j.error||'http'})
     if(j.error==='stale base_revision')e.kind='stale_write'
     throw e
   }
   return j
 }
}
const credentials={username:'person_a',password,device_name:'acceptance-win-client'}
async function legacy(port){
 const request=wire(port), api=online({request,eventsOpen:null})
 const who=await api.login(credentials)
 let r=await api.get(who.token)
 assert.deepEqual(new Set(r.markers.map(m=>m.entity)),new Set(['exercises','weights','customFoods']))
 assert.deepEqual([r.data.exercises,r.data.weights,r.data.customFoods],[[],[],[]])
 const data=clone(r.data);data.meals.push(meal(11,12))
 assert.deepEqual(await api.put(who.token,{base_revision:r.revision,data}),{ok:true,revision:r.revision+1})
 r=await api.get(who.token)
 assert.deepEqual(new Set(r.markers.map(m=>m.entity)),new Set(['exercises','weights','customFoods']))
 assert.ok(r.data.meals.some(r=>r.id===id(11)))
 const reject=clone(r.data);reject.exercises.push(record(1))
 await assert.rejects(api.put(who.token,{base_revision:r.revision,data:reject}))
 await api.revoke(who.token)
 pass('frozen old Windows transport consumes all three typed tombstones and writes unrelated meal; rejects resurrection')
}
function buildTemp(initial){
 const home=fs.mkdtempSync(path.join(os.tmpdir(),'lean-win-gate-')),store=ledger(path.join(home,'state'))
 const file=path.join(home,'data.json')
 let n=0,archive=0
 const write=data=>{const tmp=file+'.'+randomUUID();fs.writeFileSync(tmp,JSON.stringify(data),{flag:'wx'});fs.renameSync(tmp,file);n++}
 write(initial)
 const book={
   read(){return this.readJournal().data},
   readJournal(){return (intentBook.split||((x)=>({data:x,intents:[]})))(JSON.parse(fs.readFileSync(file)))},
   generation(){return n},
   backup(d){fs.writeFileSync(path.join(home,'backup-'+(++archive)),JSON.stringify(d),{flag:'wx'})},
   apply(d,intents=[]){write(intentBook.sealed(d,intents))},
   reopen(){return this.readJournal().data}
 }
 return {home,store,book,write,remove:()=>fs.rmSync(home,{force:true,recursive:true})}
}
function seeded({initial=base(),remote=base(),actual=null,capable=false}={}){
 const st=buildTemp(initial)
 const key=createHash('sha256').update('lean-sync/stable-owner-v1/'+owner).digest('hex')
 let r=7,snap=clone(remote),puts=0,mutations=0,advanceOnPut,loseAck=false
 const mock={
   type:'online',stableOwnership:true,capabilities:()=>({}),
   login:async()=>({accountId:owner,label:'person_a',token:'synthetic-verified',expiresAt:Date.now()+100000}),
   revoke:async()=>({ok:true}), subscribe:(t,o)=>new Promise(done=>o.signal.addEventListener('abort',done,{once:true})),
   get:async()=>({accountId:owner,revision:r,data:clone(snap),markers:[],hasMarkers:false,recordMutation:capable,wireHash:core.hash(snap)}),
   put:async(_,body)=>{
     puts++
     if(advanceOnPut){snap=advanceOnPut;r++;advanceOnPut=null}
     if(r!==body.base_revision)throw Object.assign(Error('stale full PUT'),{status:409,kind:'stale_write',revision:r})
     snap=clone(body.data);r++
     if(loseAck){loseAck=false;throw Object.assign(Error('lost ACK'),{network:true})}
     return {ok:true,revision:r}
   },
   deleteMeal:async()=>{throw Error('unexpected selected meal test')}
 }
 const cli=session({core,store:st.store,book:st.book,api:actual||mock})
 st.store.write({owner:key,restoreEpoch:'synthetic-initial-epoch',base:clone(base()),revision:7})
 return {...st,cli,mock,advance(doc){snap=clone(doc);r++},onPut(doc){advanceOnPut=clone(doc)},dropAck(){loseAck=true},
   restart(){return session({core,store:st.store,book:st.book,api:actual||mock})},
   setCloud(revision,doc){r=revision;snap=clone(doc)},
   inspect(){return {revision:r,data:clone(snap),puts,mutations}}}
}
async function settle(cli, ticket){
 if(ticket.applyId)return cli.invoke('apply',ticket.applyId)
 if(!ticket.id||ticket.summary?.blocked)return ticket
 const confirmed=await cli.invoke('confirm',ticket.id)
 return confirmed.applyId?cli.invoke('apply',confirmed.applyId):confirmed
}
async function scenarios(){
 let failed=0
 const cases=[
  ['W1 backup actual current bytes and never reuse old 1.5.19 folder when changed',async()=>{
    const t=buildTemp(base())
    try{
     const a=require(path.join(root,'main/preupgrade-archive.js'))
     const first=a.protect(t.home,{sourceVersion:'1.5.26',targetVersion:'1.5.27'})
     // Check mode returns bytes matching current synthetic data, not just a reused flag.
     const newer=base();newer.meals.push(meal(42));t.write(newer)
     const next=a.protect(t.home,{sourceVersion:'1.5.27',targetVersion:'1.5.29'})
     const archives=fs.readdirSync(t.home).filter(x=>x.startsWith('lean-upgrade-')).map(x=>{
       const p=path.join(t.home,x,'records','data.json')
       try{return JSON.parse(fs.readFileSync(p)).meals.length}catch{return 0}
     })
     assert.deepEqual(archives.sort(),[1,2],{first,next})
    }finally{t.remove()}
  }],
  ['W2 custom-food local hide then remote divergent edit yields an actionable single-row choice',async()=>{
    const t=seeded()
    try{
      await t.cli.invoke('login',credentials)
      const doc=t.book.read();doc.customFoods=[]
      t.write(t.cli.prepareSave(t.book.readJournal(),doc,[{table:'customFoods',id:id(4)}]))
      const remote=base();remote.customFoods[0].k=25;t.advance(remote)
      const p=await t.cli.invoke('preview','manual')
      assert.equal(p.summary.blocked,true)
      assert.ok(p.id&&p.items.some(r=>r.canChoose),'conflict disappeared without actionable ticket: '+JSON.stringify(p))
      const chosen=p.items.find(r=>r.canChoose)
      const a=await settle(t.cli,await t.cli.invoke('resolve',{id:p.id,choices:{[chosen.key]:'remote'}}))
      assert.deepEqual(t.book.read().customFoods,remote.customFoods,JSON.stringify(a))
      assert.equal(t.inspect().puts,0)
    }finally{t.cli.reset();t.remove()}
  }],
  ['W3 resolve one template conflict without touching unrelated missing meal and leave a persistable preimage',async()=>{
    const t=seeded()
    try{
      await t.cli.invoke('login',credentials)
      const doc=t.book.read();doc.customFoods[0].k=99;doc.meals=[]
      t.write(t.cli.prepareSave(t.book.readJournal(),doc,[]))
      const remote=base();remote.customFoods[0].k=25;t.advance(remote)
      const p=await t.cli.invoke('preview','manual')
      assert.equal(p.summary.blocked,true)
      assert.ok(p.id&&p.items.some(r=>r.canChoose),JSON.stringify(p))
      const choice=p.items.find(r=>r.canChoose&&r.label.includes('自建食物'))
      assert.ok(choice,JSON.stringify(p.items))
      const a=await settle(t.cli,await t.cli.invoke('resolve',{id:p.id,choices:{[choice.key]:'remote'}}))
      assert.deepEqual(t.book.read().customFoods,remote.customFoods,JSON.stringify(a))
      assert.deepEqual(t.book.read().meals,[])
      assert.equal(t.inspect().puts,0)
      const after=await t.cli.invoke('preview','manual')
      assert.equal(after.summary.blocked,true,'missing meal still needs review')
      assert.ok(!after.items.some(r=>r.canChoose&&r.label.includes('自建食物')),'resolved item does not reappear')
      assert.ok(after.items.some(r=>r.canChoose&&r.scoped&&r.label.includes('饮食')),'missing meal is executable per-row')
    }finally{t.cli.reset();t.remove()}
  }],
  ['W4 101 remote exercises page without false completion or duplicate records across restart',async()=>{
    const t=seeded()
    try{
      await t.cli.invoke('login',credentials)
      const doc=t.book.read();doc.customFoods[0].k=99;t.write(t.cli.prepareSave(t.book.readJournal(),doc,[]))
      const remote=base();remote.customFoods[0].k=25
      for(let n=20;n<121;n++)remote.exercises.push(record(n))
      t.advance(remote)
      const blocked=await t.cli.invoke('preview','manual');assert.equal(blocked.summary.blocked,true)
      const first=await t.cli.invoke('preview','inbound-exercises')
      assert.equal(first.receivedExercises,100,'page 1 should receive valid records: '+JSON.stringify(first))
      assert.equal(first.moreRecords,true,'page 1 must say work remains')
      assert.ok(!Object.hasOwn(first,'checkedRevision'),'do not advance full watermark prematurely')
      assert.equal(t.book.read().exercises.length,101)
      t.cli.reset()
      const reopened=t.restart()
      try{
        await reopened.invoke('login',credentials)
        const second=await reopened.invoke('preview','inbound-exercises')
        assert.equal(second.receivedExercises,1,'restarted page 2 must retain exactly one outstanding record: '+JSON.stringify(second))
        assert.equal(second.checkedRevision,t.inspect().revision)
        assert.equal(t.book.read().exercises.length,102,'page 2 must catch up')
        assert.equal(new Set(t.book.read().exercises.map(x=>x.id)).size,102)
        const dup=await reopened.invoke('preview','inbound-exercises')
        assert.equal(dup.receivedExercises,0,'no duplicate receive')
        assert.equal(t.inspect().puts,0)
      }finally{reopened.reset()}

    }finally{t.cli.reset();t.remove()}
  }],
  ['W6 scoped-only observed floor persists through restart; stale replay and same-revision equivocation cannot send',async()=>{
    const t=seeded()
    try{
      await t.cli.invoke('login',credentials)
      const r=base();r.exercises.push(record(20));t.setCloud(9,r)
      const observed=await t.cli.invoke('preview','inbound-records')
      assert.equal(observed.receivedRecords,1)
      assert.equal(t.store.read().seen.revision,9)
      assert.equal(t.store.read().revision,7,'partial receive cannot raise global applied version')
      t.cli.reset()
      const restarted=t.restart()
      try{
        await restarted.invoke('login',credentials)
        t.setCloud(8,base())
        await assert.rejects(restarted.invoke('preview','inbound-records'),e=>e.code==='stale')
        await assert.rejects(restarted.invoke('preview','manual'),e=>e.code==='protocol')
        const equivocated=base();equivocated.exercises.push(record(19));t.setCloud(9,equivocated)
        await assert.rejects(restarted.invoke('preview','inbound-records'),e=>e.code==='protocol')
        assert.ok(t.book.read().exercises.some(x=>x.id===id(20)))
        assert.ok(!t.book.read().exercises.some(x=>x.id===id(19)))
        assert.equal(t.inspect().puts,0)
      }finally{restarted.reset()}
    }finally{t.cli.reset();t.remove()}
  }],
  ['W5 actual stale 409 clears definitely rejected snapshot fence and receives unrelated remote exercise',async()=>{
    const t=seeded()
    try{
      await t.cli.invoke('login',credentials)
      const local=t.book.read();local.customFoods[0].k=99;t.write(t.cli.prepareSave(t.book.readJournal(),local,[]))
      const p=await t.cli.invoke('preview','manual');assert.equal(p.summary.upload,true,JSON.stringify(p))
      const remote=base();remote.customFoods[0].k=25;remote.exercises.push(record(20));t.onPut(remote)
      const refused=await t.cli.invoke('confirm',p.id)
      assert.equal(refused.summary?.blocked,true,JSON.stringify(refused))
      const a=await t.cli.invoke('preview','inbound-exercises')
      assert.ok(t.book.read().exercises.some(x=>x.id===id(20)),JSON.stringify({a,after:t.store.read()}))
    }finally{t.cli.reset();t.remove()}
  }]
 ]
 for(const [label,fn] of cases){
   try{await fn();pass(label)}catch(e){failed++;console.log('FAIL '+label+': '+e.message)}
 }
 process.exitCode=failed?1:0
}
async function phonePeer(port){
 const home=fs.mkdtempSync(path.join(os.tmpdir(),'lean-phone-peer-'))
 const p=spawn('java',['-cp',process.env.LEAN_ANDROID_CANDIDATE_CP,'cn.lean.journal.AndroidLiveAcceptance',String(port),
    home,process.env.LEAN_ANDROID_CANDIDATE_ASSETS,'platform-peer'],{stdio:['pipe','pipe','inherit']})
 p.stdin.on("error",()=>{})
 const io=createInterface({input:p.stdout})[Symbol.asyncIterator]()
 const exit=new Promise(done=>p.once('close', done))
 const next=async()=>{const a=await io.next();if(a.done)throw Error('Android fixture ended before its expected reply');return a.value}
 assert.equal(await next(),'READY')
 return {async command(cmd){p.stdin.write(cmd+'\n');return await next()},
   async close(){p.stdin.end('exit\n');assert.equal(await exit,0);fs.rmSync(home,{recursive:true,force:true})}}
}
async function actualTwoDevices(port,both=false){
 const request=wire(port),api=online({request,eventsOpen:null})
 const external=await api.login({...credentials,device_name:'synthetic-entry-for-owner'})
 const anchor=await api.get(external.token)
 assert.equal(anchor.recordMutation,true)
 const t=buildTemp(anchor.data)
 const key=createHash('sha256').update('lean-sync/stable-owner-v1/'+anchor.accountId).digest('hex')
 const eventsOpen=opts=>new Promise(done=>opts.signal.addEventListener('abort',done,{once:true}))
 const liveApi=online({request,eventsOpen})
 const cli=session({core,store:t.store,book:t.book,api:liveApi})
 t.store.write({owner:key,restoreEpoch:'synthetic-actual-epoch',base:anchor.data,revision:anchor.revision})
 let phone, peer
 try{
  phone=(await request('POST','/api/auth/login',null,{...credentials,device_name:'independent-phone'})).session_token
  await cli.invoke('login',credentials)
  if(both)peer=await phonePeer(port)
  const cloudOp=(b)=>request('POST','/api/data/records/mutate',phone,b)
  const existing=anchor.data.customFoods[0]
  const mutate=(entity,op,id,expected,base_revision,row)=>({op_id:randomUUID(),base_revision,entity,id,op,expected,...(row?{row}:{})})
  const remoteFood={...existing,k:26}
  await cloudOp(mutate('customFoods','upsert',existing.id,existing,anchor.revision,remoteFood))
  const local=t.book.read();local.customFoods[0].k=99;local.exercises.push(record(40))
  const existingExercise=local.exercises.shift() // Explicit user action for the original globally known workout.
  const deletes=[{table:'exercises',id:existingExercise.id}]
  if(peer){
    const w=local.weights.find(r=>r.id===id(2))
    assert.ok(w);local.weights=local.weights.filter(r=>r!==w)
    const template=local.customFoods.find(r=>r.id===id(13))
    assert.ok(template);local.customFoods=local.customFoods.filter(r=>r!==template)
    deletes.push({table:'weights',id:w.date},{table:'customFoods',id:template.id})
  }
  t.write(cli.prepareSave(t.book.readJournal(),local,deletes))
  let remoteMeal=meal(41,70), remoteExercise=record(43), newWeight={id:id(44),date:'2026-12-16',kg:67.4}
  if(peer){
    const [status,workout,weight,mealId]=(await peer.command('send')).split(' ')
    assert.equal(status,'SENT')
    remoteMeal={id:mealId};remoteExercise={id:workout};newWeight={id:weight}
  }else{
    for(const [entity,row] of [['meals',remoteMeal],['exercises',remoteExercise],['weights',newWeight]]){
      const read=await request('GET','/api/data',phone)
      await cloudOp(mutate(entity,'upsert',row.id,null,read.revision,row))
    }
  }
  const before=await cli.invoke('preview','manual')
  assert.equal(before.summary.blocked,true)
  assert.ok(before.items.some(x=>x.canChoose),'old food conflict remains visible')
  const synced=await cli.invoke('preview','inbound-records')
  assert.ok(synced.receivedRecords>=3,JSON.stringify(synced))
  assert.ok(synced.sentRecords>=(peer?4:2),JSON.stringify(synced))
  const onPhone=(await request('GET','/api/data',phone)).data
  const onWin=t.book.read()
  assert.deepEqual(onPhone.customFoods[0],remoteFood)
  assert.equal(onWin.customFoods[0].k,99)
  assert.ok(onWin.meals.some(x=>x.id===remoteMeal.id));assert.ok(onWin.weights.some(x=>x.id===newWeight.id))
  for(const where of [onWin,onPhone]){
    assert.ok(where.exercises.some(x=>x.id===id(40)))
    assert.ok(where.exercises.some(x=>x.id===remoteExercise.id))
    assert.ok(!where.exercises.some(x=>x.id===existingExercise.id))
  }
  if(peer){
    assert.ok(!onPhone.weights.some(x=>x.id===id(2)))
    assert.ok(!onPhone.customFoods.some(x=>x.id===id(13)))
    for(const [entity,markedId] of [['exercises',existingExercise.id],['weights',id(2)],['customFoods',id(13)]])
      assert.ok(onPhone._tombstones.some(x=>x.entity===entity&&x.id===markedId))
    assert.equal(await peer.command('receive '+id(40)+' '+id(2)+' '+id(13)),'RECEIVED '+id(40))
  }
  const conflict=await cli.invoke('preview','manual')
  const item=conflict.items.find(x=>x.scoped&&x.canChoose)
  assert.ok(item,'normal records progressed; previously unrelated food conflict remains addressable')
  await settle(cli,await cli.invoke('resolve',{id:conflict.id,choices:{[item.key]:'remote'}}))
  assert.equal(t.book.read().customFoods[0].k,26)
  const final=(await request('GET','/api/data',phone)).data
  assert.deepEqual(final.customFoods[0],remoteFood)
  assert.ok(final._tombstones.some(x=>x.entity==='exercises'&&x.id===existingExercise.id))
  pass((peer?'actual Windows+Android candidate source engines':'live Windows staged session')+' bidirectionally exchange exercise additions/removal and Android meal/weight, unaffected by independent template conflict')
 }finally{if(peer)await peer.close();await cli.invoke('logout');if(phone)await request('POST','/api/auth/logout',phone);await api.revoke(external.token);t.remove()}
}
async function phoneRemoves(port){
 const request=wire(port),api=online({request,eventsOpen:null})
 const account=await api.login({...credentials,device_name:'seed Windows for receiving Android deletions'})
 const initial=await api.get(account.token)
 const t=buildTemp(initial.data)
 const ownerKey=createHash('sha256').update('lean-sync/stable-owner-v1/'+initial.accountId).digest('hex')
 t.store.write({owner:ownerKey,restoreEpoch:'bridge-android-removes',base:initial.data,revision:initial.revision})
 const client=()=>session({core,store:t.store,book:t.book,api:online({request,eventsOpen:null})})
 let win=client(),p
 try{
   await win.invoke('login',credentials)
   p=await phonePeer(port)
   assert.equal(await p.command('remove'),'REMOVED '+id(1)+' '+id(2)+' '+id(4))
   const remote=await api.get(account.token)
   for(const [table,key] of [['exercises',id(1)],['weights',id(2)],['customFoods',id(4)]]){
     assert.ok(remote.markers.some(m=>m.entity===table&&m.id===key),'server marker '+table)
     assert.ok(!remote.data[table].some(x=>x.id===key),'remote removed '+table)
     assert.ok(t.book.read()[table].some(x=>x.id===key),'Windows still has old item before verified pull '+table)
   }
   const reply=await win.invoke('preview','inbound-records')
   assert.ok(reply.localChanged,JSON.stringify(reply))
   await win.invoke('logout')
   win=client();await win.invoke('login',credentials)
   const next=await win.invoke('preview','inbound-records')
   assert.ok(!next.localChanged,'repeat must not change record state after process restart')
   for(const [table,key] of [['exercises',id(1)],['weights',id(2)],['customFoods',id(4)]])
     assert.ok(!t.book.read()[table].some(x=>x.id===key),'Windows removal survived local reopen '+table)
   assert.ok(t.book.read().meals.some(x=>x.id===id(3)),'unrelated meal preserved')
   pass('actual native Android initiates independent exercise, weight and custom-food removals; exact Windows intake and restart prove all three')
 }finally{if(p)await p.close();await win.invoke('logout');await api.revoke(account.token);t.remove()}
}
;(async()=>{if(process.argv[2]==='legacy-client')await legacy(process.argv[3]);else if(['two-devices','both-candidates'].includes(process.argv[2]))await actualTwoDevices(process.argv[3],process.argv[2]==='both-candidates');else if(process.argv[2]==='phone-removes')await phoneRemoves(process.argv[3]);else await scenarios()})()
.catch(e=>{console.error(e);process.exitCode=1})
