#!/usr/bin/env python3
"""True DeepSeek visual model task, isolated official APK, no API key or fabricated success.
Uses same non-suppressing real Android evidence helper. Operator setup is separate
from actual model-driven task; never issue calculator/clock arithmetic/timer gestures.
"""
import importlib.util, pathlib, time, re, json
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
    oh.shell("input","text",value.replace(" ","%s"))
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


def stock(names):
    for p in names:
        if oh.shell('pm','path',p,check=False).startswith('package:'):return p
    return None
CALC=stock(('com.google.android.calculator','com.android.calculator2'))
CLOCK=stock(('com.google.android.deskclock','com.android.deskclock'))

def observed(root,pkg):
    if not pkg:return []
    activity=oh.shell('dumpsys','activity','activities',timeout=10,check=False)
    if not any(pkg in line for line in activity.splitlines() if 'mResumedActivity' in line or 'topResumedActivity' in line):return []
    return [n for n in root.iter('node') if n.get('package')==pkg]

def label(n):
    return ' '.join((n.get('text',''),n.get('content-desc',''))).strip()

def displayed_seconds(n):
    for t in (n.get('text','').strip(),n.get('content-desc','').strip()):
        m=re.fullmatch(r'(?:(\d+):)?(\d{1,2}):([0-5]\d)(?:[.,]\d+)?',t)
        if m:return int(m.group(1) or 0)*3600+int(m.group(2))*60+int(m.group(3))
        m=re.fullmatch(r'(\d+)h\s*(\d+)m\s*(\d+)s',t,re.I)
        if m:return int(m.group(1))*3600+int(m.group(2))*60+int(m.group(3))
        if re.search(r'\d+\s*(minute|second|hour)',t,re.I):
            units={'hour':3600,'minute':60,'second':1}; vals=re.findall(r'(\d+)\s*(hour|minute|second)s?',t,re.I)
            if vals:return sum(int(n)*units[u.lower()] for n,u in vals)
    return None

def clock_result(nodes,kind,prior):
    if not nodes:return None
    if kind=='alarm':
        # Require exact alarm time, new name, and enabled toggle in same alarm row.
        for parent in nodes:
            descendants=list(parent.iter('node'))
            if not 3<=len(descendants)<=45:continue
            text=' '.join(label(n) for n in descendants).lower()
            enabled=any(n.get('checked')=='true' and ('switch' in n.get('class','').lower() or 'on' in label(n).lower()) for n in descendants)
            time_ok=bool(re.search(r'\b0?7:30\s*(?:a\.?m\.?)?\b',text))
            name_ok='study' in text
            other_time=bool(re.search(r'\b(?:[1-9]|1[0-2]):(?:[0-5][0-9])\s*(?:p\.?m\.?)',text))
            if enabled and time_ok and name_ok and not other_time:
                return {'alarm_time':'07:30','label':'Study','enabled':True,'witness':text[:400]}
        return None
    running=any(re.search(r'\bpause\b|\bstop\b|暂停|停止',label(n).lower()) and n.get('enabled')=='true' and n.get('clickable')=='true' for n in nodes)
    prefix='stopwatch' if kind=='stopwatch' else 'timer'
    times=[(n,displayed_seconds(n)) for n in nodes if prefix in n.get('resource-id','').lower() and 'setup' not in n.get('resource-id','').lower()]
    times=[(n,v) for n,v in times if v is not None]
    if not running or not times:return None
    n,v=max(times,key=lambda pair:pair[1]); evidence={'display':label(n),'seconds':v,'running_control':True}
    if kind=='stopwatch':
        if prior is not None and v>prior.get('seconds',-1):evidence['prior_seconds']=prior['seconds'];evidence['increasing']=True
        return evidence
    if 130<=v<=150:return evidence
    return None

def launch(pkg):
    out=oh.shell('am','start','-W','-a','android.intent.action.MAIN','-c','android.intent.category.LAUNCHER','-p',pkg)
    if 'Error:' in out:raise RuntimeError('Stock launch failed')
    print('Operator opened initial app only:',pkg,flush=True)

def config():
    oh.app(); oh.enable_accessibility_real_ui(); oh.shell('appops','set',PKG,'SYSTEM_ALERT_WINDOW','allow');oh.app();time.sleep(2)
    if not oh.system_accessibility_bound(oh.permission_diagnostics('deepseek-bind')):raise RuntimeError('Service not bound')
    set_field('et_base_url',URL);set_field('et_model',MODEL)
    key=oh.locate('et_api_key');assert not key.get('text','') or key.get('text','').startswith('API Key')
    choose_always();checked('cb_strict_safety',True);checked('cb_offline_demo',False)

def trace_entries():
    p=OUT/'deepseek-actual-requests.jsonl'
    return [json.loads(line) for line in p.read_text().splitlines()] if p.exists() else []

def actual_case(name,goal,kind):
    result={'case':name,'goal':goal,'model':MODEL,'kind':kind,'target_result':None,'terminal':None,'verified_success':False,'operator_opened_initial_app':False,'markers':[]}
    if not CLOCK:result['terminal']='stock Clock missing';return result
    if 'Success' not in oh.shell('pm','clear',CLOCK):raise RuntimeError('Clock data reset failed')
    baseline_calls=len(trace_entries());oh.app();set_field('et_goal',goal);oh.state(name+'-prepared');prior=None;deadline=time.monotonic()+180;done_seen=False
    for part in range(1,3):
        record_start=time.monotonic()
        def mark(event):
            result['markers'].append({'part':part,'event':event,'seconds':round(time.monotonic()-record_start,3)})
        with oh.Recording(name+'-actual-'+str(part)):
            if part==1:
                start=oh.locate('btn_start_task');mark('user_start');oh.tap_node(start);oh.screen(name+'-start')
            until=min(deadline,time.monotonic()+85)
            while time.monotonic()<until:
                root=oh.dump(name+'-live-'+str(int(time.monotonic()*1000)),retries=1)
                nodes=observed(root,CLOCK)
                current=clock_result(nodes,kind,prior)
                if current:
                    if kind!='stopwatch' or current.get('increasing'):
                        if result['target_result'] is None:
                            result['target_result']=current;oh.screen(name+'-verified-result');mark('verified_target_result');print('INDEPENDENT RESULT',name,current,flush=True)
                    prior=current
                status=oh.find(root,'tv_run_status');hud=oh.find(root,'hud_status_text');st=' | '.join(n.get('text','') for n in (status,hud) if n is not None)
                print(name,'status:',st,flush=True)
                if any(t in st for t in ('PAUSED_FOR_USER','待人工接管','已暂停等待人工接管')):
                    if not result['operator_opened_initial_app'] and oh.is_main_ui(root) and result['target_result'] is None:
                        mark('operator_initial_app_only');launch(CLOCK);result['operator_opened_initial_app']=True;time.sleep(2);r=oh.dump(name+'-operator-initial-app')
                        if not observed(r,CLOCK):result['terminal']='initial Clock not foreground';break
                        resume=oh.find(r,'hud_btn_resume')
                        if resume is None or resume.get('enabled')!='true':result['terminal']='no verified Resume';break
                        oh.tap_node(resume);mark('model_resumed')
                    else:result['terminal']='safety pause, not overridden';mark('safety_pause');break
                elif 'COMPLETED' in st or '已完成 ·' in st:
                    if not done_seen:done_seen=True;mark('app_completed');time.sleep(1.5);continue
                    result['terminal']='application completed';break
                elif any(t in st for t in ('ERROR','STOPPED','出错 ·','已停止 ·')):result['terminal']='application error or stopped';mark('app_stopped');break
                time.sleep(0.6)
        if result['terminal'] or time.monotonic()>=deadline:break
    result['terminal']=result['terminal'] or 'timeout'
    calls=trace_entries()[baseline_calls:];result['model_calls']=len(calls);result['successful_visual_calls']=sum(x.get('http_status')==200 and x.get('image_count')==1 and x.get('action') is not None for x in calls)
    result['verified_success']=bool(result['terminal']=='application completed' and result['successful_visual_calls']>0 and result['target_result'])
    if result['terminal']=='timeout':
        r=oh.dump(name+'-timeout-check');stop=oh.find(r,'hud_btn_stop')
        if stop is not None and stop.get('enabled')=='true':oh.tap_node(stop)
        else:oh.shell('am','force-stop',PKG,check=False);raise RuntimeError('Timeout cannot confirm controlled stop; suite halted')
    oh.app();oh.screen(name+'-final-log');return result

cases=[('01-stopwatch','In Clock open the Stopwatch tab, start the stopwatch, then leave it running. Verify that it is counting up and report done.','stopwatch'),
       ('02-study-timer','Set a 2 minute 30 second study timer in Clock. On the Timer numeric keypad tap digit 2, then 3, then 0, without pressing Delete if the digits are correct. Verify 00h 02m 30s and tap Start. Leave the countdown running.','timer'),
       ('03-morning-alarm','Create an enabled 7:30 AM alarm in Clock and give it the label Study. Use the Alarm tab, add the alarm, set 7:30 AM, confirm, edit its label, and leave the enabled alarm visible.','alarm')]
results=[]
try:
    print('Stock Clock:',CLOCK,flush=True);config()
    for case in cases:
        try:
            r=actual_case(*case);results.append(r);print('CASE RESULT',json.dumps(r,ensure_ascii=False),flush=True)
        finally:(OUT/'deepseek-suite-results.json').write_text(json.dumps(results,ensure_ascii=False,indent=2))
finally:oh.shell('am','force-stop',PKG,check=False)
if not all(r['verified_success'] for r in results) or len(results)!=len(cases):raise SystemExit('Some case did not verify; report per-case outcomes')
