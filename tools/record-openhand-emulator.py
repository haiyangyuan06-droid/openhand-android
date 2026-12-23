#!/usr/bin/env python3
"""Record the real APK on an isolated, freshly provisioned emulator.
No real accounts, model keys, external LLM calls, composited mockups, or fake success.
Accessibility is granted via actual Android Settings UI; shell sets overlay only on this isolated emulator.
"""
import pathlib
import base64
import re
import subprocess
import time
import xml.etree.ElementTree as ET

OUT = pathlib.Path("recording-evidence")
OUT.mkdir(exist_ok=True)
PKG = "com.openhand.agent"
ACT = PKG + "/.android.MainActivity"
SERVICE = PKG + "/.android.OpenHandAccessibilityService"
SERVICE_LABEL = "OpenHand 视觉大模型操控服务"
SETTINGS_PKG = "com.android.settings"

def adb(*args, timeout=30, check=True):
    p = subprocess.run(["adb", *args], capture_output=True, timeout=timeout, check=check)
    return p.stdout.decode("utf-8", errors="replace").strip()

def shell(*args, **kw):
    return adb("shell", *args, **kw)

def screen(name):
    dst = OUT / (name + ".png")
    p = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, check=True, timeout=30)
    if not p.stdout.startswith(b"\x89PNG\r\n\x1a\n"):
        raise RuntimeError("Invalid screenshot")
    dst.write_bytes(p.stdout)

def dump(name="live", retries=3):
    last = ""
    for _ in range(retries):
        try:
            # Unlike adb shell uiautomator dump, this instrumentation explicitly
            # preserves existing accessibility services and never changes foreground UI.
            output = adb("shell","am","instrument","-w","-r","org.openhand.evidence/.NonSuppressingDump",timeout=25)
            match = re.search(r"^INSTRUMENTATION_RESULT: xml_b64=(\S+)$",output,re.MULTILINE)
            if match is None or "FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES" not in output:
                raise RuntimeError("Non-suppressing inspection unavailable: "+output[-500:])
            xml = base64.b64decode(match.group(1),validate=True).decode("utf-8")
            root = ET.fromstring(xml)
            (OUT / (name + ".xml")).write_text(xml, encoding="utf-8")
            return root
        except (subprocess.SubprocessError, ET.ParseError, ValueError, RuntimeError) as e:
            last = str(e)
            time.sleep(1)
    raise RuntimeError("Unable to read real UI without suppressing OpenHand: "+last)

def find(root, rid):
    return next((x for x in root.iter("node") if x.get("resource-id", "") == PKG+":id/"+rid), None)

def coords(node):
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib["bounds"])
    if not match:
        raise RuntimeError("Unusable node bounds")
    a,b,c,d = map(int, match.groups())
    if a >= c or b >= d:
        raise RuntimeError("Target not visible")
    return (a+c)//2, (b+d)//2

def tap_node(node):
    x,y = coords(node)
    shell("input", "tap", str(x), str(y))
    time.sleep(0.5)

def locate(rid, direction="down", attempts=8):
    for i in range(attempts):
        root = dump()
        node = find(root, rid)
        if node is not None:
            return node
        y1,y2 = (1010,330) if direction == "down" else (330,1010)
        shell("input","swipe","360",str(y1),"360",str(y2),"450")
        time.sleep(0.5)
    raise RuntimeError("Real UI element not found: " + rid)

def is_main_ui(root):
    main_ids = ("tv_acc_status","btn_open_acc","tv_overlay_status","et_base_url",
                "cb_offline_demo","btn_save_cfg","et_goal","btn_start_task","tv_run_status","tv_logs")
    return any(find(root,rid) is not None for rid in main_ids)

def app():
    # ACTION_ACCESSIBILITY_SETTINGS can remain on top of the very same Android
    # activity task. A plain am start may bring that Settings screen back, not MainActivity.
    # First navigate back from actual Settings screens without stopping the bound service.
    for i in range(4):
        try:
            root=dump("return-to-app-"+str(i))
        except RuntimeError:
            break
        if is_main_ui(root):
            return
        if not settings_nodes(root):
            break
        shell("input","keyevent","4")
        time.sleep(0.8)
    # NEW_TASK|CLEAR_TASK clears only the UI task; never force-stop the package or its
    # independently bound accessibility service. Verify actual visible OpenHand resource IDs.
    launched=shell("am","start","-W","-f","0x10008000","-n",ACT)
    print("OpenHand explicit MainActivity launch:",launched,flush=True)
    time.sleep(1.0)
    for i in range(3):
        root=dump("return-explicit-main-"+str(i))
        if is_main_ui(root):
            return
        time.sleep(1)
    screen("return-main-not-visible")
    raise RuntimeError("Could not confirm actual OpenHand MainActivity; no service failure inferred")

def state(label):
    root = dump(label)
    screen(label)
    text = " | ".join(n.get("text","") for n in root.iter("node") if n.get("text"))
    print(label + ": " + text[:1800], flush=True)
    return root, text

def setting_text(node):
    return (node.get("text","") + " " + node.get("content-desc","")).strip()

def settings_nodes(root):
    return [n for n in root.iter("node") if n.get("package") == SETTINGS_PKG]

def setting_service_row(root):
    # The exact accessibility service label is from the signed v1.0.4 resources.
    rows = [n for n in settings_nodes(root) if setting_text(n) in (SERVICE_LABEL, "OpenHand")]
    exact = [n for n in rows if setting_text(n) == SERVICE_LABEL]
    if len(exact) == 1:
        return exact[0]
    return rows[0] if len(rows) == 1 else None

def permission_diagnostics(label):
    # Read-only Android evidence, captured before any cleanup/force-stop.
    lines = [
        "enabled_accessibility_services=" + shell("settings","get","secure","enabled_accessibility_services",check=False),
        "accessibility_enabled=" + shell("settings","get","secure","accessibility_enabled",check=False),
        "=== dumpsys accessibility ===",
        shell("dumpsys","accessibility",timeout=20,check=False),
        "=== dumpsys app services ===",
        shell("dumpsys","activity","services",PKG,timeout=20,check=False),
        "=== app-related logcat ===",
        "\n".join(line for line in adb("logcat","-d","-t","1500",timeout=20,check=False).splitlines()
                  if any(word in line.lower() for word in ("openhand","accessibility","securityexception","permission denial")))
    ]
    evidence="\n".join(lines)
    (OUT/(label+".txt")).write_text(evidence,encoding="utf-8")
    print(label + ": " + lines[0] + "; " + lines[1],flush=True)
    return evidence

def system_accessibility_bound(evidence):
    full_component=PKG+"/com.openhand.agent.android.OpenHandAccessibilityService"
    enabled = next((line.split("=",1)[1] for line in evidence.splitlines()
                    if line.startswith("enabled_accessibility_services=")), "")
    bound = next((line for line in evidence.splitlines() if "Bound services:" in line), "")
    return ((full_component in enabled.split(":") or SERVICE in enabled.split(":"))
            and "accessibility_enabled=1" in evidence
            and "Service[label="+SERVICE_LABEL+"," in bound
            and "hasBound=true" in evidence)

def find_accessibility_toggle(root):
    nodes = settings_nodes(root)
    parents = {child:parent for parent in root.iter() for child in parent}
    switches = [n for n in nodes if n.get("enabled")=="true" and
                n.get("checkable")=="true" and ("Switch" in n.get("class","") or n.get("resource-id","").endswith("/switch_widget"))]
    safe_candidates = []
    for node in switches:
        cursor = node
        for _ in range(4):
            label = " ".join(setting_text(n) for n in cursor.iter("node")).lower()
            if "shortcut" in label or "快捷" in label:
                break
            if ("use openhand" in label or "使用 openhand" in label or "使用openhand" in label or
                "allow openhand" in label):
                safe_candidates.append(node)
                break
            cursor = parents.get(cursor)
            if cursor is None:
                break
    if len(safe_candidates)==1:
        return safe_candidates[0]
    # If there is exactly one switch on the confirmed OpenHand detail page, it is unambiguous.
    if len(switches)==1:
        return switches[0]
    return None

def permission_confirmations(root):
    nodes = settings_nodes(root)
    titles = [n for n in nodes if n.get("resource-id")=="com.android.settings:id/permissionDialog_title"]
    if len(titles)==1 and setting_text(titles[0]) == (
            "Allow " + SERVICE_LABEL + " to have full control of your device?"):
        # Observed exact Android 12 permission dialog. Deny and Uninstall have
        # different resource IDs and are never matched.
        return [n for n in nodes if n.get("resource-id")=="com.android.settings:id/permission_enable_allow_button"
                and n.get("class")=="android.widget.Button" and n.get("clickable")=="true"
                and n.get("enabled")=="true" and setting_text(n)=="Allow"]
    # Legacy AlertDialog variant; caller additionally checks the named app and permission wording.
    return [n for n in nodes if n.get("resource-id","").endswith("/button1")
            and n.get("class")=="android.widget.Button" and n.get("clickable")=="true"
            and n.get("enabled")=="true" and setting_text(n).lower() in ("allow","ok","允许","确定")]

def enable_accessibility_real_ui():
    tap_node(locate("btn_open_acc"))
    root,text = state("02-android-accessibility-settings")
    row = setting_service_row(root)
    for i in range(6):
        if row is not None:
            break
        # Some builds put the installed service under a dedicated downloaded apps page.
        subrows = [n for n in settings_nodes(root) if setting_text(n).lower() in
                   ("downloaded apps","installed apps","installed services","已下载的应用","已安装的应用","已安装的服务")]
        if len(subrows)==1:
            tap_node(subrows[0])
        else:
            shell("input","swipe","360","1010","360","330","450")
        root,text = state("02-service-search-"+str(i))
        row = setting_service_row(root)
    if row is None:
        raise RuntimeError("Real Android accessibility list did not expose the exact OpenHand service; no shell-forced grant")
    screen("02-openhand-service-list")
    print("Operator taps exact OpenHand accessibility service in Android Settings",flush=True)
    tap_node(row)
    root,text = state("02-openhand-service-detail")
    if "OpenHand" not in text:
        raise RuntimeError("Settings did not show OpenHand service detail page")
    lowered=text.lower()
    if "restricted setting" in lowered or "受限设置" in text:
        raise RuntimeError("Android denied accessibility as restricted; no bypass attempted")
    toggle = find_accessibility_toggle(root)
    if toggle is None:
        raise RuntimeError("OpenHand accessibility main toggle not unambiguously identified")
    if toggle.get("checked") != "true":
        tap_node(toggle)
        root,text = state("02-openhand-allow-dialog")
        lower=text.lower()
        if "restricted setting" in lower or "受限设置" in text:
            raise RuntimeError("Android denied the requested permission; no bypass attempted")
        # Tap only an explicit, affirmative system confirmation that names this exact app.
        confirmations = permission_confirmations(root)
        if confirmations:
            if len(confirmations)!=1 or "OpenHand" not in text:
                raise RuntimeError("System confirmation did not unambiguously name OpenHand")
            if not any(word in lower for word in ("control","accessibility","permission","控制","无障碍","权限")):
                raise RuntimeError("Unknown system permission prompt; not confirming")
            tap_node(confirmations[0])
            root,text = state("02-openhand-allow-confirmed")
        elif find_accessibility_toggle(root) is None or find_accessibility_toggle(root).get("checked") != "true":
            raise RuntimeError("No affirmative permission confirmation or enabled toggle visible")
    time.sleep(2)
    root,text = state("02-openhand-toggle-after")
    # Do not synthesize or force permission if Android has refused the service.
    final_toggle = find_accessibility_toggle(root)
    if final_toggle is not None and final_toggle.get("checked") != "true":
        raise RuntimeError("Real Android Settings service toggle remains disabled")

class Recording:
    def __init__(self, name):
        self.name = name
        self.remote = "/sdcard/" + name + ".mp4"
        self.proc = None

    def __enter__(self):
        self.proc = subprocess.Popen(["adb","shell","screenrecord","--size","720x1280","--bit-rate","4000000","--time-limit","120",self.remote])
        time.sleep(2)
        if self.proc.poll() is not None:
            raise RuntimeError("Android screenrecord exited prematurely")
        return self

    def __exit__(self, typ, value, tb):
        # SIGINT triggers MP4 muxer finalization. No force-kill unless timeout.
        # Prefer exact device PID(s) if Android's toybox pkill is not installed.
        pids = shell("pidof","screenrecord",check=False).split()
        numeric = [p for p in pids if p.isdecimal()]
        if numeric:
            shell("kill","-2",*numeric,check=False)
        elif shell("command","-v","pkill",check=False):
            shell("pkill","-2","screenrecord",check=False)
        try:
            self.proc.wait(timeout=20)
        except subprocess.TimeoutExpired:
            self.proc.terminate()
            self.proc.wait(timeout=10)
        for _ in range(4):
            try:
                adb("pull",self.remote,str(OUT / (self.name+".mp4")),timeout=30)
                if (OUT / (self.name+".mp4")).stat().st_size > 1000:
                    return False
            except (OSError,subprocess.SubprocessError):
                time.sleep(1)
        if typ is None:
            raise RuntimeError("No actual recording could be retrieved")
        return False

def main():
    try:
        with Recording("01-real-onboarding"):
            app()
            root, text = state("01-permission-before")
            if find(root,"tv_acc_status") is None:
                raise RuntimeError("Main activity permission card missing")
            time.sleep(2)
            # Dedicated synthetic emulator: accessibility must be granted using the actual
            # Android Settings UI, not by forcing a secure settings database value.
            try:
                enable_accessibility_real_ui()
            finally:
                permission_diagnostics("02-accessibility-diagnostics")
            # Overlay setup remains a documented shell grant on the isolated emulator only.
            shell("appops","set",PKG,"SYSTEM_ALERT_WINDOW","allow")
            time.sleep(2)
            app()
            deadline=time.monotonic()+15
            badge_confirmed=False
            while True:
                root,text = state("02-permission-after")
                acc = find(root,"tv_acc_status")
                overlay = find(root,"tv_overlay_status")
                badge_confirmed = acc is not None and "已开启" in acc.get("text","")
                if badge_confirmed and overlay is not None and "已开启" in overlay.get("text",""):
                    break
                if time.monotonic()>=deadline:
                    break
                time.sleep(3)
            evidence=permission_diagnostics("02-accessibility-bind-evidence")
            if not system_accessibility_bound(evidence):
                raise RuntimeError("System did not independently confirm bound OpenHand accessibility service; no task attempted")
            if not badge_confirmed:
                # Actual Android grant and independently bound service are confirmed. Trigger
                # onResume from Home to eliminate a stale MainActivity badge; no service stop.
                print("Android independently reports bound service; refreshing actual MainActivity via Home/launch",flush=True)
                shell("input","keyevent","3")
                time.sleep(1)
                launched=shell("am","start","-W","-f","0x10008000","-n",ACT)
                print("Explicit MainActivity relaunch:",launched,flush=True)
                time.sleep(2)
                app()
                root,text=state("02-permission-home-relaunch")
                acc=find(root,"tv_acc_status")
                overlay=find(root,"tv_overlay_status")
                badge_confirmed=acc is not None and "已开启" in acc.get("text","")
                evidence=permission_diagnostics("02-accessibility-after-relaunch")
                if not system_accessibility_bound(evidence):
                    raise RuntimeError("Service did not remain bound after relaunch; no task attempted")
            if overlay is None or "已开启" not in overlay.get("text",""):
                raise RuntimeError("Overlay permission badge not confirmed")
            if not badge_confirmed:
                print("System grant/connection confirmed; app badge still disabled. Operator will make ONE ordinary offline Start attempt, respecting the app's own gate.",flush=True)
            else:
                print("Both actual MainActivity badges enabled; proceeding with offline demonstration.",flush=True)
            time.sleep(2)
            # Keep strict safety enabled; do not enter any API key.
            demo = locate("cb_offline_demo")
            if demo.get("checked") != "true":
                tap_node(demo)
            root = dump("03-offline-checkbox")
            checked = find(root,"cb_offline_demo")
            if checked is None or checked.get("checked") != "true":
                raise RuntimeError("Actual offline mode not selected")
            screen("03-offline-checkbox")
            time.sleep(2)
        with Recording("02-real-offline-demo"):
            tap_node(locate("et_goal"))
            shell("input","text","Offline%sgesture%schannel%stest")
            shell("input","keyevent","4")
            root, text = state("04-synthetic-goal")
            goal = find(root,"et_goal")
            if goal is None:
                try: goal = locate("et_goal",direction="up",attempts=4)
                except RuntimeError: goal = None
            if goal is None or "Offline gesture channel test" not in goal.get("text",""):
                raise RuntimeError("Synthetic goal not present in real input")
            # The ordinary Start button is the only attempted entry point. No direct AgentController
            # invocation, private API or bypass of the app's own isConnected check.
            tap_node(locate("btn_start_task"))
            screen("05-start-immediate")
            time.sleep(0.7)
            screen("05-start-toast-window")
            try:
                immediate=dump("05-start-immediate-ui",retries=1)
                immediate_text=" | ".join(n.get("text","") for n in immediate.iter("node") if n.get("text"))
                print("Actual immediate Start UI:",immediate_text[:1800],flush=True)
            except RuntimeError:
                immediate_text=""
            time.sleep(3)
            # The OpenHand setup screen itself may trigger its protection. That is real evidence.
            # Inspect actual state before any operator action.
            root, text = state("05-observed-start-state")
            # Status may be below the fold. Search only the app's real run-status resource.
            try:
                run_status = locate("tv_run_status")
                text = text + " | " + run_status.get("text","")
                screen("05-observed-run-status")
            except RuntimeError:
                pass
            paused = any(token in text for token in ("PAUSED_FOR_USER","待人工接管","已暂停等待人工接管"))
            if "IDLE" in text and not paused:
                permission_diagnostics("05-start-gate-diagnostics")
                print("Actual Start did not change app state from IDLE; no further task action attempted.",flush=True)
            if paused:
                # Go to a harmless real Settings screen as *operator* after an observed pause.
                # This is not represented as an OpenHand-controlled app launch.
                print("Operator opens Android Display settings after actual safety pause",flush=True)
                shell("am","start","-W","-a","android.settings.DISPLAY_SETTINGS")
                time.sleep(2)
                root, text = state("06-operator-display-settings")
                resume = find(root,"hud_btn_resume")
                if resume is not None and resume.get("enabled") == "true":
                    tap_node(resume)
                    time.sleep(9)
                    state("07-after-real-hud-resume")
                else:
                    print("HUD resume button unavailable in UI dump; do not guess coordinates",flush=True)
            app()
            root, text = state("08-return-to-app")
            try:
                status = locate("tv_run_status")
                screen("09-final-run-status")
                # Logs can be below the fold; locate by actual ID rather than assuming visibility.
                logs = locate("tv_logs")
                dump("09-final-run-log")
                print("ACTUAL_FINAL_STATUS:",status.get("text",""),flush=True)
                if logs is not None:
                    print("ACTUAL_FINAL_LOG:",logs.get("text",""),flush=True)
                screen("09-final-run-log")
                value = status.get("text","")
                if ("COMPLETED" in value or "离线演示完成" in value) and logs is not None and "离线" in logs.get("text",""):
                    result = "Offline demonstration completed on Android emulator; verified from app's actual state/log. Not a commercial visual-model task or true physical phone."
                else:
                    result = "Real APK and UI recorded; offline demonstration NOT verified as completed. Actual status: " + value
                (OUT/"result.txt").write_text(result,encoding="utf-8")
                print(result,flush=True)
                time.sleep(3)
            except RuntimeError as exc:
                (OUT/"result.txt").write_text("Real recording; final app state not verified: "+str(exc),encoding="utf-8")
                raise
    except Exception as e:
        if not (OUT/"result.txt").exists():
            (OUT/"result.txt").write_text("Actual recording attempt stopped: "+str(e),encoding="utf-8")
        raise
    finally:
        # No real device or accounts involved, but remove test grants and app from emulator.
        shell("am","force-stop",PKG,check=False)
        shell("settings","put","secure","enabled_accessibility_services","",check=False)
        shell("settings","put","secure","accessibility_enabled","0",check=False)
        shell("appops","set",PKG,"SYSTEM_ALERT_WINDOW","default",check=False)

if __name__ == "__main__":
    main()
