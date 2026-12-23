#!/usr/bin/env python3
"""True DeepSeek visual model task, isolated official APK, no API key or fabricated success.
Uses same non-suppressing real Android evidence helper. Operator setup is separate
from actual model-driven task; never issue calculator/clock arithmetic/timer gestures.
"""
import importlib.util, pathlib, time, re, json, shlex, urllib.parse, os, sys
spec=importlib.util.spec_from_file_location("oh",pathlib.Path(__file__).with_name("record-openhand-emulator.py"))
oh=importlib.util.module_from_spec(spec);spec.loader.exec_module(oh)
PKG=oh.PKG; OUT=oh.OUT
MODEL="deepseek-flash"; URL="http://127.0.0.1:11434/v1"

def set_field(rid,value):
    node=oh.locate(rid)
    old=node.get("text","")
    oh.tap_node(node)
    oh.shell("input","keyevent","123")  # MOVE_END, then delete prior real field text.
    if old:
        oh.shell("input","keyevent",*["67"]*len(old))
    # Android's input command can drop characters when a long key-event batch is
    # sent on a busy emulator. Insert small chunks; verify final actual field.
    for at in range(0,len(value),24):
        oh.shell("input","text",shlex.quote(value[at:at+24].replace(" ","%s")))
        time.sleep(0.25)
    oh.shell("input","keyevent","4")
    n=oh.locate(rid,direction="up",attempts=5)
    if n.get("text","")!=value:
        raise RuntimeError("Actual field did not match requested value: "+rid)

def checked(rid,want):
    node=oh.locate(rid)
    if (node.get("checked")=="true")!=want: oh.tap_node(node)
    node=oh.find(oh.dump("config-"+rid),rid)
    if node is None or (node.get("checked")=="true")!=want:
        raise RuntimeError("Config checkbox not verified: "+rid)

def choose_always():
    oh.tap_node(oh.locate("sp_vision_mode"))
    root=oh.dump("vision-mode-popup")
    matching=[n for n in root.iter("node") if n.get("package")==PKG and n.get("text")=="始终附带截图"]
    if len(matching)!=1: raise RuntimeError("ALWAYS visual option not unambiguously visible")
    oh.tap_node(matching[0])
    root=oh.dump("vision-mode-selected")
    if not any(n.get("package")==PKG and n.get("text")=="始终附带截图" for n in root.iter("node")):
        raise RuntimeError("ALWAYS visual mode not verified")


# Test a real Android Chrome session on publicly available pages only. No third-party
# registrations, logins, forms, chats, checkout, purchases, or applications.
CHROME='com.android.chrome'
SITES=[('01-taobao','https://m.taobao.com/','Find Taobao wireless mouse under CNY 200. Compare and open detail. Avoid floating toolbar. No login, chat, cart or payment.','taobao'),
       ('02-jd','https://m.jd.com/','Find JD wireless mouse under CNY 200. Compare and open detail. Avoid floating toolbar. No login, chat, cart or payment.','shop'),
       ('03-jobs','https://talent.baidu.com/jobs/','On Baidu Careers find Beijing AI internship. Read role requirements. Avoid floating toolbar. No login or apply.','jobs')]
assert all(len(g)<=200 for _,_,g,_ in SITES)

def node_text(n):return ' '.join(x for x in [n.get('text',''),n.get('content-desc','')] if x).strip()

def web_state(root):
    ns=[n for n in root.iter('node') if n.get('package')==CHROME]
    text=' | '.join(node_text(n) for n in ns if node_text(n))
    url=next((n.get('text','') for n in ns if n.get('resource-id','').endswith('/url_bar')),'')
    if not url:
        url=next((n.get('text','') for n in ns if 'jd.com' in n.get('text','') or 'talent.baidu.com' in n.get('text','') or 'taobao.com' in n.get('text','')),'')
    return ns,text,url

def is_blocked(text,url):
    return bool(re.search(r'captcha|verify you are human|access denied|ERR_CONNECTION|ERR_NAME_NOT_RESOLVED|人机验证|滑动滑块|拖动滑块|访问受限|安全验证|请完成验证|请输入验证码',text,re.I) or re.search(r'passport\.|login\.',url,re.I))

def launch_site(url,stage):
    out=oh.shell('am','start','-W','-a','android.intent.action.VIEW','-d',shlex.quote(url),'-p',CHROME)
    if 'Error:' in out:raise RuntimeError('Chrome start failed')
    allowed={'Use without an account','Continue without an account','No thanks','Not now','Skip','Not now, thanks','No, thanks','No Thanks'}
    for attempt in range(22):
        time.sleep(2)
        r=oh.dump(stage+'-browser-'+str(attempt));ns,text,address=web_state(r)
        if is_blocked(text,address):oh.screen(stage+'-blocked');return False,'Site challenge/sign-in/network barrier'
        # Explicit user approval is required for these stock Chrome terms, never auto-assume.
        if 'welcome to chrome' in text.lower() and 'Accept & continue' in text:
            if os.environ.get('APPROVED_CHROME_TOS') != 'yes':
                oh.screen(stage+'-onboarding-blocker');return False,'Chrome terms require approval'
            report=[n for n in ns if n.get('resource-id')==CHROME+':id/send_report_checkbox' and n.get('checkable')=='true' and n.get('enabled')=='true']
            accept=[n for n in ns if n.get('resource-id')==CHROME+':id/terms_accept' and node_text(n)=='Accept & continue' and n.get('enabled')=='true' and n.get('clickable')=='true']
            if len(report)!=1 or len(accept)!=1:
                oh.screen(stage+'-onboarding-blocker');return False,'Cannot verify privacy opt-out or stock terms button'
            if report[0].get('checked')=='true':
                oh.tap_node(report[0]);continue
            if report[0].get('checked')!='false':
                return False,'Cannot confirm telemetry opt-out'
            print('Operator confirmed telemetry disabled; accepting expressly approved Chrome terms.',flush=True)
            oh.tap_node(accept[0]);continue
        # Only inert stock Chrome initial onboarding dismissal in an isolated no-account profile.
        if any(t in text.lower() for t in ('welcome to chrome','sign in to chrome','make chrome your own','enhanced ad privacy','choose your search engine','turn on sync','sync your chrome experience','turn on sync?')):
            matches=[n for n in ns if node_text(n) in allowed and n.get('enabled')=='true' and n.get('clickable')=='true']
            if len(matches)==1:
                print('Operator declined optional Chrome account/onboarding:',node_text(matches[0]),flush=True);oh.tap_node(matches[0]);continue
            oh.screen(stage+'-onboarding-blocker');return False,'Chrome onboarding requires user action; no login or bypass'
        expected='jd.com' if 'jd.com' in url else ('taobao.com' if 'taobao.com' in url else 'talent.baidu.com')
        # Positive content check: do not spend model tokens on blank/network error pages.
        if expected in address and len(text)>100 and any(t in text for t in ('京东','JD','招聘','百度','Baidu','淘宝','Taobao','搜索','Search','实习')):
            oh.screen(stage+'-browser-ready');print('Verified actual website preflight URL:',address,flush=True);return True,address
    oh.screen(stage+'-not-ready');return False,'No confirmed readable public website content'

def verify_page(root,kind):
    ns,text,url=web_state(root)
    if not ns or is_blocked(text,url):return None
    if kind in ('shop','taobao'):
        # A genuine product detail, mouse title, and visible current numeric price.
        if kind=='taobao':
            if not re.search(r'(?:item\.taobao\.com/item|h5\.m\.taobao\.com/awp/core/detail|detail\.tmall\.com/item)',url,re.I):return None
        elif not re.search(r'(?:item\.m\.jd\.com|item\.jd\.com|wqs\.jd\.com/.*(?:item|product))',url,re.I):return None
        if not re.search(r'鼠标|mouse',text,re.I) or not re.search(r'无线|wireless|蓝牙|Bluetooth',text,re.I):return None
        prices=[]
        for n in ns:
            t=node_text(n)
            for m in re.findall(r'(?:[¥￥]|人民币|京东价\s*|到手价\s*)\s*(\d{1,5}(?:\.\d{1,2})?)',t): prices.append(float(m))
        if not any(0<v<200 for v in prices):return None
        return {'url':url,'visible_prices':prices[:12],'evidence':'Actual mouse detail with an observed price below 200 CNY','text_excerpt':text[:350]}
    if not ('talent.baidu.com' in url and re.search(r'/detail/|/position/|jobDetail',url,re.I)):return None
    if not ('北京' in text or 'Beijing' in text):return None
    if not ('实习' in text or 'INTERN' in url or 'intern' in text.lower()):return None
    if not re.search(r'AI|人工智能|算法|模型|机器学习|研发',text,re.I):return None
    if not re.search(r'岗位职责|职位描述|职位要求|工作职责|任职要求|工作内容|职责|要求',text):return None
    return {'url':url,'evidence':'Actual Beijing AI-related internship detail and requirements','text_excerpt':text[:700]}

def config():
    oh.app();oh.enable_accessibility_real_ui();oh.shell('appops','set',PKG,'SYSTEM_ALERT_WINDOW','allow');oh.app();time.sleep(2)
    if not oh.system_accessibility_bound(oh.permission_diagnostics('deepseek-bind')):raise RuntimeError('Service not bound')
    set_field('et_base_url',URL);set_field('et_model',MODEL)
    key=oh.locate('et_api_key');assert not key.get('text','') or key.get('text','').startswith('API Key')
    choose_always();checked('cb_strict_safety',True);checked('cb_offline_demo',False)
    save=oh.locate('btn_save_cfg')
    if save.get('enabled')!='true':raise RuntimeError('Save configuration disabled')
    oh.tap_node(save)
    time.sleep(1)
    verify_saved_config()

def verify_saved_config():
    # On browser-to-app transitions Android relaunches MainActivity. Validate the
    # persisted values, including settings, instead of assuming previous form text.
    oh.app()
    base=oh.locate('et_base_url',direction='up')
    model=oh.locate('et_model',direction='down')
    if base.get('text')!=URL or model.get('text')!=MODEL:
        raise RuntimeError('Persisted model configuration mismatch; no task started')
    mode=oh.locate('sp_vision_mode')
    root=oh.dump('saved-config-verified')
    if not any(n.get('package')==PKG and n.get('text')=='始终附带截图' for n in root.iter('node')):
        raise RuntimeError('Persisted visual mode mismatch')
    strict=oh.locate('cb_strict_safety')
    offline=oh.locate('cb_offline_demo')
    if strict.get('checked')!='true' or offline.get('checked')!='false':
        raise RuntimeError('Persisted safety/demonstration settings mismatch')
    print('Actual persisted configuration verified: loopback relay, DeepSeek model, visual mode, strict safety, no offline demo',flush=True)

def trace_entries():
    p=OUT/'deepseek-actual-requests.jsonl'
    return [json.loads(line) for line in p.read_text().splitlines()] if p.exists() else []

def reposition_hud(root,stage):
    # Real user-facing drag, never hide or disable emergency stop. The overlay
    # covered JD's search bar in the previous actual run. Move to lower middle
    # before resuming, verify the buttons remain visible and clickable.
    hud=oh.find(root,'hud_status_text')
    stop=oh.find(root,'hud_btn_stop')
    resume=oh.find(root,'hud_btn_resume')
    if hud is None or stop is None or resume is None:raise RuntimeError('HUD controls unavailable')
    x,y=oh.coords(hud)
    if y<700:
        oh.shell('input','swipe',str(x),str(y),str(x),'850','600')
        time.sleep(.5)
        root=oh.dump(stage+'-hud-repositioned')
        hud=oh.find(root,'hud_status_text');stop=oh.find(root,'hud_btn_stop');resume=oh.find(root,'hud_btn_resume')
    if hud is None or stop is None or resume is None:raise RuntimeError('HUD missing after drag')
    _,new_y=oh.coords(hud)
    if not 700<=new_y<=1050 or stop.get('enabled')!='true' or resume.get('enabled')!='true':
        raise RuntimeError('HUD drag not verified, or emergency stop unavailable')
    oh.screen(stage+'-hud-repositioned')
    print('Operator moved visible HUD clear of search, stop still enabled.',flush=True)
    return resume

def case(name,url,goal,kind):
    result={'case':name,'goal':goal,'initial_url':url,'model':MODEL,'kind':kind,'target_result':None,'terminal':None,'verified_success':False,'operator_opened_initial_website':False,'markers':[]}
    if not oh.shell('pm','path',CHROME,check=False).startswith('package:'): result['terminal']='stock Chrome missing';return result
    ok,detail=launch_site(url,name+'-preflight');result['preflight']=detail
    if not ok:result['terminal']='preflight blocked; no API calls';return result
    baseline=len(trace_entries());oh.app();verify_saved_config()
    try:
        set_field('et_goal',goal)
    except RuntimeError:
        # Retry the local test input once; still never start a mismatched task.
        set_field('et_goal',goal)
    oh.state(name+'-prepared');deadline=time.monotonic()+180
    for part in range(1,3):
        recstart=time.monotonic()
        def mark(event):result['markers'].append({'part':part,'event':event,'seconds':round(time.monotonic()-recstart,3)})
        with oh.Recording(name+'-actual-'+str(part)):
            if part==1:
                start=oh.locate('btn_start_task');mark('user_start');oh.tap_node(start);oh.screen(name+'-start')
            until=min(deadline,time.monotonic()+85);last_url=None
            while time.monotonic()<until:
                root=oh.dump(name+'-live-'+str(int(time.monotonic()*1000)),retries=1);ns,txt,addr=web_state(root)
                if addr and addr!=last_url:
                    last_url=addr;mark('real_navigation');print(name,'browser URL:',addr,flush=True)
                observation=verify_page(root,kind)
                if observation and result['target_result'] is None:
                    result['target_result']=observation;oh.screen(name+'-verified-result');mark('verified_target_result');print('INDEPENDENT RESULT',name,observation,flush=True)
                status=oh.find(root,'tv_run_status');hud=oh.find(root,'hud_status_text');st=' | '.join(n.get('text','') for n in (status,hud) if n is not None);print(name,'status:',st,flush=True)
                if is_blocked(txt,addr) and not oh.is_main_ui(root):
                    result['terminal']='website challenge or login barrier; stopped, no workaround';mark('site_barrier');stop=oh.find(root,'hud_btn_stop')
                    if stop is not None and stop.get('enabled')=='true':oh.tap_node(stop)
                    else:oh.shell('am','force-stop',PKG,check=False)
                    break
                if any(t in st for t in ('PAUSED_FOR_USER','待人工接管','已暂停等待人工接管')):
                    if not result['operator_opened_initial_website'] and oh.is_main_ui(root):
                        # Start on the agreed website homepage only; no keyword/search/filter gestures by operator.
                        mark('operator_opened_initial_website');ok,detail=launch_site(url,name+'-initial');result['operator_opened_initial_website']=True
                        if not ok:result['terminal']='initial public site unavailable';break
                        r=oh.dump(name+'-initial-page');resume=oh.find(r,'hud_btn_resume')
                        if resume is None or resume.get('enabled')!='true':result['terminal']='no verified Resume on public page';break
                        try:resume=reposition_hud(r,name+'-initial-page')
                        except RuntimeError as e:result['terminal']='HUD setup failed: '+str(e);break
                        mark('operator_repositioned_hud');oh.tap_node(resume);mark('model_resumed')
                    else:result['terminal']='safety pause, not overridden';mark('safety_pause');break
                elif 'COMPLETED' in st or '已完成 ·' in st:result['terminal']='application completed';mark('app_completed');time.sleep(1);break
                elif any(t in st for t in ('ERROR','STOPPED','出错 ·','已停止 ·')):result['terminal']='application error or stopped';mark('app_stopped');break
                time.sleep(0.8)
        if result['terminal'] or time.monotonic()>=deadline:break
    result['terminal']=result['terminal'] or 'timeout';calls=trace_entries()[baseline:];result['model_calls']=len(calls);result['successful_visual_calls']=sum(x.get('http_status')==200 and x.get('image_count')==1 and x.get('action') is not None for x in calls)
    result['verified_success']=bool(result['terminal']=='application completed' and result['successful_visual_calls']>0 and result['target_result'])
    if result['terminal']=='timeout':
        r=oh.dump(name+'-timeout-check');stop=oh.find(r,'hud_btn_stop')
        if stop is not None and stop.get('enabled')=='true':oh.tap_node(stop)
        else:oh.shell('am','force-stop',PKG,check=False);raise RuntimeError('Cannot confirm controlled stop; suite halted')
    oh.app();oh.screen(name+'-final-log');return result

# No provider credentials are needed to bring a fresh emulator browser to ready state.
if '--preflight-only' in sys.argv:
    config()
    preflight=[]
    for name,url,_,_ in SITES:
        ok,detail=launch_site(url,name+'-preflight')
        preflight.append({'case':name,'ready':ok,'detail':detail})
        print('PREFLIGHT',json.dumps(preflight[-1],ensure_ascii=False),flush=True)
    (OUT/'website-preflight-results.json').write_text(json.dumps(preflight,ensure_ascii=False,indent=2))
    if not any(r['ready'] for r in preflight):raise SystemExit('No accessible public website; no model requests')
    oh.app();verify_saved_config()
    raise SystemExit(0)

results=[]
try:
    verify_saved_config()
    ready_file=OUT/'website-preflight-results.json'
    ready={r['case']:r for r in json.loads(ready_file.read_text())} if ready_file.exists() else {}
    for args in SITES:
        try:
            name,url,goal,kind=args
            if ready and not ready.get(name,{}).get('ready'):
                r={'case':name,'goal':goal,'initial_url':url,'kind':kind,'verified_success':False,'model_calls':0,'terminal':'preflight blocked; no retry or API calls','preflight':ready.get(name,{}).get('detail')}
            else:r=case(*args)
            results.append(r);print('CASE RESULT',json.dumps(r,ensure_ascii=False),flush=True)
        finally:(OUT/'deepseek-suite-results.json').write_text(json.dumps(results,ensure_ascii=False,indent=2))
finally:oh.shell('am','force-stop',PKG,check=False)
if not all(r['verified_success'] for r in results) or len(results)!=len(SITES):raise SystemExit('Some case not verified; report per-case outcomes')
