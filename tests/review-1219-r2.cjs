'use strict'
const fs=require('node:fs'),path=require('node:path'),vm=require('node:vm')
const assert=require('node:assert/strict')
const read=file=>fs.readFileSync(path.join(__dirname,'..',file),'utf8')
const extract=(source,name)=>{
  const start=source.search(new RegExp('^(?:async )?function '+name+'\\(','m'))
  assert.ok(start>=0,name)
  return source.slice(start,source.indexOf('\n}',start)+2)
}
async function run(){
  checkDialogs()
  await accountGate()
  for(const platform of ['android/assets','windows']){
    const source=read(platform+'/renderer/app.js')
    const fields={}
    const view=vm.createContext({$:id=>fields[id]??={style:{},appendChild(){}},document:{createElement:()=>({})},
      setNativeFavoriteItem(){},updateDetailCalc(){},isFav:()=>false})
    vm.runInContext(extract(source,'selectFood'),view)
    view.selectFood({n:'稀疏饮品',k:0,custom:true})
    assert.match(fields.dPer.textContent,/蛋白质 0 g/)
    assert.doesNotMatch(source,/\$\{f\.p\}/)
    console.log('PASS',platform,'sparse food detail and lists never display undefined protein')
    await notifications(platform,source)
    for(const name of ['saveCustomFood','deleteCustomFood','saveCustomExDef','deleteCustomEx']){
      const row={id:'legacy',n:'原模板',photo:'keep'},messages=[]
      const state={customFoods:[{...row}],customExercises:[{...row}]}
      const ctx=vm.createContext({state,editingCustomFood:row,editingCustomEx:row,toast:m=>messages.push(m)})
      vm.runInContext(extract(source,name),ctx)
      await ctx[name]({})
      assert.match(messages[0],/已变化/)
      assert.deepEqual(state,{customFoods:[row],customExercises:[row]})
      console.log('PASS',platform,name,'stale template retains edits and photo')
    }
  }
}
run().catch(e=>{console.error(e);process.exitCode=1})

function checkDialogs(){
  const java='android/java/cn/lean/journal/'
  for(const [file,count] of [['MainActivity',7],['NativeAccountSecurityDialog',5],['NativeFixtureForm',1]]){
    const source=read(java+file+'.java')
    const sites=source.match(/new AlertDialog\.Builder\([^)]+\)/g)
    assert.equal(sites.length,count)
    for(const site of sites)assert.match(site,/Builder\((MainActivity\.this|activity)\)/)
  }
  for(const night of [false,true]){
    const theme=read('android/res/values'+(night?'-night':'')+'/styles.xml')
    assert.match(theme,/android:alertDialogTheme">@style\/LeanAlertDialog</)
    assert.match(theme,/android:windowBackground">@drawable\/lean_dialog_surface</)
    assert.ok(theme.includes(night?'#1B2B23':'#FFFFFF'))
    assert.ok(theme.includes('parent="@android:style/Theme.Material.'+(night?'':'Light.')+'Dialog.Alert"'))
  }
  assert.match(read('android/res/drawable/lean_dialog_surface.xml'),/radius="24dp"/)
  const login=read(java+'NativeLeanLoginForm.java')
  assert.match(login,/fill\(colors.surface,dp\(activity,24\)\)/)
  assert.match(login,/setBackgroundDrawable\(new ColorDrawable\(Color.TRANSPARENT\)\)/)
  console.log('PASS 13 default AlertDialog sites and night/day rounded login surfaces')
  const main=read(java+'MainActivity.java')
  const switcher=main.slice(main.indexOf('private void switchLedger()'),main.indexOf('private String nativeLoginFeedback'))
  assert.equal(main.match(/switchLedger\(\);/g).length,2)
  assert.doesNotMatch(main,/\brecreate\(/)
  assert.doesNotMatch(switcher,/finish\(|moveTaskToBack/)
  assert.match(switcher,/screen!=this[\s\S]*close\(\);\s*screen=new LedgerScreen\(\);\s*screen.open\(\);\s*if\(resumed\)screen.resume\(\);/)
  assert.match(main,/areas.logout\(old\)[\s\S]*?verifyRemotely[\s\S]*?switchLedger\(\);/)
  assert.match(main,/web.removeJavascriptInterface\("LeanAndroid"\)/)
  assert.match(main,/web.loadUrl\(homeUrl\)/)
  const back=main.match(/web\.evaluateJavascript\("([^"]*window\.leanBack[^"]*)", r ->/)[1]
  assert.equal(vm.runInNewContext(back,{window:{}}),null)
  for(const handled of [true,false]){
    assert.equal(vm.runInNewContext(back,{window:{leanBack:()=>handled}}),handled)
  }
  assert.match(main,/"false"\.equals\(r\) && !gone && !switching && !accountChanging.get\(\) && fixtureForeground/)
  console.log('PASS login and logout share foreground-only in-place screen replacement (source)')
}
async function accountGate(){
  const source=read('android/assets/renderer/account.js')
  const task=source.slice(source.indexOf('  async function accountAction('),source.indexOf('  logout.onclick='))
  for(const action of ['login','logout'])for(const mode of ['saved','failed','changed','stale']){
    const events=[]
    let dirty=true
    const ctx=vm.createContext({run:1,busy:false,pendingNativeLogin:-1,readOnlyFixture:true,invalidate(){},show(){},
      dirty:()=>dirty,saveNow:async()=>{events.push('flush');dirty=mode==='changed';if(mode==='stale')ctx.run++;return mode!=='failed'},
      toast:()=>events.push('error'),sync:{[action]:async()=>{events.push(action);return {}}},refresh:async()=>false})
    vm.runInContext(task,ctx)
    await ctx.accountAction(action)
    assert.deepEqual(events,mode==='saved'?['flush',action]:mode==='stale'?['flush']:['flush','error'])
    console.log('PASS',action,'pending local save',mode)
  }
  const messages=[],window={}
  const ctx=vm.createContext({window,readOnlyFixture:true,document:{hidden:false},toast:m=>messages.push(m)})
  vm.runInContext(source.slice(source.indexOf('  window.leanNativeSyncResult='),source.indexOf('  function fixtureExitCode(')),ctx)
  for(const code of ['APPLIED_CLOUD','BACKGROUND_RECORDS_CONFIRMED','ALREADY_VISIBLE','ACK','CLOUD_MATCH'])
    window.leanNativeSyncResult(code,{id:'synthetic'})
  assert.equal(messages.length,0)
  for(const code of ['REVIEW','UNCONFIRMED','OUTCOME_UNKNOWN','STALE','DATE'])window.leanNativeSyncResult(code)
  assert.equal(messages.length,5)
  console.log('PASS Android background success quiet, failures reported')
}
async function notifications(platform,source){
  const messages=[],timers=[],button={},classes={add(){},remove(){}}
  const el={classList:classes,querySelector:()=>button,replaceChildren(){this.innerHTML=''}}
  const error={classList:classes}
  const ctx=vm.createContext({$:id=>id==='toast'?el:error,clearTimeout(){},setTimeout:(fn,ms)=>{timers.push({fn,ms});return timers.length}})
  vm.runInContext(extract(source,'toast')+'\n'+extract(source,'escapeHtml'),ctx)
  ctx.toast('保存失败')
  assert.match(error.innerHTML,/保存失败/)
  assert.ok(!error.innerHTML.includes('撤销'))
  assert.doesNotMatch(source,/toast\(['`](?:已记录|已保存修改|又记了一次|已发布|已加 |已按公式重算)/)
  for(const [table,symbol] of [['meals','m'],['exercises','e'],['weights','w']]){
    const row={id:'old',name:'原项',date:'2026-12-19',photo:'old.png'},peer={id:'peer',name:'同日其他项',date:'2026-12-18'}
    const state={[table]:[peer]},undo=[],photos=[]
    Object.assign(ctx,{state,[symbol]:row,index:0,backup:[row,peer],removalClicks:undo,labelOf:x=>x,
      renderToday(){},renderStats(){},renderWeight(){},renderSettings(){},save(){},keepPhoto:f=>photos.push(f)})
    const start=source.indexOf('toast(',source.indexOf('state.'+table+' = state.'+table+'.filter((x) => x !== '+symbol+')'))
    const end=source.indexOf('\n      })',start)
    const call=source.slice(start,end+9).match(/^toast\([\s\S]*?\n\s*\}\)/)?.[0]
    assert.ok(call,table)
    vm.runInContext((platform==='windows'?extract(source,'undoRow')+'\n':'')+call,ctx)
    assert.match(el.innerHTML,/撤销/)
    assert.equal(timers.at(-1).ms,6000)
    ctx.toast('同步失败')
    assert.match(error.innerHTML,/同步失败/)
    assert.match(el.innerHTML,/撤销/)
    const click={isTrusted:true,type:'click'}
    button.onclick(click);button.onclick(click)
    assert.deepEqual(state[table],[row,peer])
    if(table!=='weights')assert.deepEqual(photos,['old.png'])
    if(platform==='windows')assert.deepEqual(structuredClone(undo),[{table,id:table==='weights'?row.date:row.id,undo:true}])
    console.log('PASS',platform,table,'six-second undo restores once')
  }
  let called=false
  ctx.toast('已删除',{action:{run:()=>{called=true}}})
  timers.at(-1).fn()
  button.onclick({})
  assert.equal(called,false)
  assert.equal(el.innerHTML,'')
  console.log('PASS',platform,'expired undo is neither visible nor actionable')
  if(platform==='android/assets'){
    Object.assign(ctx,{activeQuickReceipt:null,confirmedSaveGeneration:1,window:{leanNativeSaveResult:async()=>true},
      setQuickNotice(){},toast:m=>messages.push(m),$:()=>{throw Error('success touched old undo toast')}})
    vm.runInContext(extract(source,'showCatalogResult'),ctx)
    await ctx.showCatalogResult({code:'localPending',receipt:'a',id:'x'},{n:'炸平菇'})
    assert.equal(messages.length,0)
    await ctx.showCatalogResult({code:'quickFull'},{n:'炸平菇'})
    assert.match(messages[0],/没有保存/)
    console.log('PASS catalog success does not touch undo, queue-full still reported')
  }
}
