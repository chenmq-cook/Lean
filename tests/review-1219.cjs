'use strict'
// Exercise the actual renderer functions with synthetic editor values and a save spy.
const fs = require('node:fs'), path = require('node:path'), vm = require('node:vm')
const assert = require('node:assert/strict')
let failures = 0
function check(name, fn) {
  try { fn(); console.log('PASS', name) }
  catch (e) { failures++; console.log('FAIL', name, e.message) }
}
for (const platform of ['android/assets','windows']) {
  const source = fs.readFileSync(path.join(__dirname, '..', platform, 'renderer/app.js'), 'utf8')
  function fn(name) {
    const i = source.indexOf('function ' + name + '(')
    assert.ok(i >= 0, name)
    return source.slice(i, source.indexOf('\n}', i) + 2)
  }
  check(platform+' ledger day and default meal use the same UTC+8 instant', () => {
    const now=Date.parse('2026-12-18T16:00:01Z')
    class Fixed extends Date {
      constructor(...args){super(...(args.length?args:[now]))}
      static now(){return now}
      getHours(){return this.getUTCHours()}
      getDate(){return this.getUTCDate()}
      getMonth(){return this.getUTCMonth()}
      getFullYear(){return this.getUTCFullYear()}
    }
    const ctx=vm.createContext({Date:Fixed,pad:n=>String(n).padStart(2,'0')})
    vm.runInContext(fn('todayKey')+'\n'+fn('defaultMeal'),ctx)
    assert.equal(ctx.todayKey(),'2026-12-19')
    assert.equal(ctx.defaultMeal(),'breakfast')
  })
  if(platform==='windows')check('Windows birthday-only ledger computes age without saving a manual override',()=>{
    const ctx=vm.createContext({DATA_VERSION:3,DEFAULT_DATA:{profile:{age:25}},DATA_ARRAYS:[],structuredClone,
      todayKey:()=> '2026-12-19'})
    vm.runInContext(['migrateData','captureRawSettings'].map(fn).join('\n'),ctx)
    const raw={version:3,profile:{birthday:'1990-12-19'}}
    const view=ctx.migrateData(raw)
    assert.equal(view.profile.age,36)
    assert.equal('age' in ctx.captureRawSettings(raw,view).profile,false)
    assert.equal(ctx.migrateData({...raw,profile:{birthday:'1990-12-20'}}).profile.age,35)
    assert.equal(ctx.migrateData({...raw,profile:{birthday:'1990-02-30'}}).profile.age,25)
    assert.equal(ctx.migrateData({...raw,profile:{...raw.profile,age:40}}).profile.age,40)
  })
  if(platform==='windows')check('Windows zero age and formula reset stage the exact explicit settings',()=>{
    const fields={},calls=[]
    const ctx=vm.createContext({$:id=>fields[id]??={},settingDrafts:{edit:v=>calls.push(v)}})
    const start=source.indexOf('  const set=(e,values)=>settingDrafts.edit')
    vm.runInContext(source.slice(start,source.indexOf("  $('openData').onclick",start)),ctx)
    fields.sAge.onchange({target:{value:'0'}})
    fields.resetAuto.onclick({})
    assert.deepEqual(structuredClone(calls),[{age:0},{tdeeOverride:null,proTarget:null,deficit:500}])
  })
  function mount() {
    const fields = {}
    const ctx = vm.createContext({
      state: {meals: [], customFoods: []}, viewDate: '2026-12-19',
      visibleMeals: () => ctx.state.meals, uid: () => 'new', saves: 0,
      save: () => ctx.saves++, toast: (_, opts) => {ctx.action = opts?.action},
      renderToday() {}, renderStats() {}, closeModal() {}, clearDraft() {}, cleanupRemovedOriginals() {},
      resetPhotos() {}, rememberFood() {}, mealValue: () => 'lunch', DRAFT_FIELDS: [],
      editingId: null, editingMeal:null, draftPhotos: [], openModal(){}, focusWhenOpen(){}, setMeal(){},
      document:{querySelectorAll:()=>[]},
      round2: n => Math.round(n*100)/100, round1: n => Math.round(n*10)/10,
      $: k => fields[k] ??= {get value(){return this.v??''},set value(x){this.v=String(x)},style:{},dataset:{}, classList:{contains:()=>true}}
    })
    const functions = ['openEdit','numericField','validAmount','foodRatio','gramsOf','addFoodEntry','stepServings','totalsOf']
    if (platform !== 'windows') functions.push('scaleMealValues')
    const start = source.indexOf("$('saveManual').onclick =")
    vm.runInContext(functions.map(fn).join('\n') + '\n' + source.slice(start, source.indexOf('\n  }\n', start)+4), ctx)
    return ctx
  }
  check(platform+' legacy deletion removes only the selected object even with no id or duplicate day',()=>{
    const hits=source.match(/^\s*state\.(?:meals|exercises|customFoods|customExercises|feed|weights) = state\.\w+\.filter\(\(x\) => [^\n]+/gm)
    assert.ok(hits?.length>=8)
    for(const line of hits){
      const table=line.match(/state\.(\w+)/)[1]
      const selected={date:'2026-12-19',name:'item'},other={...selected}
      const ctx={state:{[table]:[selected,other]},m:selected,e:selected,w:selected,p:selected,f:selected,
        editingCustomFood:selected,editingCustomEx:selected}
      vm.runInNewContext(line,ctx)
      assert.equal(ctx.state[table].length,1,table)
      assert.equal(ctx.state[table][0],other)
    }
  })
  for(const legacy of [true,false])check(platform+' rename keeps exact calories and quantities, idless='+legacy,()=>{
    const r=mount()
    const target={...(legacy?{}:{id:'item'}),meal:'lunch',name:'old',servings:1.5,grams:107.6,kcal:101.49,
      protein:4.72,fat:0.52,carbs:14.88}
    const other={...target,name:'other',id:legacy?undefined:'second'}
    r.state.meals=[other,target]
    r.openEdit(target)
    r.$('mName').value='renamed'
    r.$('saveManual').onclick()
    assert.equal(r.state.meals.length,2)
    assert.equal(other.name,'other')
    assert.equal(target.name,'renamed')
    assert.equal(target.kcal,101.49)
    assert.equal(target.protein,4.72)
    assert.equal(target.grams,107.6)
    assert.equal(target.servings,1.5)
    r.openEdit(target)
    r.$('mKcal').value='0'
    r.$('saveManual').onclick()
    assert.equal(target.kcal,0)
    assert.equal(target.grams,107.6)
    assert.equal(target.servings,1.5)
  })
  if(platform!=='windows')check('Android ordinary save does not turn fallback settings into user edits',()=>{
    const ctx=vm.createContext({DATA_VERSION:3,DEFAULT_DATA:{profile:{height:175,sex:'male',age:25,deficit:500}},DATA_ARRAYS:[],
      structuredClone,quickCloudArea:()=>true,reconcileFavorites(){},profileSources:new WeakMap()})
    vm.runInContext(['migrateData','snapshotForSave'].map(fn).join('\n'),ctx)
    ctx.state=ctx.migrateData({version:3,profile:{height:175,custom:'kept'}})
    assert.equal(ctx.state.profile.deficit,500)
    assert.deepEqual(Object.keys(ctx.snapshotForSave().profile).sort(),['custom','height'])
    ctx.state.profile.deficit=400
    assert.equal(ctx.snapshotForSave().profile.deficit,400)
    ctx.state=ctx.migrateData({version:3})
    assert.equal('profile' in ctx.snapshotForSave(),false)
    ctx.state=ctx.migrateData({version:3,profile:null})
    assert.equal(ctx.snapshotForSave().profile,null)
  })
  check(platform+' sparse meal rename leaves missing nutrients absent and accepts an explicit zero',()=>{
    const r=mount()
    const target={id:'tea',meal:'lunch',name:'tea',kcal:0,ts:123,ext:'keep'}
    r.state.meals=[target]
    r.openEdit(target)
    r.$('mName').value='renamed'
    r.$('saveManual').onclick()
    assert.deepEqual(target,{id:'tea',meal:'lunch',name:'renamed',kcal:0,ts:123,ext:'keep'})
    r.openEdit(target)
    r.$('mProtein').value='0'
    r.$('saveManual').onclick()
    assert.equal(target.protein,0)
    assert.equal(Object.hasOwn(target,'fat'),false)
  })
  check(platform+' manual 0 kcal and photo persist, blank energy rejected', () => {
    const r = mount()
    r.$('mName').value = 'tea'
    r.$('saveManual').onclick()
    assert.equal(r.saves, 0)
    r.$('mKcal').value = '0'
    r.draftPhotos = ['tea.jpg']
    r.$('saveManual').onclick()
    assert.equal(r.saves, 1)
    assert.equal(r.state.meals[0].kcal, 0)
    assert.equal(r.state.meals[0].photo, 'tea.jpg')
  })
  check(platform+' sparse custom nutrition can be recorded and summed', () => {
    const r = mount()
    assert.equal(r.addFoodEntry({n:'tea',k:0,custom:true},1,'lunch'),true)
    assert.equal(r.saves,1)
    assert.equal(r.totalsOf(r.state.meals).kcal,0)
  })
  check(platform+' weighed and unmeasured rows stay distinct, weighed repeats merge', () => {
    const r = mount()
    r.state.meals.push({id:'hand', name:'rice', kcal:50, grams:0, servings:0, meal:'lunch', date:r.viewDate})
    for (const g of [100,50]) assert.ok(r.addFoodEntry({n:'rice',k:116,p:3},g,'lunch'))
    assert.equal(r.state.meals.length,2)
    assert.equal(r.state.meals[1].grams,150)
    assert.equal(r.totalsOf(r.state.meals).kcal,224)
    assert.equal(r.saves,2)
  })
  check(platform+' stepper undo follows an identical refreshed row and respects a later edit', () => {
    const r = mount()
    r.state.meals.push({id:'photo', name:'rice',kcal:120,photo:'local',servings:1})
    r.stepServings(r.state.meals[0],1)
    assert.equal(r.state.meals[0].kcal,240)
    r.state = structuredClone(r.state)
    r.action.run()
    assert.equal(r.state.meals[0].kcal,120)
    assert.equal('protein' in r.state.meals[0],false)
    r.stepServings(r.state.meals[0],1)
    r.state.meals[0].kcal = 400
    r.action.run()
    assert.equal(r.state.meals[0].kcal,400)
  })
}
process.exitCode = failures ? 1 : 0
