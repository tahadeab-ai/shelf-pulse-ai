#!/usr/bin/env python3
"""Read-only UI harness around one previously signed APK on a disposable emulator.
No test APK, private application reads, network, external share or retained outputs.
"""
import collections
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import zlib

ADB, SERIAL, APK_PATH, LANGUAGE = sys.argv[1:]
assert LANGUAGE == "en"  # Arabic complete evidence is retained from the prior exact-APK run.
STAGE = "BOOTSTRAP"
APP = "com.shelfpulse.ai"
ACT = APP + "/.ui.MainActivity"
ROOT = Path(os.environ["RUNNER_TEMP"])
W, H = 480, 960
AR = {
    "Manual photo review • No AI":"مراجعة الصورة يدوياً • بدون ذكاء اصطناعي",
    "This interim build has no AI model. Live Scan and Video Audit are unavailable. Use manual photo review.":"هذا الإصدار المؤقت لا يحتوي على نموذج ذكاء اصطناعي. المسح المباشر وجرد الفيديو غير متاحين. استخدم مراجعة الصور يدوياً.",
    "Inventory Records":"سجلات الجرد",
    "Manual photo review • No AI inference":"مراجعة الصورة يدوياً • بدون استدلال",
    "No inventory records saved yet.":"لا توجد سجلات جرد محفوظة حتى الآن.",
    "Manually marked":"علامات يدوية",
    "Import Photo":"استيراد صورة",
    "Enable camera":"تفعيل الكاميرا",
    "Live Scan":"مسح مباشر",
    "Video Audit":"تدقيق الفيديو",
    "History":"السجل",
    "Snap & Verify":"التقاط وتحقق",
    "Save Session":"حفظ الجلسة",
    "Confirm manual count":"تأكيد العد اليدوي",
    "2 Total Units":"2 وحدة إجمالية",
    "Cancel":"إلغاء",
    "Save":"حفظ",
    "2 items":"2 عنصر",
    "Local":"محلي",
    "Export / Share":"تصدير / مشاركة",
    "Export & Share Inventory":"تصدير ومشاركة بيانات الجرد",
    "PDF Audit Report":"تقرير تدقيق PDF",
    "Annotated Proof Photo":"صورة إثبات بصرية محددة",
}
def L(en):
    return AR[en] if LANGUAGE == "ar" else en

MANUAL = L("Manual photo review • No AI")
LIMIT = L("This interim build has no AI model. Live Scan and Video Audit are unavailable. Use manual photo review.")
HISTORY = L("Inventory Records")
HISTORY_LABEL = L("Manual photo review • No AI inference")
EMPTY = L("No inventory records saved yet.")
PIC = "shelfpulse-signed-manual-fixture-" + LANGUAGE + ".png"

def mark(stage):
    global STAGE
    STAGE = stage
    print("SIGNED_MANUAL15_" + LANGUAGE.upper() + "_" + stage, flush=True)

def check_camera_denied():
    package = shell("dumpsys", "package", APP)
    require(re.search(r"(?m)^\s*android\.permission\.CAMERA: granted=false(?:,|\s|$)", package), "Camera denial not verified")

def require(ok, reason):
    if not ok:
        raise AssertionError(reason)

def adb(*args, timeout=30, binary=False, allow_error=False):
    p = subprocess.run([ADB, "-s", SERIAL, *args], stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    require(allow_error or p.returncode == 0, "adb command failed: " + args[0])
    return p.stdout if binary else p.stdout.decode("utf-8", "replace").strip()

def shell(*args, timeout=30):
    return adb("shell", *args, timeout=timeout)

def offline_state():
    # Check actual settings and a live service indication, not a single transient
    # status captured before the emulator finishes unlocking.
    airplane=shell("settings","get","global","airplane_mode_on")
    mobile=shell("settings","get","global","mobile_data")
    wifi=shell("settings","get","global","wifi_on")
    status=shell("cmd","wifi","status")
    disabled=bool(re.search(r"(?im)^\s*Wi-?fi is disabled\s*$",status))
    connectivity=shell("dumpsys","connectivity")
    default_lines=[line.split(":",1)[1].strip().casefold() for line in connectivity.splitlines()
                   if re.match(r"(?i)^\s*Active default network:",line)]
    no_default=default_lines in (["none"], ["null"])
    return airplane,mobile,wifi,disabled,no_default

def offline():
    a,m,w,disabled,no_default=offline_state()
    require(a=="1" and m=="0" and w in ("0","3") and disabled and no_default,
            "Synthetic emulator offline state changed (airplane="+a+", mobile="+m+", wifi="+w+", no_default="+str(no_default)+")")

def establish_offline():
    # Run after display configuration and unlock, on the exact disposable AVD.
    # Three consecutive readbacks prevent the former pre-unlock race.
    shell("cmd","connectivity","airplane-mode","enable")
    shell("cmd","wifi","set-wifi-enabled","disabled")
    shell("settings","put","global","mobile_data","0")
    shell("svc","data","disable")
    consecutive=0
    for attempt in range(15):
        a,m,w,disabled,no_default=offline_state()
        if a=="1" and m=="0" and w in ("0","3") and disabled and no_default:
            consecutive+=1
            if consecutive==3:
                mark("OFFLINE_STABLE_AFTER_UNLOCK")
                return
        else:
            consecutive=0
        time.sleep(1)
    raise AssertionError("Offline state never stabilized after unlock")

def foreground():
    require(bool(shell("pidof", APP)), "signed app process absent")
    lines=shell("dumpsys", "activity", "activities").splitlines()
    resumed=[l for l in lines if "topResumedActivity" in l or "mResumedActivity" in l or "ResumedActivity:" in l]
    require(any(re.search(r"\b"+re.escape(APP)+r"/",l) for l in resumed), "signed Activity not resumed")

def dump():
    shell("rm","-f","/sdcard/signed-manual-qa.xml")
    response=shell("uiautomator","dump","/sdcard/signed-manual-qa.xml",timeout=25)
    require("dumped to:" in response.lower() and "signed-manual-qa.xml" in response, "UI dump unavailable")
    d = adb("exec-out", "cat", "/sdcard/signed-manual-qa.xml", binary=True)
    require(0 < len(d) <= 2_000_000 and b"<!DOCTYPE" not in d, "unexpected UI XML")
    return ET.fromstring(d)

def normalize_digits(value):
    return (value or "").translate(str.maketrans("٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹", "01234567890123456789"))

def label(n, value, package=APP):
    return n.attrib.get("package") == package and normalize_digits(value) in (normalize_digits(n.attrib.get("text")), normalize_digits(n.attrib.get("content-desc")))

def visible(tree, value, package=APP):
    return any(label(n, value, package) for n in tree.iter("node"))

def wait_tree(predicate, reason, seconds=45, stable=1):
    until = time.monotonic() + seconds
    last = None
    consecutive = 0
    while time.monotonic() < until:
        try:
            tree = dump()
            if predicate(tree):
                consecutive += 1
                if consecutive >= stable:
                    return tree
            else:
                consecutive = 0
        except (ET.ParseError, subprocess.TimeoutExpired, AssertionError) as e:
            last = type(e).__name__
            consecutive = 0
        time.sleep(0.6)
    raise AssertionError(reason + (" (" + last + ")" if last else ""))

def point(node):
    bounds = node.attrib.get("bounds", "")
    m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
    require(m is not None, "missing control bounds")
    a,b,c,d = map(int,m.groups())
    require(0 <= a < c <= W and 0 <= b < d <= H, "control outside expected screen")
    return ((a+c)//2,(b+d)//2)

def click_node(tree, predicate, reason, permit_parent=True, nav=False, top=False):
    parent = {child: n for n in tree.iter("node") for child in n if child.tag == "node"}
    points = set()
    for n in tree.iter("node"):
        if predicate(n):
            target = n
            if permit_parent:
                while target is not None and target.attrib.get("clickable") != "true":
                    target = parent.get(target)
            if target is not None and target.attrib.get("enabled") == "true":
                x,y = point(target)
                if nav and y < H * 0.70:
                    continue
                if top and y > H * 0.35:
                    continue
                points.add((x,y))
    require(len(points) == 1, "ambiguous or absent " + reason)
    x,y = next(iter(points))
    offline()
    shell("input","tap",str(x),str(y))

def click(value, seconds=45, nav=False):
    tree = wait_tree(lambda t: visible(t,value), "Missing " + value, seconds)
    click_node(tree, lambda n: label(n,value), value, nav=nav)

def show(value, seconds=45):
    return wait_tree(lambda t: visible(t,value), "Missing " + value, seconds)

def swipe_up():
    offline()
    shell("input","swipe","240","690","240","340","400")

def history_visible(value):
    for _ in range(6):
        tree = dump()
        if visible(tree,value):
            return tree
        swipe_up()
        time.sleep(0.35)
    raise AssertionError("History item missing: " + value)

def marked(tree, count):
    parent = {child: n for n in tree.iter("node") for child in n if child.tag=="node"}
    for n in tree.iter("node"):
        if n.attrib.get("package") != APP:
            continue
        t=normalize_digits(n.attrib.get("text",""))
        if t == str(count) + " " + L("Manually marked") or t == L("Manually marked") + " " + str(count):
            return True
        if t == L("Manually marked"):
            target=parent.get(n)
            for _ in range(2):
                if target is None:
                    break
                if any(normalize_digits(q.attrib.get("text")) == str(count) and q.attrib.get("package") == APP
                       for q in target.iter("node")):
                    return True
                target=parent.get(target)
    return False

def create_fixture():
    width,height=320,240
    raw=bytearray()
    for y in range(height):
        raw.append(0)
        for x in range(width):
            rgb=(255,255,255)
            if 40<=x<130 and 50<=y<200: rgb=(0,0,255)
            elif 170<=x<260 and 50<=y<200: rgb=(255,0,0)
            raw.extend(rgb)
    def chunk(kind, data):
        return struct.pack(">I",len(data))+kind+data+struct.pack(">I",zlib.crc32(kind+data))
    png=b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",width,height,8,2,0,0,0))+chunk(b"IDAT",zlib.compress(raw))+chunk(b"IEND",b"")
    p=ROOT/PIC
    with p.open("xb") as f:
        f.write(png)
    remote="/sdcard/Pictures/ShelfPulseSignedQA/"+PIC
    shell("mkdir","-p","/sdcard/Pictures/ShelfPulseSignedQA")
    adb("push",str(p),remote)
    shell("am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+remote)
    until=time.monotonic()+30
    while time.monotonic()<until:
        rows=shell("content","query","--uri","content://media/external/images/media","--projection","_display_name")
        if rows.count(PIC)==1:
            return
        time.sleep(1)
    raise AssertionError("Synthetic image not indexed by MediaStore")

def screen_colors():
    # Read actual screen bytes, not fabricated coordinates. Standard PNG RGB/RGBA
    # decoder bounded to exact emulator resolution; no dependency or screenshot retention.
    d=adb("exec-out","screencap","-p",binary=True)
    require(0<len(d)<=4_000_000 and d[:8]==b"\x89PNG\r\n\x1a\n","invalid screen PNG")
    pos=8; chunks=[]; info=None; done=False
    while pos+12<=len(d):
        size=struct.unpack_from(">I",d,pos)[0]; kind=d[pos+4:pos+8]
        require(pos+12+size<=len(d),"invalid screen chunk")
        data=d[pos+8:pos+8+size]; crc=struct.unpack_from(">I",d,pos+8+size)[0]
        require(zlib.crc32(kind+data)==crc,"screen PNG CRC")
        if kind==b"IHDR":
            require(info is None and size==13,"screen header")
            info=struct.unpack(">IIBBBBB",data)
        elif kind==b"IDAT": chunks.append(data)
        elif kind==b"IEND":
            done=True;break
        pos+=12+size
    require(done and info is not None,"missing screen PNG structures")
    width,height,depth,typ,compression,filt,interlace=info
    require((width,height)==(W,H) and depth==8 and typ in (2,6) and (compression,filt,interlace)==(0,0,0),"screen PNG unsupported")
    bpp=3 if typ==2 else 4; stride=width*bpp
    dec=zlib.decompressobj();raw=dec.decompress(b"".join(chunks),(stride+1)*height+1)
    require(len(raw)==(stride+1)*height and dec.eof and not dec.unused_data,"invalid screen PNG pixel data")
    prev=bytearray(stride)
    groups={"red":[], "blue":[]}
    for y in range(height):
        base=y*(stride+1); mode=raw[base]; row=bytearray(raw[base+1:base+1+stride])
        require(mode<=4,"invalid PNG filter")
        if mode:
            for i in range(stride):
                a=row[i-bpp] if i>=bpp else 0
                b=prev[i]
                c=prev[i-bpp] if i>=bpp else 0
                if mode==1: v=a
                elif mode==2: v=b
                elif mode==3: v=(a+b)//2
                else:
                    p=a+b-c; pa=abs(p-a); pb=abs(p-b); pc=abs(p-c)
                    v=a if pa<=pb and pa<=pc else b if pb<=pc else c
                row[i]=(row[i]+v)&255
        prev=row
        if not 150<y<850: continue
        for x in range(width):
            r,g,b=row[bpp*x:bpp*x+3]
            if r>=225 and g<=30 and b<=30: groups["red"].append((x,y))
            elif b>=225 and r<=30 and g<=30: groups["blue"].append((x,y))
    boxes={}
    for kind, coords in groups.items():
        require(1_000<=len(coords)<=90_000,"synthetic screen rectangle missing: "+kind)
        xs=[x for x,y in coords]; ys=[y for x,y in coords]
        box=(min(xs),min(ys),max(xs),max(ys))
        a,b,c,d=box
        require(c-a>=30 and d-b>=45 and len(coords)>=0.85*(c-a+1)*(d-b+1),"synthetic rectangle not isolated")
        boxes[kind]=box
    blue,red=boxes["blue"],boxes["red"]
    require(blue[2]<red[0] and abs(blue[1]-red[1])<=2 and abs(blue[3]-red[3])<=2,"unexpected fixture rendering")
    return [((b[0]+b[2])//2,(b[1]+b[3])//2) for b in (blue,red)]

CONTROLLER={"com.google.android.permissioncontroller","com.android.permissioncontroller"}
def visible_camera_deny(tree):
    nodes=[n for n in tree.iter("node") if n.attrib.get("package") in CONTROLLER]
    words=" ".join(n.attrib.get("text","")+" "+n.attrib.get("content-desc","") for n in nodes)
    return "ShelfPulse AI" in words and bool(re.search(r"camera|pictures|record video",words,re.I)) and any(
        n.attrib.get("text","").replace("’","'").casefold()=="don't allow" for n in nodes)

def launch(expected_title):
    offline()
    status=shell("am","start","-W","-n",ACT,timeout=45)
    require("Status: ok" in status,"signed launch failed")
    denied=False
    until=time.monotonic()+90
    # Aggregate only exact known product labels, never raw hierarchy or text.
    known = {
        "manual_en":"Manual photo review • No AI",
        "manual_ar":AR["Manual photo review • No AI"],
        "import_en":"Import Photo",
        "import_ar":AR["Import Photo"],
        "camera_en":"Enable camera",
        "camera_ar":AR["Enable camera"],
        "history_en":"Inventory Records",
        "history_ar":AR["Inventory Records"],
        "snap_nav_en":"Snap & Verify",
        "snap_nav_ar":AR["Snap & Verify"],
        "history_nav_en":"History",
        "history_nav_ar":AR["History"],
        "limit_en":"This interim build has no AI model. Live Scan and Video Audit are unavailable. Use manual photo review.",
        "limit_ar":AR["This interim build has no AI model. Live Scan and Video Audit are unavailable. Use manual photo review."],
    }
    observations=collections.Counter({k:0 for k in known})
    observations.update({k:0 for k in ("dump_ok","dump_error","app_nodes_present","foreground_verified","permission_deny_seen")})
    consecutive=0
    while time.monotonic()<until:
        try:
            t=dump()
        except (ET.ParseError,subprocess.TimeoutExpired,AssertionError):
            observations["dump_error"]+=1
            consecutive=0
            time.sleep(0.5)
            continue
        observations["dump_ok"]+=1
        if any(n.attrib.get("package")==APP for n in t.iter("node")):
            observations["app_nodes_present"]+=1
        for key,value in known.items():
            if visible(t,value):
                observations[key]+=1
        denial_visible=visible_camera_deny(t)
        if denial_visible:
            observations["permission_deny_seen"]+=1
        active=False
        try:
            foreground()
            active=True
            observations["foreground_verified"]+=1
        except AssertionError:
            pass
        # Never count an inaccessible/incomplete observation or a permission
        # modal as a successful foreground manual-screen observation.
        if visible(t,expected_title) and active and not denial_visible:
            offline()
            consecutive+=1
            if consecutive==2:
                print("SIGNED_MANUAL15_LAUNCH_OBSERVATIONS", LANGUAGE, "pass", dict(observations), flush=True)
                return
        else:
            consecutive=0
        if not denied and denial_visible:
            click_node(t,lambda n:n.attrib.get("package") in CONTROLLER and n.attrib.get("text","").replace("’","'").casefold()=="don't allow","observed app-specific camera permission denial")
            denied=True
            mark("CAMERA_DIALOG_DENIED")
        time.sleep(0.5)
    print("SIGNED_MANUAL15_LAUNCH_OBSERVATIONS", LANGUAGE, "fail", dict(observations), flush=True)
    raise AssertionError("Signed app manual launch not visible")

def locale_readback(wanted):
    response = shell("cmd", "locale", "get-app-locales", APP, "--user", "0")
    tags = re.findall(r"\[([^\[\]]*)\]", response)
    actual = tags[0] if len(tags)==1 else None
    explicit = actual is not None and re.fullmatch(wanted+r"(?:-[A-Za-z0-9]+)*",actual) is not None
    classification = ("expected_explicit" if explicit else "empty" if actual=="" else "other_or_unrecognized")
    print("SIGNED_MANUAL15_LOCALE_READBACK", LANGUAGE, wanted, classification, flush=True)
    require(explicit, "App locale did not persist as requested")

def confirm_snap(title, banner):
    def observed(t):
        foreground()
        offline()
        return visible(t, title) and not visible(t, banner)
    return wait_tree(observed, "Manual Snap destination not proven", stable=2)

def main():
    establish_offline()
    offline()
    require(not any(line.strip()=="package:"+APP for line in shell("pm","list","packages",APP).splitlines()),"application was not absent")
    install=adb("install","--no-streaming",APK_PATH,timeout=100).splitlines()
    require(bool(install) and install[-1].strip()=="Success" and not any("Failure" in l for l in install),"fresh installed APK failed")
    dump_text=shell("dumpsys","package",APP)
    require(re.search(r"\bversionCode=15\b",dump_text) and re.search(r"\bversionName=2\.5\.1\b",dump_text)
            and "primaryCpuAbi=arm64-v8a" in dump_text and "DEBUGGABLE" not in dump_text,"installed package identity/ABI mismatch")
    mark("EXACT_FRESH_INSTALL")
    # Standard app locale shell command only establishes initial English.
    # Arabic is chosen with the app's own visible language control.
    shell("cmd","locale","set-app-locales",APP,"--user","0","--locales","en")
    locale_readback("en")
    create_fixture()
    launch("Manual photo review • No AI")
    mark("ENGLISH_INITIAL_REAL_LAUNCH")
    # AppCompat's initial locale migration can reconcile a pre-launch
    # framework-only locale. Exercise an explicit user preference instead:
    # English -> Arabic -> English through the real History top-bar control.
    click("History", nav=True)
    show("Inventory Records")
    def toggle(old_title, old_label, old_desc, new_title, wanted):
        def locale_button(n):
            return label(n,old_label) or label(n,old_desc)
        def ready(t):
            foreground()
            offline()
            return visible(t,old_title) and any(locale_button(n) for n in t.iter("node"))
        tree=wait_tree(ready, "Current language toggle not available", stable=2)
        click_node(tree,locale_button,"current top-bar language toggle "+wanted,top=True)
        def changed(t):
            foreground()
            offline()
            return visible(t,new_title) and not visible(t,old_title)
        wait_tree(changed, "Actual locale switch did not settle: "+wanted, seconds=90, stable=2)
        locale_readback(wanted)
    toggle("Inventory Records","English","App Language",AR["Inventory Records"],"ar")
    toggle(AR["Inventory Records"],"العربية","لغة التطبيق","Inventory Records","en")
    mark("EXPLICIT_AR_TO_EN_LOCALE_ROUNDTRIP")
    click("Snap & Verify", nav=True)
    locale_readback(LANGUAGE)
    confirm_snap(MANUAL, LIMIT)
    show(L("Import Photo"))
    show(L("Enable camera"))
    check_camera_denied()
    mark("LOCALE_FOREGROUND_CAMERA_DENIED")
    for tab, stage in (("Live Scan","LIVE_DISABLED"), ("Video Audit","VIDEO_DISABLED")):
        confirm_snap(MANUAL, LIMIT)
        click(L(tab), nav=True)
        def route(t):
            offline()
            foreground()
            return visible(t,LIMIT) and not visible(t,MANUAL)
        wait_tree(route, "Actual unavailable route not proven: " + stage, stable=2)
        mark(stage)
        click(L("Snap & Verify"), nav=True)
        confirm_snap(MANUAL, LIMIT)
    click(L("History"), nav=True)
    show(HISTORY)
    history_visible(EMPTY)
    mark("EMPTY_HISTORY_BEFORE_IMPORT")
    click(L("Snap & Verify"), nav=True)
    confirm_snap(MANUAL, LIMIT)
    click(L("Import Photo"))
    picker=re.compile(r"com(\.google)?\.android\.providers\.media(\.module)?:id/icon_thumbnail")
    def is_thumb(n):return picker.fullmatch(n.attrib.get("resource-id","")) is not None
    tree=wait_tree(lambda t:len([n for n in t.iter("node") if is_thumb(n)])==1,"Expected one synthetic Photo Picker thumbnail")
    click_node(tree,is_thumb,"synthetic photo picker thumbnail",permit_parent=False)
    show(MANUAL)
    show(L("Save Session"))
    foreground()
    wait_tree(lambda t:marked(t,0),"Expected zero initial manual markers")
    mark("REAL_PICKER_ZERO_MANUAL_MARKERS")
    points=screen_colors()
    for count,(x,y) in enumerate(points,1):
        offline();foreground();shell("input","tap",str(x),str(y))
        wait_tree(lambda t:marked(t,count),"Actual manual marker count did not reach "+str(count))
    mark("TWO_REAL_SCREEN_TAPS")
    click(L("Save Session"))
    show(L("Confirm manual count"))
    show(L("2 Total Units"))
    click(L("Cancel"))
    wait_tree(lambda t:marked(t,2),"Cancel changed draft")
    click(L("History"), nav=True)
    show(HISTORY)
    history_visible(EMPTY)
    mark("CONFIRM_CANCEL_NO_AUTOSAVE")
    click(L("Snap & Verify"), nav=True)
    show(L("Save Session"))
    wait_tree(lambda t:marked(t,2),"Draft not retained")
    click(L("Save Session"))
    show(L("Confirm manual count"))
    show(L("2 Total Units"))
    click(L("Save"))
    wait_tree(lambda t:not visible(t,L("Confirm manual count")) and visible(t,L("History")),"Explicit save dialog did not finish",stable=2)
    click(L("History"), nav=True)
    show(HISTORY)
    tree=history_visible(HISTORY_LABEL)
    require(sum(label(n,HISTORY_LABEL) for n in tree.iter("node"))==1 and visible(tree,L("2 items")) and visible(tree,L("Local")),"Expected one local 2-item manual history session")
    mark("EXPLICIT_SAVE_LOCAL_HISTORY")
    shell("am","force-stop",APP)
    launch(MANUAL)
    locale_readback(LANGUAGE)
    click(L("History"), nav=True)
    show(HISTORY)
    tree=history_visible(HISTORY_LABEL)
    require(sum(label(n,HISTORY_LABEL) for n in tree.iter("node"))==1 and visible(tree,L("2 items")) and visible(tree,L("Local")),"History did not survive cold reopen")
    click(L("Export / Share"))
    show(L("Export & Share Inventory"))
    show(L("PDF Audit Report"))
    show(L("Annotated Proof Photo"))
    shell("input","keyevent","4")
    show(HISTORY)
    offline()
    foreground()
    check_camera_denied()
    mark("COLD_HISTORY_EXPORT_MENU_NO_SHARE")
    mark("FUNCTIONAL_COMPLETE")

def failure_summary():
    # Disposable emulator only. Never output XML/screenshots or raw logs,
    # package data, other app identities, commands, paths or user contents.
    try:
        present = bool(adb("shell","pidof",APP,allow_error=True,timeout=5))
        resumed = False
        try:
            foreground()
            resumed = True
        except Exception:
            pass
        print("SIGNED_MANUAL15_FAILURE_AFTER_LAST_COMPLETED_STAGE", LANGUAGE, STAGE, "process_present", present, "resumed", resumed, flush=True)
        crash = adb("logcat","-b","crash","-d","-t","100",allow_error=True,timeout=10)
        own = APP in crash
        print("SIGNED_MANUAL15_FAILURE_CRASH_BUFFER", "app_mentioned", own,
              "java_fatal", own and "FATAL EXCEPTION" in crash,
              "native_fatal", own and bool(re.search(r"Fatal signal|signal \d+ \(",crash)), flush=True)
        exit_info = adb("shell","dumpsys","activity","exit-info",APP,allow_error=True,timeout=10)
        reasons = re.findall(r"reason=\d+ \(([A-Z_ ]{1,40})\)", exit_info)
        print("SIGNED_MANUAL15_FAILURE_EXIT_REASONS", ",".join(reasons[:4]) or "unavailable", flush=True)
    except Exception:
        print("SIGNED_MANUAL15_FAILURE_DIAGNOSTIC_UNAVAILABLE", LANGUAGE, STAGE, flush=True)

if __name__ == "__main__":
    try:
        main()
    except Exception:
        failure_summary()
        raise
