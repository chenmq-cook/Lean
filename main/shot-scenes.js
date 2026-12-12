/**
 * 截图用的界面场景。main/index.js 只在设置 LEAN_SHOT / LEAN_SHOT_DIR 时才加载它。
 *
 * 每个场景是一段在渲染层执行的 JS，执行完等 650ms 再截图。
 * 新增场景：在 shotFor 里加一个 `name === 'xxx'` 分支即可。
 *
 * @param {string} name 场景名，同时也是输出文件名
 * @returns {string} 在页面里执行的表达式
 */
function shotFor(name) {
  return (
    name === 'modal'
      ? "activateView('today'); openModal();"
      : name === 'kfcfood'
        ? "activateView('today'); openModal(); const s=document.getElementById('foodSearch'); s.value='肯德基'; s.dispatchEvent(new Event('input'));"
        : name === 'recentstrip'
        ? "activateView('today'); openModal();"
        : name === 'recentafter'
          ? "activateView('today'); openModal(); setTimeout(()=>{const q=document.getElementById('foodSearch'); q.value='蛋'; q.dispatchEvent(new Event('input')); document.getElementById('recentStrip').style.display='';},350);"
      : name === 'draft'
          ? "activateView('today'); localStorage.setItem('lean.foodDraft.v1', JSON.stringify({q:'鸡胸',tab:'search',m:{mName:'自制三明治',mKcal:'320',mCarbs:'35',mFat:'12',mProtein:'18'}})); openModal();"
          : name === 'bkfood'
          ? "activateView('today'); openModal(); const s=document.getElementById('foodSearch'); s.value='巨无霸'; s.dispatchEvent(new Event('input'));"
      : name === 'kcfsugar'
          ? "activateView('today'); openModal(); const s=document.getElementById('foodSearch'); s.value='肯德基'; s.dispatchEvent(new Event('input'));"
        : name === 'photoform'
        ? "activateView('today'); openModal(); setTimeout(()=>{document.querySelector('#modal .tabs button[data-tab=\"manual\"]').click(); const n=document.getElementById('mName'); n.value='测试带图面包'; n.dispatchEvent(new Event('input')); const k=document.getElementById('mKcal'); k.value='210'; k.dispatchEvent(new Event('input'));},300);"
      : name === 'cfform'
        ? "activateView('settings'); setTimeout(()=>{document.getElementById('addCustomFood').click();},300);"
      : name === 'phototest'
        ? "activateView('today'); openModal(); setTimeout(async ()=>{const b=document.querySelector('#modal .tabs button[data-tab=\"manual\"]'); if(b) b.click();const n=document.getElementById('mName'); n.value='测试苹果'; n.dispatchEvent(new Event('input'));const k=document.getElementById('mKcal'); k.value='95'; k.dispatchEvent(new Event('input'));const r = await window.__autoDraftFromTest(); console.log('DRAFT_RESULT', r);setTimeout(()=>{ document.getElementById('saveManual').click(); console.log('SAVED_CLICKED'); },500);},400);"
      : name === 'photolist'
        ? "activateView('today');"
      : name === 'kfchongdou'
          ? "activateView('today'); openModal(); const s=document.getElementById('foodSearch'); s.value='红豆派'; s.dispatchEvent(new Event('input'));"
          : name === 'exmodal'
        ? "activateView('today'); openExModal();"
        : name === 'fooddetail'
          ? "activateView('today'); openModal(); const s=document.getElementById('foodSearch'); s.value='米饭'; s.dispatchEvent(new Event('input')); setTimeout(()=>{const r=document.querySelector('#foodResults .result'); if(r) r.click()},150);"
          : name === 'exunit'
            ? "activateView('today'); openExModal(); document.querySelector('#exModal .tabs button[data-extab=\"custom\"]').click(); setExMode('unit'); const sv=(id,v)=>{const el=document.getElementById(id); el.value=v; el.dispatchEvent(new Event('input'))}; sv('eName','俯卧撑'); sv('ePer','10'); sv('eUnit','次'); sv('eKcalPer','3'); sv('eQty','100');"
            : name === 'exunitdet'
              ? "activateView('today'); state.customExercises.push({id:'shot-ex',n:'俯卧撑',per:10,kcalPer:3,unit:'次'}); openExModal(); const s=document.getElementById('exSearch'); s.value='俯卧撑'; s.dispatchEvent(new Event('input')); setTimeout(()=>{const r=document.querySelector('#exResults .result'); if(r) r.click()},150);"
              : name === 'cfmodal'
                ? "activateView('settings'); openCustomFood(null); const sv=(id,v)=>{const el=document.getElementById(id); el.value=v; el.dispatchEvent(new Event('input'))}; sv('cfName','剑盾面包'); sv('cfK','144'); sv('cfC','21.7'); sv('cfF','3.2'); sv('cfP','9');"
                : name === 'cemodal'
                  ? "activateView('settings'); openCustomEx(null); document.querySelector('#ceMode button[data-mode=\"unit\"]').click(); const sv=(id,v)=>{const el=document.getElementById(id); el.value=v; el.dispatchEvent(new Event('input'))}; sv('ceName','俯卧撑'); sv('cePer','10'); sv('ceUnit','次'); sv('ceKcalPer','3');"
                  : name === 'over'
                    ? "activateView('today'); state.meals.push({id:'shot-over',date:viewDate,meal:'snack',name:'临时测试',kcal:2500,carbs:0,fat:0,protein:0,grams:0,unit:'g',qty:0}); renderToday();"
                    : name === 'fav'
                      ? "activateView('today'); state.favorites=['米饭','香辣鸡腿堡']; renderToday();"
                      : name === 'brand'
                        ? "activateView('today'); openModal(); const s=document.getElementById('foodSearch'); s.value='鸡腿堡'; s.dispatchEvent(new Event('input'));"
                        : name === 'datepop'
                          ? "activateView('today'); document.getElementById('dateLabel').click();"
                          : name === 'cf'
                            ? "activateView('today'); openModal(); const i=$('foodSearch'); i.value='肠粉'; i.dispatchEvent(new Event('input'));"
                            : name === 'nc'
                              ? "activateView('today'); openModal(); const i=$('foodSearch'); i.value='奶茶'; i.dispatchEvent(new Event('input'));"
                              : name === 'egg'
                                ? "activateView('today'); openModal(); const i=$('foodSearch'); i.value='茶叶蛋'; i.dispatchEvent(new Event('input'));"
                                : name === 'big'
                                  ? "activateView('today'); openModal(); const i=$('foodSearch'); i.value='鸡'; i.dispatchEvent(new Event('input'));"
                                  : name === 'past'
                                    ? "activateView('weight'); $('weightDate').value='2026-10-21'; renderWeight();"
                                    : name === 'feed'
                                      ? "state.feed=[{id:'p1',ts:Date.now()-3600e3,text:'今天称了体重，比上周轻了 0.6 kg。晚上跑了 5 公里，状态不错。',kg:72.4},{id:'p2',ts:Date.now()-86400e3,text:'第一次用这个记录，先把体重和饮食都记下来。',kg:72.7}]; activateView('feed');"
                                      : name === 'manual'
                                        ? "activateView('today'); openModal(); document.querySelector('#modal .tabs button[data-tab=\"manual\"]').click();"
                                        : name === 'cfhint'
                                          ? "activateView('settings'); openCustomFood(null); const sv=(id,v)=>{const el=document.getElementById(id); el.value=v; el.dispatchEvent(new Event('input'))}; sv('cfName','楼下牛肉粉'); sv('cfK','620');"
                                          : name === 'undo'
                                            ? "activateView('today'); state.meals.push({id:'shot-u1',date:viewDate,meal:'snack',name:'临时测试',kcal:300,carbs:40,fat:10,protein:10,grams:0,unit:'g',qty:0}); renderToday(); document.querySelectorAll('#mealList .entry .del')[0].click();"
                                            : name === 'stats-year'
                                              ? "activateView('stats'); statPeriod='year'; renderStats();"
                                              : name === 'stats-bottom'
                                              ? "activateView('stats'); document.querySelector('main').scrollTop = 99999;"
                                              : name === 'settings-bottom'
                                                ? "activateView('settings'); document.querySelector('main').scrollTop = 99999;"
                                                : name === 'wprev'
                                                  ? "activateView('weight'); document.getElementById('prevDay').click();"
                                                  : `activateView(${JSON.stringify(name)})`
  )
}

module.exports = { shotFor }
