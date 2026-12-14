// Lean v3 → per-request aggregate. No arbitrary text, identifiers or disk access.
(() => {
  'use strict'
  const ranges = [1,7,14,30]
  const scopes = ['meals','exercises','weights','goals']
  const DAY=86400000
  const isDay=d=>typeof d==='string' && /^\d{4}-\d\d-\d\d$/.test(d) &&
    Number.isFinite(Date.parse(d)) && new Date(d).toISOString().slice(0,10)===d
  const valid=(n,cap=1000000,min=0)=>Number.isFinite(n)&&n>=min&&n<=cap
  const fmt=(n,d=1)=>Number(n.toFixed(d))
  const unit=(val,suffix,d=1)=>val==null?'未记录':fmt(val,d)+' '+suffix
  function total(rows,k,cap=1000000){
    if(!rows.length||!rows.every(x=>valid(x[k],cap)))return null
    return rows.reduce((sum,r)=>sum+r[k],0)
  }
  function build(db,{selected=[],days=7,end,daily=false}={}){
    const pick=new Set(scopes.filter(k=>selected.includes(k)))
    if(!pick.size)return ''
    if(!ranges.includes(days)||!isDay(end))throw Error('请检查日期和天数。')
    const out=['【Lean · 已选摘要】']
    const dates=Array.from({length:days},(_,i)=>new Date(Date.parse(end)+(i-days+1)*DAY).toISOString().slice(0,10))
    const range=dates[0]+' 至 '+dates.at(-1)
    if([...pick].some(k=>k!=='goals')){
      out.push((daily?'记录区间：'+range:'记录区间：连续 '+days+' 天（未附日期）')+'。缺少记录不代表当天为零，日均只按有记录的天数计算。')
    }
    const buckets=key=>{
      const map=new Map(dates.map(date=>[date,[]]))
      for(const row of db[key]||[])map.get(row.date)?.push(row)
      return [...map].filter(([,rows])=>rows.length)
    }
    if(pick.has('meals')){
      const recorded=buckets('meals')
      const nutrition=(rows,n=1)=>{
        const value=k=>{const sum=total(rows,k);return sum===null?null:sum/n}
        return '热量 '+unit(value('kcal'),'kcal')+'，蛋白质 '+unit(value('protein'),'g')+'，碳水 '+unit(value('carbs'),'g')+'，脂肪 '+unit(value('fat'),'g')
      }
      out.push('','【饮食】记录 '+recorded.length+' / '+days+' 天。')
      if(recorded.length)out.push('记录日均：'+nutrition(recorded.flatMap(([,rows])=>rows),recorded.length)+'。')
      if(daily)for(const [date,rows] of recorded)out.push(date+'：'+nutrition(rows))
    }
    if(pick.has('exercises')){
      const recorded=buckets('exercises')
      const describe=rows=>{
        const timed=rows.filter(e=>valid(e.minutes,1440,0.01)||((!e.unit||e.unit==='分钟')&&valid(e.qty,1440,0.01)))
        const min=timed.reduce((n,e)=>n+(valid(e.minutes,1440,0.01)?e.minutes:e.qty),0)
        return rows.length+' 条，估算消耗 '+unit(total(rows,'kcal'),'kcal')+'，已记时长 '+(timed.length?fmt(min)+' 分钟':'未知')+
          (timed.length<rows.length?'（'+(rows.length-timed.length)+' 条不含时长）':'')
      }
      out.push('','【运动】记录 '+recorded.length+' / '+days+' 天。')
      if(recorded.length)out.push('合计：'+describe(recorded.flatMap(([,rows])=>rows))+'。未计入预算抵扣。')
      if(daily)for(const [date,rows] of recorded)out.push(date+'：'+describe(rows))
    }
    if(pick.has('weights')){
      const data=buckets('weights').map(([date,rows])=>[date,rows.filter(w=>valid(w.kg,1000,0.01)).at(-1)?.kg])
        .filter(([,kg])=>kg!=null)
      out.push('','【体重】有效记录 '+data.length+' / '+days+' 天，每天按最后一笔有效记录统计。')
      if(data.length){
        const first=data[0][1],last=data.at(-1)[1]
        out.push('记录日均 '+unit(data.reduce((n,[,kg])=>n+kg,0)/data.length,'kg',2)+'。'+
          (data.length>1?'末次较首次变化 '+unit(last-first,'kg',2)+'。':'仅有一天记录，不能判断趋势。'))
        if(daily)for(const [date,kg] of data)out.push(date+'：'+unit(kg,'kg',2))
      }
    }
    if(pick.has('goals')){
      const p=db.profile||{}
      out.push('','【当前目标设置】仅供了解当前计划，不用于判断过去日期是否达标。可能包含默认值，不代表实际摄入、消耗或健康建议。')
      const fields=[]
      if(valid(p.targetWeight,1000,0.01))fields.push('目标体重 '+unit(p.targetWeight,'kg',2))
      if(valid(p.deficit,100000,-100000))fields.push('每日计划'+(p.deficit>=0?'缺口 ':'盈余 ')+unit(Math.abs(p.deficit),'kcal'))
      if(valid(p.proTarget,10000,0.01))fields.push('每日蛋白质 '+unit(p.proTarget,'g'))
      if(valid(p.carbTarget,10000,0.01))fields.push('每日碳水 '+fmt(p.carbTarget)+(valid(p.carbRange,10000,0.01)?' ± '+fmt(p.carbRange):'')+' g')
      if(valid(p.exerciseCredit,1))fields.push('运动抵扣比例 '+fmt(p.exerciseCredit*100)+'%')
      out.push((fields.join('，')||'暂无可分享的手动目标')+'。不附由个人资料推算的指标。')
    }
    return out.join('\n')
  }
  const api=Object.freeze({build})
  if(typeof module==='object'&&module.exports)module.exports=api
  else window.LeanSummary=api
})()
