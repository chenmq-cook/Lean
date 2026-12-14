'use strict'
// Synthetic Linux Electron smoke tests; pass LEAN_TEST_APP to check an unpacked app.
const {_electron}=require('playwright')
const assert=require('node:assert/strict')
const fs=require('node:fs'),os=require('node:os'),path=require('node:path')
const root=process.env.LEAN_TEST_APP||path.resolve(__dirname,'..')
const errors=[]
let app,p
const tmp=fs.mkdtempSync(path.join(os.tmpdir(),'lean-guard-ui-'))
const empty=JSON.stringify({version:3,meals:[],profile:{age:25}})
const meal={name:'测试餐',meal:'breakfast',date:'2026-12-10',kcal:200}
const full=JSON.stringify({version:3,meals:[meal]})
const dir=n=>path.join(tmp,n)
const file=n=>path.join(dir(n),'data.json')
function put(n,label,value) {
  const pathName=path.join(dir(n),label)
  fs.mkdirSync(path.dirname(pathName),{recursive:true})
  fs.writeFileSync(pathName,value)
}
async function launch(n) {
  const env={HOME:tmp,PATH:process.env.PATH,LEAN_USER_DATA:dir(n),LEAN_DATA_FILE:file(n),LOCALAPPDATA:tmp+'/local',LANG:'C.UTF-8',TZ:'Asia/Shanghai',XDG_CACHE_HOME:tmp+'/cache',XDG_CONFIG_HOME:tmp+'/config',XDG_RUNTIME_DIR:tmp+'/run'}
  for (const k of ['LEAN_USER_DATA','LOCALAPPDATA','XDG_CACHE_HOME','XDG_CONFIG_HOME','XDG_RUNTIME_DIR'])fs.mkdirSync(env[k],{mode:0o700,recursive:true})
  // Linux CI cannot create Unix-domain sockets; only the per-app singleton lock is mocked.
  const start=path.join(tmp,'test-main.cjs')
  fs.writeFileSync(start, "const {app}=require('electron');app.requestSingleInstanceLock=()=>true;require("+JSON.stringify(path.join(root,'main.js'))+");")
  app=await _electron.launch({executablePath:process.env.ELECTRON_PATH,args:['--disable-gpu','--no-sandbox','--ozone-platform=headless',start],env,timeout:17000})
  p=await app.firstWindow({timeout:10000}); p.setDefaultTimeout(5000)
  p.on('pageerror',e=>errors.push(e.message))
  p.on('request',r=>{if(/^https?:/i.test(r.url()))errors.push('Unexpected HTTP')})
  await p.waitForFunction(()=>document.readyState==='complete' && document.querySelector('#recoveryPanel') && (bootOk || !document.querySelector('#recoveryPanel').hidden))
}
async function close() {
  const done=app.waitForEvent('close',{timeout:7000})
  await p.locator('#winClose').click({noWaitAfter:true}).catch(e=>{if(!p.isClosed())throw e})
  await done; app=null
}
async function shot(label) {
  if(process.env.LEAN_SHOTS) {
    await p.waitForTimeout(240)
    fs.mkdirSync(process.env.LEAN_SHOTS,{recursive:true})
    await p.screenshot({path:path.join(process.env.LEAN_SHOTS,label+'.png')})
  }
}
async function run(){
  put('blank','data.json',empty)
  put('blank','data.json.bak',full)
  await launch('blank')
  assert.equal(await p.evaluate(()=>bootOk),false)
  await p.locator('#keepEmpty').waitFor()
  await shot('blank')
  await close()
  assert.equal(fs.readFileSync(file('blank'),'utf8'),empty)
  assert.equal(fs.readFileSync(file('blank')+'.bak','utf8'),full)
  console.log('PASS: actual close left both empty primary and nonempty backup untouched')
  await launch('blank')
  await p.locator('#keepEmpty').waitFor()
  await p.evaluate(()=>{window.confirm=()=>true})
  await p.locator('#keepEmpty').click({noWaitAfter:true})
  await p.waitForFunction(()=>document.readyState==='complete' && document.querySelector('#recoveryPanel') && bootOk)
  assert.equal(await p.evaluate(()=>state.meals.length),0)
  await close()
  await launch('blank')
  assert.equal(await p.evaluate(()=>bootOk && state.meals.length===0),true)
  assert.equal(fs.readFileSync(file('blank')+'.bak','utf8'),full)
  await close()
  console.log('PASS: intentional blank remains blank on reopen; backup preserved')
  put('snapshot','auto-backup/data-20261210.json',full)
  await launch('snapshot')
  await p.locator('#recoverRecords').click({noWaitAfter:true})
  await p.locator('.restore-row').first().waitFor()
  await shot('snapshot')
  await p.evaluate(()=>{window.confirm=()=>false})
  await p.locator('.restore-row').first().click({noWaitAfter:true})
  await p.waitForTimeout(120)
  assert.equal(fs.existsSync(file('snapshot')),false)
  await p.evaluate(()=>{window.confirm=()=>true})
  await p.locator('.restore-row').first().click({noWaitAfter:true})
  await p.waitForFunction(()=>document.readyState==='complete' && document.querySelector('#recoveryPanel') && bootOk)
  assert.equal(await p.evaluate(()=>state.meals[0].name),'测试餐')
  await close()
  console.log('PASS: snapshot-only prompt, cancel, manual restore and reload')
  const broken=JSON.stringify({version:3,meals:[meal],favorites:{oldShape:1}})
  put('broken','data.json',broken)
  put('broken','data.json.bak',empty)
  await launch('broken')
  assert.equal(await p.locator('#keepEmpty').isVisible(),false)
  await p.locator('#recoverRecords').click({noWaitAfter:true})
  await p.locator('.restore-row').filter({hasText:'上次保存'}).click({noWaitAfter:true})
  await p.locator('.toast-msg').filter({hasText:'未恢复'}).waitFor()
  await shot('corrupt')
  await p.evaluate(()=>{window.confirm=msg=>msg.includes('legacyFavorites')&&msg.includes('记录 1 条')})
  await p.locator('.restore-row').filter({hasText:'当前主文件'}).click({noWaitAfter:true})
  await p.waitForFunction(()=>document.readyState==='complete' && document.querySelector('#recoveryPanel') && bootOk)
  assert.equal(await p.evaluate(()=>state.legacyFavorites.oldShape),1)
  await close()
  assert.ok(fs.readdirSync(dir('broken')).some(n=>n.startsWith('data-before-restore-')&&fs.readFileSync(path.join(dir('broken'),n),'utf8')===broken))
  console.log('PASS: empty .bak rejected, recover after explicit approval, preserved original')
  for(const v of [1,2,3]){
    const doc=JSON.stringify({version:v,meals:[meal],customFoods:[{n:'测试食物',k:60}],extra:{keep:17}})
    put('v'+v,'data.json',doc)
    await launch('v'+v)
    assert.equal(await p.evaluate(()=>bootOk && state.meals[0].name==='测试餐'&&state.customFoods[0].n==='测试食物'&&state.extra.keep===17),true)
    await close()
    assert.equal(JSON.parse(fs.readFileSync(file('v'+v))).meals[0].name,meal.name)
  }
  console.log('PASS: v1/2/3 real renderer upgrade + close; no network, no page errors')
  assert.deepEqual(errors,[])
}
run().catch(e=>{console.error(e);process.exitCode=1}).finally(async()=>{if(app)await app.close();fs.rmSync(tmp,{recursive:true,force:true})})
