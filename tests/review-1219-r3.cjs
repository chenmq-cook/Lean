'use strict'
// Synthetic lifecycle and renderer regressions. No native account or network.
const assert = require('node:assert/strict')
const fs = require('node:fs'), path = require('node:path'), vm = require('node:vm')
const read = file => fs.readFileSync(path.join(__dirname, '..', file), 'utf8')
const section = (text, from, to) => {
  const begin = text.indexOf(from), end = text.indexOf(to, begin + from.length)
  assert.ok(begin >= 0 && end > begin, from)
  return text.slice(begin, end)
}
const fn = (source, name) => section(source, 'function '+name+'(', '\n}')+'\n}'
async function logout() {
  const main = read('android/java/cn/lean/journal/MainActivity.java')
  const dialog = section(main,'private void nativeLogoutDialog(', 'private boolean fixtureCurrent(')
  const queued = section(dialog,'jobs.execute(', 'accountChanging.set(true)')
  assert.match(queued,/if\(!same.getAsBoolean\(\)\)\{\s*replyLoginPage\(id,page,"stale"\);\s*return;/)
  assert.match(dialog,/finally\{fixturePrompt.set\(false\);\}/)
  assert.match(section(main,'private void replyLoginPage(', 'private void sourceReply('),
    /!gone.*page==fixturePageEpoch.get\(\).*homeUrl.equals\(web.getUrl\(\)\)/)
  assert.doesNotMatch(dialog,/sourceReply\(id,"(?:stale|cancelled)"\)/)
  console.log('PASS Android queued logout returns to the originating page on invalidation (source)')
  const account = read('android/assets/renderer/account.js')
  const shown = []
  let reply
  const context = vm.createContext({run:1,busy:false,live:true,ready:true,window:{},readOnlyFixture:true,
    pendingNativeLogin:-1, visible:true, invalidate(){context.run++}, show:code=>shown.push(code),
    dirty:()=>false,refresh:async()=>true,quietTransport(){},
    sync:{logout:()=>new Promise(resolve=>{reply=resolve})}})
  vm.runInContext(section(account,'  function fixtureExitCode(', '  let run=')+
    section(account,'  async function accountAction(', '  logout.onclick=')+
    section(account,'  window.leanSyncLifecycle=', '  window.leanSyncHint='),context)
  const task = context.accountAction('logout')
  context.window.leanSyncLifecycle(false)
  context.window.leanSyncLifecycle(true)
  assert.equal(context.busy,true)
  reply({code:'stale'})
  await task
  assert.equal(context.busy,false)
  assert.deepEqual(shown,['loggingOut','fixtureLogoutUnknown'])
  console.log('PASS Android interrupted logout releases busy state without reporting a successful exit')
}
async function quickUndo() {
  const source = read('android/assets/renderer/app.js')
  for(const mode of ['same','refreshed','edited','duplicate','repeat','failed']){
    let button, message, visible=false, taps=0, timer
    const el = {
      classList:{add(){visible=true},remove(){visible=false}},
      set innerHTML(value) {
        message={dataset:{}}
        button={isConnected:true,getBoundingClientRect:()=>({x:1,y:1,width:80,height:40})}
      },
      querySelector:s=>s==='.toast-act'?button:message,
      replaceChildren(){button.isConnected=false}
    }
    const row={id:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',name:'茶',date:'2026-12-19',kcal:0,servings:2,photo:'tea.jpg'}
    const doc={meals:[row]},errors=[]
    const ctx=vm.createContext({
      $:id=>id==='toast'?el:{classList:{add(){errors.push(1)}}},
      innerWidth:360,innerHeight:700,viewDate:row.date,state:doc,activeQuickReceipt:null,
      confirmedSaveGeneration:1,fixtureUuid:/^[a-f0-9-]{36}$/,quickCloudArea:()=>true,setQuickNotice(){},
      document:{hidden:false,elementFromPoint:()=>({closest:()=>button})},
      window:{leanNativeSaveResult:async()=>true,leanCanRedrawFromNative:()=>true,lean:{sync:{
        mealShortcutBegin:locator=>JSON.parse(locator),
        mealShortcutTap:token=>{
          assert.equal(token.op,'undo')
          assert.equal(token.day,row.date)
          taps++
          return {code:mode==='failed'?'busy':'localPending',receipt:'undo',id:row.id}
        }
      }}},
      clearTimeout(){},setTimeout:(fn,ms)=>{if(ms===6000)timer=fn}
    })
    vm.runInContext(section(source,'const quickFields=', 'function quickCloudArea(')+
      ['toast','escapeHtml','quickLocator','bindQuick'].map(name=>fn(source,name)).join('\n')+
      '\nasync '+fn(source,'showQuickResult'),ctx)
    await ctx.showQuickResult({code:'localPending',receipt:'plus',id:row.id},'plus',row)
    assert.ok(visible&&button.isConnected&&timer)
    if(mode==='repeat'){
      await ctx.showQuickResult({code:'localPending',receipt:'repeat',id:'second'},'repeat',row)
      assert.equal(visible,false,'repeat retires the native undo')
    }else{
      if(mode==='refreshed'){doc.meals=structuredClone(doc.meals);ctx.viewDate='2026-12-20'}
      if(mode==='edited')doc.meals=[{...row,servings:3}]
      if(mode==='duplicate')doc.meals.push({...row})
      const tap=()=>{
        button.onpointerdown({isPrimary:true,isTrusted:true,button:0})
        button.onclick({isTrusted:true,stopPropagation(){},detail:1})
      }
      tap()
      await Promise.resolve()
      if(['same','refreshed'].includes(mode)){
        assert.equal(taps,1)
        assert.equal(visible,false,'successful native undo must dismiss its button')
        assert.equal(button.isConnected,false)
        assert.equal(errors.length,0)
      }else{
        assert.equal(taps,mode==='failed'?1:0)
        assert.ok(errors.length)
        timer()
        assert.equal(button.isConnected,false)
      }
    }
    console.log('PASS Android native portion undo with zero-kcal photo meal',mode)
  }
}
function dates(platform) {
  const source=read(platform+'/renderer/app.js')
  const now=Date.parse('2026-12-31T16:00:01Z')
  class Clock extends Date {
    constructor(...args){super(...(args.length?args:[now]))}
    static now(){return now}
  }
  let chip
  const old={id:'old',date:'2026-12-31',ts:now-2000,name:'茶',kcal:0,photo:'tea.jpg',meal:'snack'}
  const ctx=vm.createContext({
    Date:Clock,viewDate:'2027-01-01',state:{meals:[old]},pad:n=>String(n).padStart(2,'0'),
    DATA_VERSION:3,DEFAULT_DATA:{profile:{}},DATA_ARRAYS:[],TIPS:[0,1,2],structuredClone,
    profileSources:new WeakMap(),reconcileFavorites(){},console:{info(){}},foodName:x=>x,
    document:{createElement:()=>({})},$:()=>({appendChild:b=>{chip=b}}),
    bindQuick:(button,m,action,run)=>{button.onclick=run},visibleMeals:()=>ctx.state.meals,
    amountLabel:()=>'',uid:()=>'fresh',save(){},renderToday(){}
  })
  vm.runInContext(['todayKey','defaultMeal','migrateData','defaultTipIndex','fmtDate','renderChips','recentFoodMap']
    .map(name=>fn(source,name)).join('\n'),ctx)
  assert.equal(ctx.fmtDate(old.ts),'昨天')
  assert.equal(ctx.fmtDate(now),'今天')
  assert.equal(ctx.fmtDate(now-86400001*2),'12月30日')
  assert.equal(ctx.fmtDate(0),'时间未知')
  assert.equal(ctx.defaultTipIndex('2027-01-01'),Math.floor(Date.parse('2026-12-31T16:00:00Z')/86400000)%3)
  const migrated=ctx.migrateData({version:2,tipOffset:1})
  assert.deepEqual(structuredClone(migrated.tipByDate),{'2027-01-01':1})
  console.log('PASS',platform,'UTC+8 recent dates and tip migration agree at New Year')
  ctx.renderChips()
  chip.onclick()
  assert.equal(old.ts,now-2000)
  assert.deepEqual(structuredClone(ctx.state.meals[1]),{...old,id:'fresh',date:'2027-01-01',ts:now,meal:'breakfast'})
  assert.equal(ctx.recentFoodMap().get('茶'),now)
  ctx.state.meals=[{name:'茶',date:'2026-12-31',kcal:0}]
  assert.equal(ctx.fmtDate(ctx.recentFoodMap().get('茶')),'昨天')
  console.log('PASS',platform,'repeat gets a new timestamp and legacy meal falls back to its ledger date')
}
function templates(platform) {
  const source=read(platform+'/renderer/app.js'),fields={}
  let mode, saved=0
  const ctx=vm.createContext({
    $:id=>fields[id]??={get value(){return this.v||''},set value(v){this.v=String(v)},
      dataset:{},style:{},classList:{add(){},remove(){}},querySelector:()=>({dataset:{mode}})},
    state:{customFoods:[],customExercises:[],profile:{}},editingCustomFood:null,editingCustomEx:null,draftPhotos:[],
    resetPhotos:()=>{ctx.draftPhotos=[]},setCeMode:v=>{mode=v},renderThumbs(){},favoriteBindings:()=>[],
    bindFavoriteKeys(){},reconcileFavorites(){},cleanupRemovedOriginals(){},focusWhenOpen(){},
    renderCustomFoods(){},renderFavs(){},renderFavList(){},renderCustomExercises(){},
    save:()=>{saved++},toast:m=>assert.fail(m)
  })
  vm.runInContext(['openCustomFood','numericField','validAmount','cfRaw','cfOrigin','cfMacros','updateCfHint',
    'saveCustomFood','openCustomEx','isUnitEx','saveCustomExDef'].map(name=>fn(source,name)).join('\n'),ctx)
  for(const original of [{id:'a',n:'配方',k:231.4,p:2.14,g:87.5,uses:4,photo:'keep.jpg',extra:'kept'},
                          {n:'稀疏茶',k:0}]){
    ctx.state.customFoods=[structuredClone(original)]
    ctx.openCustomFood(ctx.state.customFoods[0])
    fields.cfName.value='新名字'
    ctx.saveCustomFood()
    assert.deepEqual(structuredClone(ctx.state.customFoods),[{...original,n:'新名字'}])
  }
  console.log('PASS',platform,'renaming a template preserves exact nutrition, absent fields and photo')
  ctx.openCustomFood(ctx.state.customFoods[0])
  fields.cfGrams.value='75'
  fields.cfK.value='40'
  fields.cfC.value='10'
  ctx.saveCustomFood()
  const edited=ctx.state.customFoods[0]
  assert.equal(edited.k,40)
  assert.equal(edited.c,10)
  assert.equal(edited.g,75)
  assert.equal(saved,3)
  console.log('PASS',platform,'an explicit nutrition and gram change still applies')
  const exercise={id:'e',n:'走路',kcalPerHour:125.4,extra:'keep'}
  ctx.state.customExercises=[structuredClone(exercise)]
  ctx.openCustomEx(ctx.state.customExercises[0])
  fields.ceName.value='散步'
  ctx.saveCustomExDef()
  assert.deepEqual(structuredClone(ctx.state.customExercises),[{...exercise,n:'散步'}])
  ctx.openCustomEx(ctx.state.customExercises[0])
  mode='unit'
  fields.ceKcalPer.value='30'
  ctx.saveCustomExDef()
  assert.deepEqual(structuredClone(ctx.state.customExercises),[{id:'e',n:'散步',extra:'keep',per:10,kcalPer:30,unit:'次'}])
  console.log('PASS',platform,'exercise rename keeps precision and mode changes remove only obsolete fields')
}
async function run() {
  await logout()
  await quickUndo()
  for(const platform of ['android/assets','windows']){dates(platform);templates(platform)}
}
run().catch(e=>{console.error(e);process.exitCode=1})
