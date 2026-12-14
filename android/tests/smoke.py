"""APK renderer + production Android JS adapter + real JVM store. Simulates Android dialog layer."""
from pathlib import Path
import re,os,sys,subprocess,zipfile,tempfile,shutil,json,mimetypes
from playwright.sync_api import sync_playwright
root=Path(__file__).resolve().parents[1];os.chdir(root)
apk=Path(sys.argv[1]) if len(sys.argv)>1 else Path('../dist/Lean-1.5.17-Android-unsigned.apk')
z=zipfile.ZipFile(apk)
ids=re.findall(r'\sid="([^"]+)"',z.read('assets/renderer/index.html').decode())
assert len(ids)==len(set(ids)) and {'mergeSourceHint','restoreHint'}.issubset(ids)
print('PASS no duplicate DOM IDs in packaged HTML',len(ids))
renderer=z
bridge=Path('java/cn/lean/journal/MainActivity.java').read_text()
allowed=re.compile(re.search(r'path[.]matches[(]"([^"]+)"',bridge).group(1))
tmp=tempfile.TemporaryDirectory(prefix='lean-bridge-')
jar=os.environ['TEST_JSON_JAR']
subprocess.run(['java','-m','jdk.compiler/com.sun.tools.javac.Main','-classpath',jar,'-d',tmp.name,'java/cn/lean/journal/Journal.java','tests/TestBridge.java'],check=True)
backend=subprocess.Popen(['java','-cp',tmp.name+':'+jar,'cn.lean.journal.TestBridge'],stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True)
def catalog(archive):
 return {'loadFoods':json.loads(archive.read('assets/data/foods.json')),'loadExercises':json.loads(archive.read('assets/data/exercises.json'))}
for name in ('data/foods.json','data/exercises.json','NOTICE.md','LICENSE'):
 expected=(root.parent/name).read_bytes()
 if name.startswith('data/'): expected=expected.replace(b'\r\n',b'\n')
 assert z.read('assets/'+name)==expected
sources={'current':catalog(z)}
assert len(sources['current']['loadFoods'])==2526
assert all(f['src'] and f['n'] and 'photo' not in f for f in sources['current']['loadFoods'])
if os.environ.get('LEAN_PREVIOUS'):
 with zipfile.ZipFile(os.environ['LEAN_PREVIOUS']) as previous:
  sources['prior']=catalog(previous)
stub="""(()=>{ const local=CATALOG[sessionStorage.getItem('test-catalog')||'current'];
const transact=(name,args)=>{
 if(name in local)return JSON.stringify({ok:true,value:local[name]});
 let str=JSON.stringify([name,JSON.parse(args)]);
 while(str.length>1300){prompt('+'+str.slice(0,1300));str=str.slice(1300)}
 return prompt('!'+str)
};
window.LeanAndroid={call:transact,request:(id,name,args)=>{setTimeout(()=>window.leanResult(id,JSON.parse(transact(name,args))),0)}}
})();""".replace('CATALOG',json.dumps(sources,ensure_ascii=False))
origin='https://appassets.androidplatform.net/'
errors=[];calls=[];chunks=[];confirmations=[];cancel_next=[]
def answer(d):
 if d.type=='confirm':
  confirmations.append(d.message)
  if cancel_next: cancel_next.pop();d.dismiss()
  else: d.accept()
  return
 assert d.type=='prompt'
 chunks.append(d.message[1:])
 if d.message.startswith('+'):
  d.accept('');return
 op,items=json.loads(''.join(chunks));chunks.clear();calls.append(op)
 backend.stdin.write(json.dumps([op,items],ensure_ascii=False)+'\n');backend.stdin.flush()
 val=backend.stdout.readline();result=json.loads(val)
 if not result['ok']:errors.append(result['error'])
 d.accept(val)
def files(r):
 assert r.request.url.startswith(origin)
 key='assets/'+r.request.url[len(origin):]
 if key not in renderer.namelist() or not allowed.fullmatch('/'+key[7:]): errors.append('blocked: '+key);r.abort();return
 r.fulfill(body=renderer.read(key),content_type=mimetypes.guess_type(key)[0] or 'text/plain')
with sync_playwright() as pw:
 browser=pw.chromium.launch(executable_path=os.environ.get('CHROME_BIN',shutil.which('chromium')),headless=True,args=['--disable-dev-shm-usage'])
 p=browser.new_page(viewport={'width':390,'height':844},has_touch=True,is_mobile=True,locale='zh-CN',reduced_motion='reduce')
 p.set_default_timeout(5000)
 p.on('dialog',answer); p.on('pageerror',lambda e:errors.append(str(e)));p.on('console',lambda m:errors.append(m.text) if m.type=='error' else None)
 p.route('**/*',files);p.add_init_script(script=stub)
 p.goto(origin+'renderer/index.html')
 def ok(expr):
  for _ in range(60):
   if p.evaluate("() => !!("+expr+")"): return
   p.wait_for_timeout(50)
  raise AssertionError([expr,p.locator('#toast').text_content(),errors,calls])
 def tap(s): p.locator(s).first.tap()
 def fill(s,v): p.locator(s).fill(v)
 def ime(selector,key='Enter'):
  # Current isComposing route plus legacy Android keyCode=229. Neither should trigger app actions.
  assert p.locator(selector).evaluate("""(el,key)=>{
   for(const stale of [false,true]){
    const e=new KeyboardEvent('keydown',{key,bubbles:true,cancelable:true,isComposing:!stale,keyCode:stale?229:13})
    if (!(e.isComposing || e.keyCode===229) || !el.dispatchEvent(e))return false
   }
   return true
  }""",key)
 ok('window.lean && bootOk && foods.length===2526 && exerciseLib.length===34')
 ok('document.querySelector("#dateLabel").textContent.indexOf("年")===-1')
 # Optional upgrade simulation: render a prior version and reopen its saved records with the new APK.
 if os.environ.get('LEAN_PREVIOUS'):
  renderer=zipfile.ZipFile(os.environ['LEAN_PREVIOUS'])
  p.evaluate("sessionStorage.setItem('test-catalog','prior')")
  p.reload();ok('bootOk')
  assert p.evaluate('foods.length')==len(sources['prior']['loadFoods'])
  assert p.evaluate('state.customFoods.length===0')
  tap('[data-view=settings]')
  if p.evaluate('!!window.leanPicker'):
   tap('.activity-picker-trigger');tap('.lean-picker-option[data-value="1.55"]')
  else: p.locator('#sActivity').select_option('1.55')
  fill('#sAge','31');p.locator('#sAge').blur();ok('state.profile.age===31')
  tap('[data-view=weight]');fill('#weightInput','61.3');tap('#saveWeight')
  ok('state.profile.activity===1.55 && state.weights[0].kg===61.3')
  p.evaluate('''() => {
   state.customFoods.push({id:"fixture-local-only",n:"合成私有条目",g:100,k:23,p:1,f:0,c:4,u:"份"})
   return saveNow(true)
  }''')
  p.evaluate("sessionStorage.removeItem('test-catalog')")
  renderer=z
  p.reload();ok('bootOk && window.leanPicker && state.profile.activity===1.55 && state.weights[0].kg===61.3')
  ok('state.profile.age===31 && !state.profile.birthday')
  assert p.evaluate('foods.length===2526 && !foods.some(f=>f.n==="合成私有条目")')
  assert p.evaluate('state.customFoods.length===1 && state.customFoods[0].id==="fixture-local-only"')
  print('PASS old to new bundled food count',len(sources['prior']['loadFoods']),2526,'local custom food, profile and weight preserved')
 tap('[data-view=settings]')
 ok('document.querySelector("#sActivity").hidden && document.querySelector("#sSex").hidden')
 # Synthetic calendar and backup fixtures; never infer a birth date from a stored age.
 legacy_age=p.evaluate('state.profile.age')
 assert not p.evaluate('state.profile.birthday || document.querySelector("#sAge").disabled')
 def birthpick(n): tap('#birthOptions [data-value="'+str(n)+'"]')
 def birthyear(n):
  for _ in range(6):
   if p.locator('#birthOptions [data-value="'+str(n)+'"]').count():
    birthpick(n);return
   tap('#birthEarlier')
  raise AssertionError(n)
 tap('#sBirthday');ok('document.querySelector("#birthdayPicker").open && document.querySelector("#birthApply").disabled')
 assert not p.evaluate("document.activeElement.matches('input,textarea')")
 birthyear(2004);birthpick(2);birthpick(29)
 assert p.evaluate('window.leanBack()')
 assert not p.evaluate('state.profile.birthday') and p.evaluate('state.profile.age')==legacy_age
 tap('#sBirthday');birthyear(2003);birthpick(2)
 assert p.locator('#birthOptions [data-value="29"]').count()==0
 tap('[data-birth-part="0"]');birthyear(2004);birthpick(2);birthpick(29)
 assert not p.locator('#birthApply').is_disabled()
 tap('#birthApply')
 ok('state.profile.birthday==="2004-02-29" && document.querySelector("#sAge").disabled && +document.querySelector("#sAge").value===state.profile.age')
 datechecks=p.evaluate("""()=>{
   const old=todayKey
   try {
     let results=[];
     for(const d of ['2024-02-28','2024-02-29','2025-02-28','2025-03-01']) {
       todayKey=()=>d;results.push(window.leanBirthday.age(state.profile))
     }
     results.push(window.leanBirthday.age({birthday:'2025-04-01',age:45}))
     results.push(window.leanBirthday.age({birthday:'2019-02-29',age:51}))
     return results
   } finally {todayKey=old}
 }""")
 assert datechecks==[19,20,20,21,45,51],datechecks
 p.evaluate('saveNow(true)');p.reload()
 ok('bootOk && state.profile.birthday==="2004-02-29" && document.querySelector("#sAge").disabled')
 tap('[data-view=settings]');tap('#sBirthday');tap('#birthClear')
 ok('!state.profile.birthday && !document.querySelector("#sAge").disabled')
 tap('#sBirthday');birthyear(2004);birthpick(2);birthpick(29);tap('#birthApply')
 ok('state.profile.birthday==="2004-02-29"')
 print('PASS birthday: dismiss, leap day, invalid dates, numeric age, rollover, clear, restart')
 original=p.evaluate("state.profile.activity")
 if os.environ.get('LEAN_CAPTURE'):
  for color in ['light', 'dark']:
   p.emulate_media(color_scheme=color)
   for w,h in [(320,640),(390,844),(412,890),(844,390)]:
    p.set_viewport_size({'width':w,'height':h})
    tap('.activity-picker-trigger')
    ok('document.querySelector("#profilePicker").open')
    ok('Math.abs(document.querySelector(".lean-picker-body").getBoundingClientRect().bottom-window.innerHeight)<=1')
    ok('document.querySelector("#pickerOptions").scrollWidth<=document.querySelector("#pickerOptions").clientWidth')
    p.screenshot(path=f'../dist/{color}-activity-{w}.png')
    assert p.evaluate("window.leanBack()")
  p.set_viewport_size({'width':390,'height':844})
  p.emulate_media(color_scheme='light')
 p.evaluate("""() => {window.events=[]; document.querySelector('#sActivity').addEventListener('change',e=>events.push(e.target.value))}""")
 for by in ['back','escape','tap','close']:
  tap('.activity-picker-trigger')
  ok('document.querySelector("#profilePicker").open && document.activeElement.dataset.value === String(state.profile.activity)')
  assert p.locator('#pickerOptions .lean-picker-name').all_text_contents()==['久坐','轻度','中等','高强度']
  assert p.locator('#pickerOptions .lean-picker-detail').all_text_contents()==['几乎不运动','每周 1–3 次','每周 3–5 次','每周 6–7 次']
  assert p.locator('.lean-picker-check').count()==1
  if by=='back': assert p.evaluate('window.leanBack()')
  if by=='escape': p.keyboard.press('Escape')
  if by=='tap': p.touchscreen.tap(50,40)
  if by=='close': tap('#pickerClose')
  ok('!document.querySelector("#profilePicker").open && document.activeElement.id==="sActivityTrigger"')
  assert p.evaluate("state.profile.activity")==original and p.evaluate('events.length')==0
 tap('.activity-picker-trigger')
 p.keyboard.press('End');p.keyboard.press('Enter')
 ok('state.profile.activity===1.725 && events.length===1 && document.querySelector(".activity-picker-trigger").textContent==="高强度"')
 for n,k in enumerate(['1.2','1.375','1.55','1.725']):
  tap('.activity-picker-trigger');tap('.lean-picker-option[data-value="'+k+'"]')
  ok(f'state.profile.activity==={k} && events.length==={n+2}')
 for w in [320,360,390,412]:
  p.set_viewport_size({'width':w,'height':800})
  ok('document.querySelector(".activity-picker-trigger").scrollWidth<=document.querySelector(".activity-picker-trigger").clientWidth')
 p.set_viewport_size({'width':390,'height':844})
 tap('.activity-picker-trigger');tap('.lean-picker-option[data-value="1.725"]')
 ok('events.length===5')
 tap('.sex-picker-trigger');tap('.lean-picker-option[data-value="female"]')
 ok('state.profile.sex==="female"')
 tap('[data-view=today]');p.evaluate('() => saveNow(true)');p.reload()
 ok('bootOk && state.profile.sex==="female" && state.profile.activity===1.725')
 print('PASS profile picker / values / frequency / focus / keyboard / change exactly once / dismiss / back / restart')
 # Exercise the actual touch route before and after both kinds of IME resize.
 def noauto():
  p.wait_for_timeout(135)
  assert not p.evaluate("document.activeElement.matches('input,textarea')"), p.evaluate("document.activeElement.id")
 def frame(): p.evaluate("()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(()=>r(true))))")
 def check_visible(field,action):
  frame()
  result=p.evaluate("""([field,action])=>{
   const vv=window.visualViewport
   const bounds=(key)=>{
    const el=document.querySelector(key), box=el.getBoundingClientRect()
    const hit=document.elementFromPoint(box.left+box.width/2,box.top+box.height/2)
    const zone=el.closest('.sheet-fields, .sheet-search')
    const top=Math.max(vv?.offsetTop||0,zone?.getBoundingClientRect().top||0)
    const bottom=Math.min((vv?.offsetTop||0)+(vv?.height||innerHeight),zone?.getBoundingClientRect().bottom||innerHeight)
    return [box.top>=top-1 && box.bottom<=bottom+1 && box.height>=42 && el.contains(hit),box.top,box.bottom,top,bottom,hit?.id]
   }
   return [bounds(field),bounds(action),window.scrollY,document.activeElement.id]
  }""",[field,action])
  assert result[0][0] and result[1][0] and result[2]==0 and '#'+result[3]==field, (p.viewport_size,field,action,result)
 def snap(tag):
  if os.environ.get('LEAN_CAPTURE'): p.screenshot(path=f'../dist/{tag}.png')
 p.set_viewport_size({'width':360,'height':736})
 tap('#addFood');noauto()
 tap('[data-tab="manual"]');noauto();snap('manual-fresh-1515')
 assert p.locator('#saveManual').evaluate("b=>b.getBoundingClientRect().bottom <= innerHeight && b.getBoundingClientRect().height >= 42")
 tap('#mName');ok("document.activeElement.id==='mName'");fill('#mName','测试苹果')
 for w,h in [(360,450),(320,360),(360,320),(390,300),(412,370),(412,280),(844,224)]:
  p.set_viewport_size({'width':w,'height':h})
  for field in ['#mName','#mKcal','#mProtein']:
   tap(field)
   check_visible(field,'#saveManual')
   if field=='#mName' and (w,h)==(360,450): snap('manual-keyboard-1515')
   if field=='#mProtein' and (w,h)==(320,360): snap('manual-short-1515')
  assert p.evaluate('state.meals.length')==0
 print('PASS 7 small/landscape layout viewports: name, calories, protein, full footer, no page scroll')
 p.set_viewport_size({'width':360,'height':285});frame()
 p.locator('#paneManual .sheet-fields').evaluate("el=>el.scrollTop=el.scrollHeight")
 assert p.locator('#paneManual .sheet-fields').evaluate("el=>el.scrollTop>0")
 tap('[data-tab="search"]');tap('[data-tab="manual"]');noauto()
 assert p.locator('#paneManual .sheet-fields').evaluate("el=>el.scrollTop===0")
 assert p.locator('#mName').input_value()=='测试苹果'
 tap('#mName');ime('#mName','Escape')
 ok("document.querySelector('#modal').classList.contains('on') && document.activeElement.id==='mName'")
 print('PASS short panel reset preserves draft, IME Escape does not close it')
 # Simulate a modern WebView reducing only the visual viewport and panning its offset.
 p.set_viewport_size({'width':360,'height':736})
 tap('#mName');frame()
 p.evaluate("""()=>{
  const v=window.visualViewport
  Object.defineProperty(v,'height',{configurable:true,value:316})
  Object.defineProperty(v,'offsetTop',{configurable:true,value:56})
  v.dispatchEvent(new Event('resize'));v.dispatchEvent(new Event('scroll'))
 }""")
 check_visible('#mName','#saveManual')
 tap('#mFat');check_visible('#mFat','#saveManual')
 assert p.evaluate('state.meals.length')==0
 p.evaluate("""()=>{
  const v=window.visualViewport;delete v.height;delete v.offsetTop;v.dispatchEvent(new Event('resize'))
 }""");frame()
 p.keyboard.press('Enter')
 ok('state.meals.length===0 && document.querySelector("#modal").classList.contains("on")')
 tap('#closeModal');tap('#addFood');noauto();tap('[data-tab="manual"]');noauto()
 assert p.locator('#mName').input_value()=='测试苹果'
 tap('[data-tab="search"]');noauto()
 tap('#foodSearch');fill('#foodSearch','米饭');ime('#foodSearch')
 assert p.locator('#paneSearch').is_visible() and not p.locator('#paneDetail').is_visible()
 p.keyboard.press('Enter');noauto();assert p.locator('#paneDetail').is_visible()
 tap('#dGrams');p.set_viewport_size({'width':360,'height':322});check_visible('#dGrams','#confirmAdd')
 tap('#backToSearch');noauto();tap('[data-tab="manual"]');noauto()
 fill('#mName','测试苹果');tap('#mKcal');fill('#mKcal','143');check_visible('#mKcal','#saveManual')
 tap('#mMeal [data-meal=breakfast]');tap('#saveManual');ok('state.meals.length===1')
 p.set_viewport_size({'width':390,'height':844})
 for width in (320,375,430):
  p.set_viewport_size({'width':width,'height':844})
  assert p.locator('#mealList .qty-toggle').count()==1
  assert p.locator('#mealList .qty-options').is_hidden()
  tap('#mealList .qty-toggle')
  assert p.locator('#mealList .qty-options').is_visible()
  assert p.evaluate('document.documentElement.scrollWidth<=innerWidth')
  p.keyboard.press('Escape')
  assert p.locator('#mealList .qty-options').is_hidden()
 p.set_viewport_size({'width':390,'height':844})
 tap('#mealList .qty-toggle');tap('#mealList .plus-one')
 ok('state.meals[0].servings===2 && state.meals[0].kcal===286')
 assert p.locator('#mealList .qty-options').is_hidden()
 tap('#mealList .qty-toggle');tap('#mealList .minus-one')
 ok('state.meals[0].servings===1 && state.meals[0].kcal===143')
 assert p.locator('#mealList .qty-options').is_hidden()
 print('PASS compact quantity menu at 320/375/430 px, Escape, add/minus, and automatic collapse')
 tap('#mealList .name');noauto();assert p.locator('#saveManual').text_content()=='保存修改'
 tap('#closeModal')
 print('PASS fresh search, manual, restored draft, returning from details, edit: no autofocus; explicit taps + VisualViewport and in-place submit')
 tap('#addExercise');noauto();tap('[data-extab="custom"]');noauto();tap('#eName')
 p.set_viewport_size({'width':375,'height':320});check_visible('#eName','#saveCustomEx')
 tap('[data-extab="lib"]');noauto();fill('#exSearch','篮球');ime('#exSearch')
 assert p.locator('#paneExLib').is_visible() and not p.locator('#paneExDetail').is_visible()
 tap('#exResults .result');noauto()
 tap('#eDur');check_visible('#eDur','#confirmEx')
 tap('#backToEx');noauto()
 fill('#exSearch','篮球');tap('#exResults .result');fill('#eDur','30');tap('#confirmEx')
 p.set_viewport_size({'width':390,'height':844})
 ok('state.exercises[0].name==="篮球" && state.meals[0].kcal===143 && document.querySelector("#toast").textContent.includes("篮球")')
 tap('[data-view=weight]');fill('#weightInput','67.45');ime('#weightInput')
 ok('!state.weights.some(w=>w.kg===67.45)');p.keyboard.press('Enter');ok('state.weights.some(w=>w.kg===67.45)')
 print('PASS IME Enter never opens details or saves weight; ordinary Enter still works')
 tap('[data-view=feed]');tap('#newPost');fill('#postText','合成测试记录')
 p.locator('#postFile').set_input_files({'name':'avocado.png','mimeType':'image/png','buffer':z.read('assets/assets/lean-avocado.png')})
 ok('postImg!==null');tap('#postSend');ok('state.feed.length===1 && !!state.feed[0].img')
 tap('[data-view=stats]');tap('[data-period=month]');ok('statsPeriod==="month"')
 tap('[data-view=settings]');tap('[data-group="3"]')
 # No document chooser in this harness: assert the real packaged native routing and MIME mapping.
 dex=z.read('classes.dex')
 assert b'application/json' in dex and b'text/csv' in dex
 assert 'case "exportCsv": openPicker(id,CSV,a.getString(0))' in bridge
 assert 'case "backupNow":' in bridge and 'openPicker(id,COPY,null)' in bridge
 assert 'journal.exportBundle(out)' in bridge and 'Intent.ACTION_CREATE_DOCUMENT' in bridge
 assert '.setType(kind==CSV?"text/csv":"application/json")' in bridge
 assert 'LocalDate.now()+".csv":backupName()' in bridge and '+".json"' in bridge
 assert p.locator('.backup-panel .primary').count()==1
 assert p.locator('.backup-panel button').first.get_attribute("id")=='backupNow'
 assert p.locator('#backupNow').inner_text()=='导出带图 JSON'
 assert p.locator('#restoreBackup').inner_text()=='合并备份'
 assert p.locator('#exportCsv').inner_text()=='导出表格（CSV）'
 assert '不含照片' in p.locator('#csvHint').inner_text()
 assert '换手机' in p.locator('#backupHint').inner_text()
 baseline=len(calls)
 for tone in ('light','dark'):
  p.emulate_media(color_scheme=tone)
  if os.environ.get('LEAN_CAPTURE'): p.wait_for_timeout(2300)
  for w,h in ((320,640),(360,720),(390,844),(412,890)):
   p.set_viewport_size({'width':w,'height':h})
   p.evaluate("document.querySelector('main').scrollTo(0,0)")
   p.wait_for_timeout(95)
   result=p.evaluate("""() => {
    const elems=['backupNow','restoreBackup','exportCsv','chooseBackupDir'].map(id=>document.getElementById(id));
    const rects=elems.map(b=>b.getBoundingClientRect()),[main,restore,csv,folder]=rects;
    const clipped=[...document.querySelectorAll('.backup-panel button,.backup-panel .sub,.backup-panel .field')].filter(b=>b.scrollWidth>b.clientWidth+1);
    const nav=document.querySelector('.nav').getBoundingClientRect().top;
    return {inOrder:main.bottom<restore.top && restore.bottom<csv.top && csv.bottom<folder.top,
            targets:rects.every(b=> b.height>=44 && b.x>=0 && b.right<=innerWidth+1),
            visible:main.y>=0 && main.bottom<nav, wider:main.width>csv.width,
            colors:getComputedStyle(elems[0]).backgroundColor!==getComputedStyle(elems[2]).backgroundColor,
            unclipped:!clipped.length, data:JSON.stringify([rects,clipped.map(b=>b.outerHTML),nav])};
   }""")
   assert all(result.values()),[w,tone,result]
   if w in (320,390):snap(f'backup-{tone}-{w}-1515')
  # Android file selection itself is stubbed. The Java backend checks the emitted bytes.
  p.set_viewport_size({'width':320,'height':640})
  p.evaluate("document.querySelector('#toast').textContent=''")
  start=len(calls)
  tap('#backupNow')
  ok('document.querySelector("#toast").textContent.includes("备份已保存")')
  assert [op for op in calls[start:] if op in ['exportCsv','backupNow','chooseBackupDir','pickBackup']]==['backupNow']
  assert not p.locator('#restoreModal').is_visible()
  start=len(calls)
  tap('#exportCsv');ok('document.querySelector("#toast").textContent.includes("已导出")')
  assert [op for op in calls[start:] if op in ['exportCsv','backupNow','chooseBackupDir','pickBackup']]==['exportCsv']
 assert calls[baseline:].count('backupNow')==calls[baseline:].count('exportCsv')==2
 p.emulate_media(color_scheme='light');p.set_viewport_size({'width':390,'height':844})
 print('PASS JSON first (embedded photo), restore, secondary Excel CSV; direct routes, static MIME match, 4 widths x 2 themes')
 p.reload();ok('bootOk && state.weights[0].kg===67.45 && state.meals.length===1 && state.feed.length===1 && state.exercises.length===1')
 tap('[data-view=feed]');ok('document.querySelector(".feed-img")?.naturalWidth>0')
 # Put a different meal on this same phone, after the morning backup.
 tap('[data-view=today]');tap('#mealList .del');ok('state.meals.length===0')
 tap('#addFood');tap('[data-tab=manual]');fill('#mName','下午的牛奶');fill('#mKcal','108')
 tap('#mMeal [data-meal=snack]');tap('#saveManual');ok('state.meals.length===1 && state.meals[0].name==="下午的牛奶"')
 tap('[data-view=weight]');fill('#weightInput','68.25');tap('#saveWeight');ok('state.weights[0].kg===68.25')
 tap('[data-view=settings]');tap('#sBirthday');tap('#birthClear');p.evaluate('saveNow(true)')
 ok('!state.profile.birthday')
 def open_import():
  tap('[data-view=settings]');tap('[data-group="3"]');tap('#restoreBackup')
  ok('document.querySelector("#restoreHeading").textContent.includes("合并")')
  assert p.locator('#restoreModal #restoreHint').is_visible()
  assert '以手机为准' in p.locator('#restoreModal #restoreHint').inner_text()
  assert '从 JSON 或本地快照补入记录' in p.locator('#mergeSourceHint').text_content()
  assert p.locator('#restoreBackup').get_attribute('aria-describedby')=='mergeSourceHint'
  assert p.locator('#restoreHint').evaluate('b=>{const r=b.getBoundingClientRect();return r.left>=0 && r.top>=0 && r.bottom<=innerHeight && r.right<=innerWidth && b.scrollWidth<=b.clientWidth+1}')
  snap('restore-verified-1515')
 def accept_import():
  with p.expect_navigation(wait_until='load'): tap('#pickRestore')
  ok('bootOk && document.querySelector("#toast").textContent.includes("已合并")')
 p.set_viewport_size({'width':320,'height':640})
 open_import()
 # Tap an empty local snapshot; the dialog should stay open and explain why.
 before=p.evaluate('JSON.stringify(state)')
 total=len(confirmations)
 tap('#restoreList .restore-row')
 ok('!document.querySelector("#restoreError").hidden && document.querySelector("#restoreError").textContent.includes("记录")')
 assert p.locator('#restoreError').is_visible()
 assert p.evaluate('JSON.stringify(state)')==before and len(confirmations)==total
 assert 'restoreBackup' not in calls
 snap('merge-empty-1515')
 cancel_next.append(True);tap('#pickRestore')
 for _ in range(50):
  if len(confirmations)>total:break
  p.wait_for_timeout(50)
 assert len(confirmations)>total and '合并' in confirmations[-1] and '以手机为准' in confirmations[-1]
 assert 'restoreBackup' not in calls and p.evaluate('JSON.stringify(state)')==before
 print('PASS empty snapshot rejected before confirmation, cancel keeps data untouched')
 accept_import()
 def merged():
  ok('state.meals.length===2 && state.meals.some(m=>m.name==="测试苹果" && m.meal==="breakfast") && state.meals.some(m=>m.name==="下午的牛奶" && m.meal==="snack")')
  ok('state.meals[0].date===state.meals[1].date && state.weights.length===1 && state.weights[0].kg===68.25')
  ok('!state.profile.birthday && !document.querySelector("#sAge").disabled && state.exercises.length===1 && state.feed.length===1')
 merged()
 snap('merge-success-1515')
 open_import();accept_import();merged()
 p.reload();ok('bootOk');merged()
 tap('[data-view=feed]');ok('document.querySelector(".feed-img")?.naturalWidth>0')
 print('PASS morning backup + afternoon phone meal, same-day local weight, cleared birthday, attached photo, repeated imports and restart')
 # Independent JVM temp directory simulates a clean installation; use the same backup.
 backend.stdin.write('["testNewDevice",[]]\n');backend.stdin.flush()
 assert json.loads(backend.stdout.readline())['ok']
 p.reload();ok('bootOk && state.meals.length===0 && !state.profile.birthday')
 open_import();accept_import()
 ok('state.profile.birthday==="2004-02-29" && document.querySelector("#sAge").disabled && state.weights[0].kg===67.45 && state.meals.length===1 && state.meals[0].name==="测试苹果"')
 tap('[data-view=feed]');ok('document.querySelector(".feed-img")?.naturalWidth>0')
 tap('[data-view=today]')
 print('PASS new phone imports profile, birthday, original food / exercise / weight / photo')
 # Even default-looking local settings must retain an explicitly cleared birthday.
 backend.stdin.write('["testNewDevice",[]]\n');backend.stdin.flush()
 assert json.loads(backend.stdout.readline())['ok']
 p.reload();ok('bootOk && state.meals.length===0 && !state.profile.birthday')
 tap('[data-view=settings]');tap('#sBirthday');birthyear(p.evaluate('new Date().getFullYear()-25'));birthpick(1);birthpick(1);tap('#birthApply')
 ok('state.profile.birthday && state.profile.age===25')
 tap('#sBirthday');tap('#birthClear');p.evaluate('saveNow(true)');p.reload()
 ok('bootOk && state.profile.birthday===null && state.profile.age===25')
 open_import();accept_import()
 ok('state.meals.length===1 && state.profile.birthday===null && state.profile.age===25 && !document.querySelector("#sAge").disabled')
 print('PASS explicit local birthday clear survives reboot and import even when age is the default 25')
 tap('#addFood');assert p.evaluate('window.leanBack()');ok('!document.querySelector("#modal").classList.contains("on")')
 print('bridge calls',sorted(set(calls)),len(calls),'errors',errors)
 assert not errors,errors
 assert 'restoreBackup' in calls and 'readImage' in calls and 'exportCsv' in calls
 print('PASS packaged assets / 5 tabs / food / basketball / body mass / photo / backup / CSV / restart / restore / back')
 browser.close()
backend.terminate();backend.wait();tmp.cleanup()
