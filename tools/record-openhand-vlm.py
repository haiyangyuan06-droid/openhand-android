#!/usr/bin/env python3
"""True local VLM task, isolated official APK, no API key or fabricated success.
Uses same non-suppressing real Android evidence helper. Operator setup is separate
from actual model-driven task; never issue calculator/clock arithmetic/timer gestures.
"""
import importlib.util, pathlib, time, re, json
spec=importlib.util.spec_from_file_location("oh",pathlib.Path(__file__).with_name("record-openhand-emulator.py"))
oh=importlib.util.module_from_spec(spec);spec.loader.exec_module(oh)
PKG=oh.PKG; OUT=oh.OUT
MODEL="qwen3-vl:2b-instruct"; URL="http://127.0.0.1:11434/v1"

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

def select_target():
    # Check only known stock apps; no operator taps in target apps.
    for pkg in ("com.google.android.calculator","com.android.calculator2"):
        if oh.shell("pm","path",pkg,check=False).startswith("package:"):
            return pkg,"calculator","Open Calculator, calculate 12 plus 7, press equals, leave the result visible."
    for pkg in ("com.google.android.deskclock","com.android.deskclock"):
        if oh.shell("pm","path",pkg,check=False).startswith("package:"):
            return pkg,"clock","Open Clock, set a one minute timer and start it."
    raise RuntimeError("Neither stock Calculator nor Clock installed; refuse fake task")

def actual_result(root,pkg,kind):
    nodes=[n for n in root.iter("node") if n.get("package")==pkg]
    if not nodes: return None
    # Require actual foreground target package (not a Background/HUD text).
    activity=oh.shell("dumpsys","activity","activities",timeout=10,check=False)
    if not any(pkg in line for line in activity.splitlines() if "mResumedActivity" in line or "topResumedActivity" in line):
        return None
    texts=[n.get("text","") for n in nodes]
    if kind=="calculator":
        result=[n for n in nodes if n.get("resource-id","").rsplit("/",1)[-1] in ("result_final","result") and n.get("text","").strip()=="19"]
        if result:
            return "Actual "+pkg+" final calculator result view contains 19."
    else:
        # Conservative timer proof: timer view + running pause button + countdown under 1 minute.
        # Reject elapsed/stopwatch UI, generic incidental numbers, or unverified duration.
        running=[n for n in nodes if re.search(r"\bpause\b|暂停",(n.get("content-desc","")+" "+n.get("text","")).lower()) and n.get("enabled")=="true"]
        timer_context=any("timer" in (n.get("resource-id","")+" "+n.get("content-desc","")+" "+n.get("text","")).lower() for n in nodes)
        countdown=[t for t in texts if re.fullmatch(r"(?:0:)?0?0:[0-5]\d|0?1:00",t.strip())]
        if running and timer_context and countdown:
            return "Actual "+pkg+" timer screen showing running Pause control and countdown "+countdown[0]+"."
    return None

def record_task():
    if not (OUT/"vlm-warm-response-2.json").is_file():
        raise RuntimeError("No actual model warm benchmark evidence")
    pkg,kind,goal=select_target()
    print("Actual installed target:",pkg,"task:",goal,flush=True)
    (OUT/"vlm-task-spec.json").write_text(json.dumps({"target_package":pkg,"kind":kind,"goal":goal,"model":MODEL,"operator_setup_only":True},indent=2))
    with oh.Recording("01-real-vlm-setup"):
        oh.app()
        oh.state("vlm-01-before")
        try: oh.enable_accessibility_real_ui()
        finally: oh.permission_diagnostics("vlm-02-system-grant")
        oh.shell("appops","set",PKG,"SYSTEM_ALERT_WINDOW","allow")
        oh.app()
        time.sleep(3)
        root,_=oh.state("vlm-03-connected")
        acc=oh.find(root,"tv_acc_status");overlay=oh.find(root,"tv_overlay_status")
        evidence=oh.permission_diagnostics("vlm-03-bind")
        if not oh.system_accessibility_bound(evidence) or overlay is None or "已开启" not in overlay.get("text",""):
            raise RuntimeError("Real Android service binding or overlay permission not confirmed; no VLM task")
        if acc is None or "已开启" not in acc.get("text",""):
            print("Badge disagrees with actual Android binding; only the ordinary app Start gate will decide whether task runs.",flush=True)
        set_field("et_base_url",URL)
        set_field("et_model",MODEL)
        key=oh.locate("et_api_key")
        # Blank field displays its hint in some accessibility implementations.
        # It is a fresh install, no key ever entered. Reject masked/actual text not equal to hint.
        text=key.get("text","")
        if text and not text.startswith("API Key"):
            raise RuntimeError("Unexpected nonblank key; no model call")
        choose_always()
        checked("cb_strict_safety",True)
        checked("cb_offline_demo",False)
        set_field("et_goal",goal)
        oh.state("vlm-04-configured")
    # Model actions only after the normal Start button. Operator may move out of the setup
    # screen solely if the app initially pauses for its own UI; clearly log this.
    result=None; formula_seen=False; initial_resume=False; terminal=None
    deadline=time.monotonic()+480
    for part in range(1,5):
        with oh.Recording(f"02-real-vlm-task-{part}"):
            if part==1:
                start=oh.locate("btn_start_task")
                ev=oh.permission_diagnostics("vlm-before-start")
                if not oh.system_accessibility_bound(ev): raise RuntimeError("Binding lost before ordinary Start")
                oh.tap_node(start)
                oh.screen("vlm-start-immediate")
            chunk_end=min(deadline,time.monotonic()+95)
            while time.monotonic()<chunk_end:
                root=oh.dump("vlm-live-"+str(int(time.monotonic()*1000)),retries=1)
                text=" | ".join(n.get("text","") for n in root.iter("node") if n.get("text"))
                # Record formula evidence independently; no operator target interaction.
                for n in root.iter("node"):
                    if n.get("package")==pkg and "formula" in n.get("resource-id","") and "12+7" in n.get("text","").replace(" ","").replace("＋","+"):
                        formula_seen=True
                verified=actual_result(root,pkg,kind)
                if verified:
                    result=verified
                    oh.screen("vlm-observed-target-result")
                    (OUT/"vlm-observed-target-result.txt").write_text(result)
                status=oh.find(root,"tv_run_status")
                hud=oh.find(root,"hud_status_text")
                status_text=" | ".join(n.get("text","") for n in (status,hud) if n is not None)
                print("Real task status:",status_text,"target result:",bool(result),flush=True)
                if any(t in status_text for t in ("PAUSED_FOR_USER","待人工接管","已暂停等待人工接管")):
                    if not initial_resume and not result and oh.is_main_ui(root):
                        initial_resume=True
                        # Only if its own setup page blocked the agent, the operator opens
                        # the clean target app. The VLM alone must perform arithmetic/timer UI.
                        print("Operator opens verified stock target app after setup-screen safety pause; no arithmetic or timer action",flush=True)
                        launched=oh.shell("am","start","-W","-a","android.intent.action.MAIN","-c","android.intent.category.LAUNCHER","-p",pkg)
                        print("Actual operator target launch:",launched,flush=True)
                        time.sleep(2)
                        root=oh.dump("vlm-operator-target-app")
                        if not any(n.get("package")==pkg for n in root.iter("node")):
                            terminal="operator target launch not verified";break
                        resume=oh.find(root,"hud_btn_resume")
                        if resume is None or resume.get("enabled")!="true":
                            terminal="initial pause; no visible Resume";break
                        oh.tap_node(resume)
                    else:
                        terminal="safety pause; not overridden";break
                if "COMPLETED" in status_text or "已完成 ·" in status_text:
                    terminal="app reported completed";break
                if any(t in status_text for t in ("ERROR","STOPPED","出错 ·","已停止 ·")):
                    terminal="app reported error/stopped";break
                time.sleep(3)
        if terminal or time.monotonic()>=deadline:break
    # Do not return to setup until actual target output has been captured. Logs are supplementary.
    oh.app()
    status=oh.locate("tv_run_status")
    logs=oh.locate("tv_logs")
    oh.screen("vlm-final-app-log")
    (OUT/"vlm-final-app-log.txt").write_text(status.get("text","")+"\n"+logs.get("text",""),encoding="utf-8")
    verified_success=bool(result and terminal=="app reported completed" and (kind!="calculator" or formula_seen))
    report={"verified_success":verified_success,"actual_target_result":result,"formula_seen":formula_seen,"terminal":terminal or "timeout","app_status":status.get("text",""),"model":MODEL}
    (OUT/"vlm-result.json").write_text(json.dumps(report,ensure_ascii=False,indent=2))
    print("Actual VLM result:",report,flush=True)
    if not verified_success:raise RuntimeError("True local model task not independently verified as complete")

try:
    record_task()
except Exception as e:
    (OUT/"vlm-error.txt").write_text(str(e),encoding="utf-8")
    raise
finally:
    oh.permission_diagnostics("vlm-final-service-evidence")
    oh.shell("am","force-stop",PKG,check=False)
