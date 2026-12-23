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

def calc_result(nodes,value):
    return any(n.get('resource-id','').rsplit('/',1)[-1] in ('result_final','result') and n.get('text','').strip()==str(value) for n in nodes)

def clock_result(nodes,seconds):
    if not nodes:return None
    running=any(re.search(r'\bpause\b|暂停',(n.get('content-desc','')+' '+n.get('text','')).lower()) and n.get('enabled')=='true' for n in nodes)
    context=any('timer' in (n.get('resource-id','')+' '+n.get('content-desc','')+' '+n.get('text','')).lower() for n in nodes)
    if not running or not context:return None
    for n in nodes:
        label=n.get('text','').strip();m=re.fullmatch(r'(?:(\d+):)?(\d{1,2}):([0-5]\d)',label)
        if m:
            v=int(m.group(1) or 0)*3600+int(m.group(2))*60+int(m.group(3))
            if seconds-15<=v<=seconds:return {'countdown':label,'seconds':v,'pause_enabled':True}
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

def actual_case(name,goal,initial,formula,value,timer_seconds):
    result={'case':name,'goal':goal,'model':MODEL,'calculation':None,'timer':None,'terminal':None,'verified_success':False,'operator_opened_initial_app':False}
    if not initial or (value is not None and not CALC) or (timer_seconds is not None and not CLOCK):
        result['terminal']='required stock app missing';return result
    # Reset stock app data to ensure prior screenshots/results don't satisfy target.
    for p in set(x for x in (CALC if value is not None else None,CLOCK if timer_seconds is not None else None) if x):
        status=oh.shell('pm','clear',p)
        if 'Success' not in status:raise RuntimeError('Target data reset failed: '+p)
    baseline_calls=len(trace_entries())
    oh.app();set_field('et_goal',goal);oh.state(name+'-prepared')
    formula_seen=False; deadline=time.monotonic()+180
    for part in range(1,3):
        with oh.Recording(name+'-actual-'+str(part)):
            if part==1:
                start=oh.locate('btn_start_task');oh.tap_node(start);oh.screen(name+'-start')
            until=min(deadline,time.monotonic()+85)
            while time.monotonic()<until:
                root=oh.dump(name+'-live-'+str(int(time.monotonic()*1000)),retries=1)
                calc_nodes=observed(root,CALC) if value is not None else []
                for n in calc_nodes:
                    if 'formula' in n.get('resource-id',''):
                        t=n.get('text','').replace(' ','').replace('×','*').replace('−','-').replace('＋','+')
                        if t==formula:formula_seen=True
                if value is not None and formula_seen and calc_result(calc_nodes,value) and result['calculation'] is None:
                    oh.screen(name+'-calculator-result');result['calculation']={'formula':formula,'result':value}; print('Independently verified calculator output',result['calculation'],flush=True)
                if timer_seconds is not None and result['timer'] is None:
                    timer=clock_result(observed(root,CLOCK),timer_seconds)
                    if timer:oh.screen(name+'-timer-result');result['timer']=timer;print('Independently verified running timer',timer,flush=True)
                status=oh.find(root,'tv_run_status');hud=oh.find(root,'hud_status_text');status_text=' | '.join(n.get('text','') for n in (status,hud) if n is not None)
                print(name,'status:',status_text,flush=True)
                if any(t in status_text for t in ('PAUSED_FOR_USER','待人工接管','已暂停等待人工接管')):
                    if not result['operator_opened_initial_app'] and oh.is_main_ui(root) and not result['calculation'] and not result['timer']:
                        # Only leave OpenHand's own protected settings screen; never act on the goal.
                        launch(initial);result['operator_opened_initial_app']=True;time.sleep(2)
                        node_root=oh.dump(name+'-operator-initial-app')
                        if not observed(node_root,initial):result['terminal']='initial app not foreground';break
                        resume=oh.find(node_root,'hud_btn_resume')
                        if resume is None or resume.get('enabled')!='true':result['terminal']='no verified Resume in initial app';break
                        oh.tap_node(resume)
                    else:result['terminal']='safety pause, not overridden';break
                elif 'COMPLETED' in status_text or '已完成 ·' in status_text:result['terminal']='application completed';break
                elif any(t in status_text for t in ('ERROR','STOPPED','出错 ·','已停止 ·')):result['terminal']='application error or stopped';break
                time.sleep(0.6)
        if result['terminal'] or time.monotonic()>=deadline:break
    # Count as finished only with independent witnessed results and the app completion status.
    result['terminal']=result['terminal'] or 'timeout'
    calls=trace_entries()[baseline_calls:]
    result['model_calls']=len(calls)
    result['successful_visual_calls']=sum(x.get('http_status')==200 and x.get('image_count')==1 and x.get('action') is not None for x in calls)
    result['verified_success']=bool(result['terminal']=='application completed' and result['successful_visual_calls']>0 and (value is None or result['calculation']) and (timer_seconds is None or result['timer']))
    if result['terminal']=='timeout':
        # Explicitly stop before transitioning to next test; never perform the target task.
        root=oh.dump(name+'-timeout-check');stop=oh.find(root,'hud_btn_stop')
        if stop is not None and stop.get('enabled')=='true':oh.tap_node(stop)
        else:
            oh.shell('am','force-stop',PKG,check=False)
            raise RuntimeError('Timeout cannot confirm controlled stop; suite halted')
    oh.app();oh.screen(name+'-final-log')
    return result

cases=[('01-calculate','Open Calculator, enter 12+7*3 (multiplication before addition), press equals and leave the result visible. Do not calculate only in your reply.',CALC,'12+7*3',33,None),
       ('02-timer','Open Clock, enter an exact two-minute-thirty-second timer and start it. Leave the running countdown screen visible.',CLOCK,None,None,150),
       ('03-cross-app','In Calculator enter 45*2+15 and press equals. Leave the result visible briefly. Then open Clock and set a timer of 1 minute 45 seconds and start it. Finish with the running timer visible.',CALC,'45*2+15',105,105)]
results=[]
try:
    print('Stock packages:',CALC,CLOCK,flush=True)
    config()
    for case in cases:
        try:
            r=actual_case(*case);results.append(r);print('CASE RESULT',json.dumps(r,ensure_ascii=False),flush=True)
        finally:(OUT/'deepseek-suite-results.json').write_text(json.dumps(results,ensure_ascii=False,indent=2))
finally:
    oh.shell('am','force-stop',PKG,check=False)
if not all(r['verified_success'] for r in results) or len(results)!=len(cases):raise SystemExit('Suite did not verify every case; report per-case outcomes, no all-pass claim')
