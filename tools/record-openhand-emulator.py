#!/usr/bin/env python3
"""Record the real APK on an isolated, freshly provisioned emulator.
No real accounts, model keys, external LLM calls, composited mockups, or fake success.
Permission grants are documented test setup using Android shell, not simulated user taps.
"""
import pathlib
import re
import subprocess
import time
import xml.etree.ElementTree as ET

OUT = pathlib.Path("recording-evidence")
OUT.mkdir(exist_ok=True)
PKG = "com.openhand.agent"
ACT = PKG + "/.android.MainActivity"
SERVICE = PKG + "/.android.OpenHandAccessibilityService"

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
    remote = "/sdcard/openhand-ui.xml"
    last = ""
    for _ in range(retries):
        try:
            shell("uiautomator", "dump", remote, timeout=15)
            xml = adb("exec-out", "cat", remote)
            root = ET.fromstring(xml)
            (OUT / (name + ".xml")).write_text(xml, encoding="utf-8")
            return root
        except (subprocess.SubprocessError, ET.ParseError) as e:
            last = str(e)
            time.sleep(1)
    raise RuntimeError("Unable to read actual UI hierarchy: " + last)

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

def app():
    shell("am","start","-W","-n",ACT)
    time.sleep(1.0)

def state(label):
    root = dump(label)
    screen(label)
    text = " | ".join(n.get("text","") for n in root.iter("node") if n.get("text"))
    print(label + ": " + text[:1800], flush=True)
    return root, text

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

try:
    with Recording("01-real-onboarding"):
        app()
        root, text = state("01-permission-before")
        if find(root,"tv_acc_status") is None:
            raise RuntimeError("Main activity permission card missing")
        time.sleep(2)
        # Dedicated synthetic emulator. Operator explicitly grants test permissions via shell.
        # This is NOT an assertion that a normal user completed manual Android system settings.
        shell("settings","put","secure","enabled_accessibility_services",SERVICE)
        shell("settings","put","secure","accessibility_enabled","1")
        shell("appops","set",PKG,"SYSTEM_ALERT_WINDOW","allow")
        time.sleep(3)
        # Explicit Home/return triggers MainActivity.onResume and refreshes permission badges.
        shell("input","keyevent","3")
        app()
        root, text = state("02-permission-after")
        for rid in ("tv_acc_status","tv_overlay_status"):
            badge = find(root,rid)
            if badge is None or "已开启" not in badge.get("text",""):
                raise RuntimeError("Actual permission badge not enabled: " + rid)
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
        if goal is None or "Offline gesture channel test" not in goal.get("text",""):
            raise RuntimeError("Synthetic goal not present in real input")
        tap_node(locate("btn_start_task"))
        time.sleep(4)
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
