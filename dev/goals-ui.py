"""Exercise both real renderer UIs offline with a deterministic local calendar.
Use CHROME_BIN=... python3 dev/goals-ui.py [path-to-built.apk]. Storage is synthetic;
the native Java store/merge is tested separately by GoalHistoryTest.java.
"""
from pathlib import Path
import mimetypes, os, shutil, sys, zipfile
from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]
ORIGIN = 'https://lean.test/'
START = """
(() => {
  const RealDate = Date;
  const day = () => localStorage.day || '2026-12-12'
  window.Date = class extends RealDate {
    constructor(...args){ super(...(args.length ? args : [day()+'T12:00:00'])) }
    static now(){ return +new Date() }
  }
  window.lean = {
    loadData: async () => JSON.parse(localStorage.db || '{"version":3,"profile":{"tdeeOverride":2300,"deficit":500},"meals":[{"name":"旧记录","date":"2026-12-11","meal":"lunch","kcal":1000,"protein":10}]}'),
    saveData: async d => { localStorage.db=JSON.stringify(d); return true },
    dataPath: async () => 'test-journal', canAutoSaveGoals: () => true, loadFoods: async()=>[], loadExercises: async()=>[],
    readImage: async()=>null, collectImages:async()=>({ok:true}),
    backupInfo:async()=>({dir:'',valid:false})
  }
  window.tick = day => {localStorage.day=day; window.dispatchEvent(new Event('focus'))}
  window.changeField = (id, val) => {const i=document.getElementById(id);i.value=val;i.dispatchEvent(new Event('change'))}
})()
"""

def run(browser, mobile, archive=None):
    folder = ROOT / 'android/assets' if mobile else ROOT
    page = browser.new_page(viewport={'width':360,'height':800} if mobile else {'width':1200,'height':760},
                            is_mobile=mobile, has_touch=mobile, timezone_id='Asia/Shanghai', locale='zh-CN')
    page.set_default_timeout(4000)
    errors=[]
    page.on('pageerror',lambda e: errors.append(str(e)))
    def route(r):
        assert r.request.url.startswith(ORIGIN)
        name = r.request.url[len(ORIGIN):]
        if mobile and archive:
            buf = archive.read('assets/'+name)
        else:
            buf = ((ROOT if name=='renderer/goals.js' or name.startswith('assets/') else folder)/name).read_bytes()
        r.fulfill(body=buf,content_type=mimetypes.guess_type(name)[0] or 'text/plain')
    page.route('**/*',route)
    page.add_init_script(START)
    page.goto(ORIGIN+'renderer/index.html')
    page.wait_for_function('bootOk')
    ev=page.evaluate
    def check(expr):
        assert ev('() => !!('+expr+')'), (mobile,expr,errors,ev("document.querySelector('.hero').innerText"))
    def read(eaten,cap,remain):
        val=ev("""['eatenBig','capBig','remainBig'].map(id=>$(id).textContent.replaceAll(',',''))""")
        assert val == list(map(str,[eaten,cap,remain])), (mobile,val,errors)
    def manual(name,val):
        ev("""([name,val])=>{
           $('addFood').click();document.querySelector('#modal [data-tab="manual"]').click()
           $('mName').value=name; $('mKcal').value=val;$('saveManual').click()
        }""",[name,val])
    read(0,1800,1800)
    manual('手填',1700)
    read(1700,1800,100)
    assert ev("saveNow(true)")
    ev("tick('2026-12-13')")
    check("viewDate==='2026-12-13' && $('weightDate').value===viewDate")
    ev("changeField('sDeficit',300); changeField('sCredit',0);changeField('sKcalFloat',0);changeField('sCarbTarget',190)")
    read(0,2000,2000)
    ev("$('prevDay').click()")
    read(1700,1800,100)
    check("$('carbText').textContent.includes('190') && $('balanceValue').textContent==='600'")
    ev("document.querySelector('#mealList .entry .name').click(); $('mKcal').value=1750; $('saveManual').click()")
    read(1750,1800,50)
    check("$('balanceValue').textContent==='550' && $('calChart').textContent.includes('1,750 kcal / 预算 1,800 kcal') && $('calAvg').textContent.includes('1,375')")
    check("document.querySelector('[title*=\"12/12 · 摄入 1,750\"]').title.includes('剩余预算 50')")
    manual('补记',80)
    read(1830,1800,30)
    check("$('remainLabel').textContent==='超出预算' && $('calChart').querySelector('.bar-c.ok')")
    ev("document.querySelectorAll('#mealList .entry')[1].querySelector('.del').click()")
    read(1750,1800,50)
    ev("document.querySelector('#mealList .qty-toggle')?.click();document.querySelector('#mealList .plus-one').click()")
    read(3500,1800,1700)
    check("!!$('calChart').querySelector('.bar-c.over')")
    ev("document.querySelector('#mealList .qty-toggle')?.click();document.querySelector('#mealList .minus-one').click()")
    read(1750,1800,50)
    ev("$('weightInput').value=80; $('saveWeight').click();changeField('sAge',44);changeField('sHeight',191)")
    check("state.weights[0].kg===80 && state.weights[0].date==='2026-12-12'")
    read(1750,1800,50)
    ev("""$('addExercise').click();document.querySelector('#exModal [data-extab="custom"]').click();
      $('eName').value='补记运动';$('eMinutes').value=60;$('eKcalH').value=250;updateCustomExCalc()""")
    check("$('eCustomCredit').textContent==='200 kcal'")
    ev("$('saveCustomEx').click()")
    read(1750,2000,250)
    check("$('balanceValue').textContent==='800' && $('exerciseList').textContent.includes('+200 抵扣')")
    ev("document.querySelector('#exerciseList .del').click()")
    read(1750,1800,50)
    ev("$('prevDay').click()")
    read(1000,'—','—')
    check("$('remainLabel').textContent.includes('未知') && $('ringPct').textContent==='—' && $('reportBody').textContent.includes('没有历史目标') && $('calChart').querySelector('.bar-c.unknown')")
    check("Object.keys(state.goalHistory).length===2 && !state.goalHistory['2026-12-11']")
    ev("changeField('sTdee',2400); changeField('sDeficit',400)")
    read(1000,'—','—')
    assert ev('saveNow(true)')
    page.reload();page.wait_for_function('bootOk')
    read(0,2000,2000)
    ev("$('prevDay').click()")
    read(1750,1800,50)
    ev("$('nextDay').click();tick('2026-12-16');changeField('sDeficit',500)")
    read(0,1900,1900)
    check("dailyBalance('2026-12-14',0).budget===2000 && !mealsOf('2026-12-14').length")
    ev("$('prevDay').click();state.meals.push({date:viewDate,kcal:0,id:'zero',name:'水',meal:'snack',protein:0});renderStats()")
    check("recordedIntake(viewDate)===0 && recordedIntake('2026-12-14')===null && $('calAvg').textContent.includes('917')")
    ev("changeField('sDeficit',600);tick('2026-12-17');changeField('sDeficit',700)")
    check("dailyBalance('2026-12-16',0).budget===1800 && dailyBalance('2026-12-17',0).budget===1700")
    if not mobile:
        check("window.LeanSummary.build(state,{end:todayKey(),selected:['goals']}).includes('不用于判断过去日期是否达标')")
    assert ev('saveNow(true)')
    ev("""localStorage.db=JSON.stringify({recoveryRequired:true})""")
    page.reload();page.wait_for_timeout(340)
    check("!bootOk && !$('recoveryPanel').hidden && !JSON.parse(localStorage.db).goalHistory")
    assert not errors,errors
    page.close()
    print('PASS', 'Android' if mobile else 'Windows renderer', 'rollover, 1700→1750 @ 1800 unchanged, add/delete/quantity, exercise, weight, reload, unknown, zero, recovery')

if __name__=='__main__':
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.environ.get('CHROME_BIN',shutil.which('chromium')),headless=True)
        run(browser,False)
        if len(sys.argv)>1:
            with zipfile.ZipFile(sys.argv[1]) as apk: run(browser,True,apk)
        else: run(browser,True)
        browser.close()
