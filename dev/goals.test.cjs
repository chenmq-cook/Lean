'use strict'
const assert = require('node:assert/strict')
const { test } = require('node:test')
const path = require('node:path')
const fs = require('node:fs')
const vm = require('node:vm')
const os = require('node:os')
const app = path.resolve(process.env.LEAN_TEST_APP || path.join(__dirname, '..'))
const { remember, balance, at } = require(path.join(app, 'renderer/goals.js'))
const p = { baseline: 2300, deficit: 500, exerciseCredit: 0.8, kcalLow: 70, kcalFuzz: 100 }
const first = '2024-02-28', leap = '2024-02-29', next = '2024-03-01'

test('dates before first evidence and malformed change points stay unknown', () => {
  const db = { meals: [{ date: first, kcal: 1700 }] }
  assert.equal(at(db.goalHistory, first), null)
  assert.equal(remember(db, '2025-02-29', p), false)
  assert.equal(remember(db, first, { ...p, baseline: '2300' }), false)
  assert.equal(remember(db, leap, { ...p, extra: 'not part of a target' }), true)
  assert.deepEqual(at(db.goalHistory, leap), p)
  assert.equal(balance(at(db.goalHistory, first), 500, 1700).budget, null)
  const damaged = { ...db.goalHistory, [next]: { ...p, exerciseCredit: 2 } }
  assert.equal(at(damaged, '2024-03-08'), null)
  assert.equal(db.meals[0].kcal, 1700)
})
test('effective intervals include unvisited days; same-day edits replace only the current change point', () => {
  const db = {}
  remember(db, first, p)
  assert.equal(remember(db, leap, p), false)
  assert.equal(remember(db, next, { ...p, deficit: 330 }), true)
  assert.equal(remember(db, next, { ...p, deficit: 300 }), true)
  assert.equal(Object.keys(db.goalHistory).length, 2)
  const reloaded = JSON.parse(JSON.stringify(db))
  for (const day of [first, leap]) {
    const g = at(reloaded.goalHistory, day)
    assert.equal(balance(g, 0, 1700).budget, 1800)
    assert.equal(balance(g, 0, 1750).remaining, 50)
    assert.equal(balance(g, 0, 1750).deficit, 550)
  }
  assert.equal(balance(at(reloaded.goalHistory, next), 0, 1750).budget, 2000)
})
test('zero base / zero credit / surplus settings are numbers, not missing days', () => {
  assert.equal(balance({ ...p, baseline: 500 }, 0, 200).budget, 0)
  assert.equal(balance({ ...p, exerciseCredit: 0 }, 800, 1800).remaining, 0)
  assert.equal(balance({ ...p, deficit: -150 }, 100, 0).budget, 2530)
  assert.equal(balance(p, 250, 0).budget, 2000)
  assert.equal(balance(p, 0, 0).budget, 1800)
})
function journal(dir) {
  const file=path.join(dir,'data.json')
  const handlers=new Map()
  const electron = {
    ipcMain:{handle:(name,fn)=>handlers.set(name,fn)},
    app:{getPath:()=>dir,requestSingleInstanceLock:()=>false,quit(){},on(){}},
    dialog:{showOpenDialog:async()=>({canceled:false,filePaths:[path.join(dir,'copy.json')]})}
  }
  const context={require:id=>id==='electron'?electron:require(id), __dirname:app, Buffer,console,
    process:{env:{LEAN_DATA_FILE:file},platform:process.platform}}
  vm.runInNewContext(fs.readFileSync(path.join(app,'main.js'),'utf8'),context)
  return (name,...args)=>handlers.get(name)(null,...args)
}
test('desktop IPC: backup and restore keep historical and current goals and dates distinct', t => {
  const tmp=fs.mkdtempSync(path.join(os.tmpdir(),'lean-goals-'))
  t.after(()=>fs.rmSync(tmp,{recursive:true,force:true}))
  const stores=['a','b'].map(name=>{
    const dir=path.join(tmp,name)
    fs.mkdirSync(dir)
    fs.writeFileSync(path.join(dir,'backup.json'),JSON.stringify({dir:tmp}))
    return journal(dir)
  })
  const [src,dst]=stores
  src('data:load');dst('data:load')
  const db={version:3,profile:{deficit:300,tdeeOverride:2300},meals:[{date:leap,name:'food',kcal:1750,id:'test'}]}
  remember(db, first, p)
  remember(db, next, {...p,deficit:300})
  src('data:save',db)
  const out=src('backup:now')
  assert.equal(out.ok,true)
  assert.equal(dst('backup:inspect',out.path).records,1)
  assert.equal(dst('backup:restore',out.path).ok,true)
  const loaded=dst('data:load')
  assert.equal(balance(at(loaded.goalHistory,leap),0,loaded.meals[0].kcal).remaining,50)
  assert.equal(at(loaded.goalHistory,next).deficit,300)
})
