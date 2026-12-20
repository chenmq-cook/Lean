'use strict'
// Isolated transport experiment. No URL, credentials, renderer operation or
// fallback permission lives here. The full canonical app plan is also checked.
const uuid=/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/
const exact=(x,keys)=>x&&typeof x==='object'&&!Array.isArray(x)&&Object.keys(x).sort().join(',')===keys
const valid=x=>{if(!x)throw Error('not an exact meal append')}
function append(core,base,id,revision,beforeHash,body) {
  const extra=Object.hasOwn(body,'customFood')
  valid(exact(body,extra?'accountId,after_hash,base_hash,base_revision,customFood,meal':'accountId,after_hash,base_hash,base_revision,meal'))
  valid(body.accountId===id&&body.base_revision===revision&&revision>=1&&Number.isSafeInteger(revision+1))
  valid(body.base_hash===beforeHash&&Buffer.byteLength(JSON.stringify(body))<4096)
  const m=body.meal
  valid(typeof m?.id==='string'&&uuid.test(m.id)&&typeof m.name==='string'&&m.name.trim()&&
    Number.isFinite(m.kcal)&&m.kcal>=0&&Buffer.byteLength(JSON.stringify(m))<3500)
  valid(core.canonical(core.project({version:3,meals:[m],weights:[],exercises:[],customFoods:[]}).meals)===core.canonical([m]))
  const ids=new Set([...base.meals,...base.customFoods].map(v=>String(v.id).toLowerCase()))
  valid(!ids.has(m.id))
  const data={...base,meals:[...base.meals,m]}
  if(extra){
    const c=body.customFood
    valid(exact(c,'c,f,id,k,n,p')&&typeof c.id==='string'&&uuid.test(c.id)&&c.id!==m.id&&!ids.has(c.id))
    valid(c.n===m.name.trim()&&c.k===Math.round(m.kcal)&&!base.customFoods.some(f=>f.n===c.n)&&!base.favorites?.includes(c.n))
    for(const [k,n] of [['c','carbs'],['f','fat'],['p','protein']])valid(c[k]===Math.round((m[n]??0)*10)/10)
    data.customFoods=[...base.customFoods,c]
  }
  valid(core.hash(data)===body.after_hash)
  return data
}
function command(core,base,id,revision,beforeHash,remote) {
  const body={accountId:id,base_revision:revision,base_hash:beforeHash,after_hash:core.hash(remote),meal:remote.meals.at(-1)}
  if(remote.customFoods.length===base.customFoods.length+1)body.customFood=remote.customFoods.at(-1)
  const computed=append(core,base,id,revision,beforeHash,body)
  valid(core.canonical(computed)===core.canonical(remote))
  return body
}
module.exports={append,command}
