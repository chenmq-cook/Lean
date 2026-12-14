'use strict'
const path=require('node:path')
const {test}=require('node:test')
const assert=require('node:assert/strict')
const {build}=require(path.join(process.env.LEAN_TEST_APP||path.resolve(__dirname,'..'),'renderer/gpt-summary.js'))
const end='2024-01-02',date='2023-12-31',secret='PRIVATE-TEXT-99'
const meal=(date,kcal)=>({id:secret,date,kcal,carbs:80,protein:20,fat:6,foodName:secret,image:secret})
const db={
  profile:{name:secret,age:49,height:180,birthday:'1972-12-01',targetWeight:67,carbTarget:170,carbRange:10,deficit:-210,exerciseCredit:0.8},
  meals:[meal(date,500),meal(date,100),meal(end,300),meal('2023-12-26',99999),meal('2024-01-03',99999)],
  exercises:[{date,unit:'个',qty:120,kcal:40,name:secret},{date:end,unit:'分钟',qty:25,kcal:120}],
  weights:[{date,kg:71},{date,kg:70},{date:end,kg:69},{date:end,kg:0}],
  customFoods:[{name:secret,kcal:88145}],posts:[{text:secret,image:secret}]
}
const query=(...selected)=>build(db,{selected,end})
test('no selection means no data, even for unknown keys',()=>{
  assert.equal(build(db),'')
  assert.equal(query('profile','customFoods','posts'),'')
})
test('all scope combinations are explicit, aggregate-only unless daily, no identifiers or mutations',()=>{
  const snapshot=structuredClone(db)
  const keys=['meals','exercises','weights','goals']
  const labels=['饮食','运动','体重','当前目标设置']
  for(let mask=1;mask<16;mask++)for(const daily of [false,true]){
    const selected=keys.filter((_,i)=>mask&(1<<i))
    const s=build(db,{selected,end,daily})
    labels.forEach((v,i)=>assert.equal(s.includes('【'+v+'】'),!!(mask&(1<<i))))
    assert.doesNotMatch(s,/PRIVATE|88145|99999|1972|生日|年龄|身高/)
    assert.equal(s.includes(date),daily&&!!(mask&7))
    if(!daily)assert.doesNotMatch(s,/\d{4}-\d\d-\d\d/)
  }
  assert.deepEqual(db,snapshot)
})
test('averages use recorded days only, counts and minute-based exercises are not confused',()=>{
  assert.match(query('meals'),/2 \/ 7 天。\n记录日均：热量 450 kcal，蛋白质 30 g，碳水 120 g，脂肪 9 g/)
  assert.match(query('exercises'),/估算消耗 160 kcal，已记时长 25 分钟（1 条不含时长）/)
  assert.match(query('weights'),/记录日均 69.5 kg。末次较首次变化 -1 kg/)
  assert.match(query('goals'),/计划盈余 210 kcal，每日碳水 170 ± 10 g，运动抵扣比例 80%/)
})
test('period end inclusive, absent dates and single weigh-in are never assigned a trend',()=>{
  const s=build(db,{selected:['meals','weights'],daily:true,days:1,end})
  assert.match(s,/2024-01-02：热量 300 kcal/)
  assert.match(s,/仅有一天记录，不能判断趋势/)
  assert.doesNotMatch(s,/2023-|99999|末次较首次变化/)
  assert.match(build({},{selected:['weights'],end}),/有效记录 0 \/ 7 天/)
  assert.throws(()=>build(db,{end:'2024-02-31',selected:['meals']}))
  assert.throws(()=>build(db,{end,days:20,selected:['meals']}))
})
test('malformed numeric fields are never used as free text',()=>{
  const s=build({meals:[{date:end,protein:Infinity,carbs:-7,kcal:secret}],profile:{targetWeight:secret}},
    {selected:['meals','goals'],end,daily:true})
  assert.doesNotMatch(s,/PRIVATE|NaN|Infinity|-7/)
  assert.match(s,/热量 未记录/)
})
