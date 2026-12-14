'use strict'
// Run on Linux Electron in a new temporary profile. CLI calls are simulated and never launched.
const { _electron }=require('playwright'),fs=require('node:fs'),os=require('node:os'),path=require('node:path'),assert=require('node:assert/strict')
const base=process.env.LEAN_TEST_APP||path.resolve(__dirname,'..'),tmp=fs.mkdtempSync(path.join(os.tmpdir(),'lean-gpt-ui-'))
const env={HOME:tmp,PATH:process.env.PATH,LEAN_USER_DATA:tmp+'/profile',LEAN_DATA_FILE:tmp+'/profile/data.json',LOCALAPPDATA:tmp+'/local',LANG:'C.UTF-8',TZ:'Asia/Shanghai',XDG_CACHE_HOME:tmp+'/cache',XDG_CONFIG_HOME:tmp+'/config',XDG_RUNTIME_DIR:tmp+'/run'}
for(const k of ['LEAN_USER_DATA','LOCALAPPDATA','XDG_CACHE_HOME','XDG_CONFIG_HOME','XDG_RUNTIME_DIR'])fs.mkdirSync(env[k],{mode:0o700})
const start=path.join(tmp,'app.cjs'),adapter=path.join(base,'main/gpt.js'),errors=[]
let app,p
const g=field=>p.locator('[data-gpt-'+field+']')
const press=key=>p.keyboard.press(key)
async function shot(name){
 if(process.env.LEAN_SHOTS){fs.mkdirSync(process.env.LEAN_SHOTS,{recursive:true});await p.screenshot({path:path.join(process.env.LEAN_SHOTS,name+'.png')})}
}
async function resize(w,h){
 await app.evaluate(({BrowserWindow},size)=>BrowserWindow.getAllWindows()[0].setContentSize(...size),[w,h])
 await p.waitForFunction(w=>innerWidth===w,w)
}
async function launch(mock){
 fs.writeFileSync(start,[
  "const {app,dialog}=require('electron'); app.requestSingleInstanceLock=()=>true;",
  'dialog.showSaveDialog=async()=>({canceled:false,filePath:'+JSON.stringify(tmp+'/export.json')+'});',
  'globalThis.calls=[];',
  mock?'const engine=require('+JSON.stringify(adapter)+');engine.handlers=()=>({gptStatus:async()=>({available:true,setup:"example",version:engine.SUPPORTED.join(" 或 "),notice:"模拟状态 · 不会联网",models:engine.CANDIDATES.map(id=>({id,efforts:engine.LEVELS}))}),gptRun:async req=>{globalThis.calls.push(req);return "模拟草稿 <img src=x> 仅供测试"},gptCancel:()=>true});':'',
  'require('+JSON.stringify(path.join(base,'main.js'))+');'
 ].join('\n'))
 app=await _electron.launch({executablePath:process.env.ELECTRON_PATH,args:['--disable-gpu','--no-sandbox','--ozone-platform=headless',start],env,timeout:18000})
 p=await app.firstWindow({timeout:10000});p.setDefaultTimeout(5000)
 p.on('pageerror',e=>errors.push(e.message))
 p.on('request',req=>{if(/^https?:/i.test(req.url()))errors.push('unexpected HTTP')})
 await resize(940,660)
 await g('open').waitFor()
 assert.equal(await p.evaluate(()=>foods.length),2526)
 assert.equal(await p.evaluate(()=>exerciseLib.length),34)
}
const waitReady=()=>p.waitForFunction(()=>document.querySelector('[data-gpt-status]')&&!document.querySelector('[data-gpt-choose]').disabled)
async function run(){
 await launch(false)
 await shot('home')
 await g('open').click();await waitReady()
 assert.equal(await g('input').inputValue(),'')
 assert(await g('send').isDisabled())
 assert.match(await g('status').innerText(),/codex.exe/)
 await shot('assistant')
 await g('setup').locator('summary').click()
 assert.match(await g('setup').innerText(),/0\.173\.0 或 0\.172\.0-alpha\.2/)
 await shot('setup')
 await g('setup').locator('summary').click()
 await g('advice').click();await g('all').click()
 assert.match(await g('preview').inputValue(),/记录 0 \/ 7 天/)
 await press('Escape');await press('Escape')
 await g('input').waitFor({state:'detached'})
 await p.evaluate(async()=>{
  const d=todayKey()
  state.meals.push({id:'f1',name:'餐食秘密',meal:'breakfast',date:d,grams:100,protein:32,carbs:39,fat:10,kcal:500})
  state.exercises.push({id:'e1',name:'运动秘密',date:d,unit:'分钟',minutes:35,kcal:204})
  state.weights.push({date:d,kg:72.3})
  state.profile.targetWeight=71
  state.customFoods.push({id:'secret',n:'秘密自建',k:123,c:13,p:4,f:3})
  state.extraLocalField='不应发送'
  await saveNow(true)
 })
 await app.close();app=null
 await launch(true)
 const before=JSON.parse(fs.readFileSync(env.LEAN_DATA_FILE))
 assert.equal(before.customFoods[0].n,'秘密自建')
 await p.locator('[data-view=stats]').click()
 await p.locator('#statPeriod [data-period=month]').click()
 await g('stats').click();await waitReady()
 await g('model').selectOption('gpt-6.2-sol')
 await g('effort').selectOption('max')
 assert.equal(await g('effort').locator('option').count(),5)
 await p.locator('[data-template="0"]').click()
 const initial=await g('input').inputValue()
 assert.match(initial,/饮食结构/)
 await g('advice').click()
 assert.equal(await g('days').inputValue(),'30')
 assert.equal(await g('preview').inputValue(),'');assert(await g('apply').isDisabled())
 await g('scope=meals').check()
 assert.match(await g('preview').inputValue(),/500 kcal/)
 assert.doesNotMatch(await g('preview').inputValue(),/秘密|kg|运动|目标|\d{4}-\d{2}-/)
 await g('all').click()
 assert(!(await g('daily').isChecked()))
 const overview=await g('preview').inputValue()
 assert.match(overview,/72\.3 kg/);assert.match(overview,/71 kg/)
 assert.doesNotMatch(overview,/不应发送|秘密|\d{4}-\d{2}-/)
 await shot('scopes')
 await g('daily').check()
 assert.match(await g('preview').inputValue(),/\d{4}-\d{2}-/)
 await g('none').click()
 assert.equal(await g('preview').inputValue(),'')
 assert(!(await g('daily').isChecked()))
 await g('days').selectOption('7');await g('all').click()
 await resize(1220,840);await shot('scopes-large')
 const payload=await g('preview').inputValue()
 await g('apply').click()
 assert.equal(await g('input').inputValue(),initial+'\n\n'+payload)
 assert.equal((await app.evaluate(()=>globalThis.calls)).length,0)
 await g('input').fill('核对后提问：'+payload)
 await g('send').click()
 await g('output').waitFor()
 assert.match(await g('output').innerText(),/<img src=x>/)
 assert.equal(await g('output').locator('img').count(),0)
 assert.deepEqual(await app.evaluate(()=>globalThis.calls),[{text:'核对后提问：'+payload,model:'gpt-6.2-sol',effort:'max'}])
 await shot('draft')
 await press('Escape');await g('accept').click()
 await g('input').waitFor({state:'detached'})
 assert.deepEqual(JSON.parse(fs.readFileSync(env.LEAN_DATA_FILE)),before)
 await g('open').click();await waitReady()
 assert.equal(await g('input').inputValue(),'')
 await press('Escape')
 const result=await p.evaluate(()=>window.lean.exportBackup())
 assert.equal(result.ok,true)
 const backup=fs.readFileSync(tmp+'/export.json','utf8')
 assert.match(backup,/秘密自建/)
 assert.doesNotMatch(backup,/核对后提问|模拟草稿|Lean-Codex|gpt-6/)
 assert.equal(await p.evaluate(()=>!!window.lean.windowCtl.isMaximized),true)
 assert.deepEqual(errors,[])
 await app.close();app=null
 assert.deepEqual(JSON.parse(fs.readFileSync(env.LEAN_DATA_FILE)),before)
 console.log('PASS native offline state; real sidebar/stats and dialogs; synthetic prompts, exact request + inert draft; persisted custom food, no changes to backup or records')
}
run().catch(async err=>{console.error(err);if(p&&!p.isClosed())await shot('failed');process.exitCode=1}).finally(async()=>{if(app)await app.close();fs.rmSync(tmp,{recursive:true,force:true})})
