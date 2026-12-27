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

ADB, SERIAL, APK_PATH = sys.argv[1:]
APP = "com.shelfpulse.ai"
ACT = APP + "/.ui.MainActivity"
ROOT = Path(os.environ["RUNNER_TEMP"])
W, H = 480, 960
MANUAL = "Manual photo review • No AI"
LIMIT = "This interim build has no AI model. Live Scan and Video Audit are unavailable. Use manual photo review."
HISTORY = "Inventory Records"
HISTORY_LABEL = "Manual photo review • No AI inference"
EMPTY = "No inventory records saved yet."
PIC = "shelfpulse-signed-manual-fixture.png"

def require(ok, reason):
    if not ok:
        raise AssertionError(reason)

def adb(*args, timeout=30, binary=False, allow_error=False):
    p = subprocess.run([ADB, "-s", SERIAL, *args], stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    require(allow_error or p.returncode == 0, "adb command failed: " + args[0])
    return p.stdout if binary else p.stdout.decode("utf-8", "replace").strip()

def shell(*args, timeout=30):
    return adb("shell", *args, timeout=timeout)

def offline():
    require(shell("settings", "get", "global", "airplane_mode_on") == "1", "airplane off")
    require(shell("settings", "get", "global", "mobile_data") == "0", "mobile data enabled")
    require("Wifi is disabled" in shell("cmd", "wifi", "status"), "Wi-Fi enabled")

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

def label(n, value, package=APP):
    return n.attrib.get("package") == package and value in (n.attrib.get("text"), n.attrib.get("content-desc"))

def visible(tree, value, package=APP):
    return any(label(n, value, package) for n in tree.iter("node"))

def wait_tree(predicate, reason, seconds=45):
    until = time.monotonic() + seconds
    last = None
    while time.monotonic() < until:
        try:
            tree = dump()
            if predicate(tree):
                return tree
        except (ET.ParseError, subprocess.TimeoutExpired, AssertionError) as e:
            last = type(e).__name__
        time.sleep(0.6)
    raise AssertionError(reason + (" (" + last + ")" if last else ""))

def point(node):
    bounds = node.attrib.get("bounds", "")
    m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
    require(m is not None, "missing control bounds")
    a,b,c,d = map(int,m.groups())
    require(0 <= a < c <= W and 0 <= b < d <= H, "control outside expected screen")
    return ((a+c)//2,(b+d)//2)

def click_node(tree, predicate, reason, permit_parent=True):
    parent = {child: n for n in tree.iter("node") for child in n if child.tag == "node"}
    points = set()
    for n in tree.iter("node"):
        if predicate(n):
            target = n
            if permit_parent:
                while target is not None and target.attrib.get("clickable") != "true":
                    target = parent.get(target)
            if target is not None and target.attrib.get("enabled") == "true":
                points.add(point(target))
    require(len(points) == 1, "ambiguous or absent " + reason)
    x,y = next(iter(points))
    offline()
    shell("input","tap",str(x),str(y))

def click(value, seconds=45):
    tree = wait_tree(lambda t: visible(t,value), "Missing " + value, seconds)
    click_node(tree, lambda n: label(n,value), value)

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
        t=n.attrib.get("text","")
        if t == str(count) + " Manually marked" or t == "Manually marked " + str(count):
            return True
        if t == "Manually marked":
            target=parent.get(n)
            for _ in range(2):
                if target is None:
                    break
                if any(q.attrib.get("text") == str(count) and q.attrib.get("package") == APP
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
        require(5_000<=len(coords)<=90_000,"synthetic screen rectangle missing: "+kind)
        xs=[x for x,y in coords]; ys=[y for x,y in coords]
        box=(min(xs),min(ys),max(xs),max(ys))
        a,b,c,d=box
        require(c-a>=50 and d-b>=90 and len(coords)>=0.85*(c-a+1)*(d-b+1),"synthetic rectangle not isolated")
        boxes[kind]=box
    blue,red=boxes["blue"],boxes["red"]
    require(blue[2]<red[0] and abs(blue[1]-red[1])<=2 and abs(blue[3]-red[3])<=2,"unexpected fixture rendering")
    return [((b[0]+b[2])//2,(b[1]+b[3])//2) for b in (blue,red)]

CAMERA_PERMISSION = "android.permission.CAMERA"

def camera_declared_in_signed_manifest():
    # Actual SDK inspection of exact signed APK, not a guess from a project source file.
    aapt=Path(os.environ["ANDROID_HOME"])/"build-tools"/"35.0.0"/"aapt"
    p=subprocess.run([aapt,"dump","permissions",APK_PATH],check=True,text=True,
                     stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=30)
    lines=p.stdout.splitlines()
    require("package: "+APP in lines,"AAPT permissions package mismatch")
    uses=[l for l in lines if l.startswith("uses-permission:")]
    require(bool(uses),"AAPT permission list unavailable")
    camera=[l for l in uses if re.match(r"^uses-permission:\s+name='android\.permission\.CAMERA'(?:\s|$)",l)]
    require(len(camera)<=1,"Ambiguous camera permission declarations")
    return len(camera)==1

def camera_runtime_state0(dump_text):
    # Android 15 Settings.java emits a state only if recorded. Scope readback
    # to the fresh package and User 0; missing is explicitly not 'granted'.
    require("Package ["+APP+"]" in dump_text,"PackageManager dump identity mismatch")
    headers=list(re.finditer(r"(?m)^[ \t]*User[ \t]+(\d+):[^\r\n]*$",dump_text))
    user0=[(i,m) for i,m in enumerate(headers) if m.group(1)=="0"]
    require(len(user0)==1,"No unambiguous User 0 permission scope")
    idx,start=user0[0]
    stop=headers[idx+1].start() if idx+1<len(headers) else len(dump_text)
    scope=dump_text[start.end():stop]
    rows=re.findall(r"(?m)^[ \t]*android\.permission\.CAMERA:[ \t]*granted=(true|false)\b([^\r\n]*)$",scope)
    require(len(rows)<=1,"Ambiguous camera permission states")
    if not rows:return "not-recorded",False
    return ("granted" if rows[0][0]=="true" else "denied"),"USER_SET" in rows[0][1]

def configure_camera_denial(declared):
    # AOSP 15's package shell offers revoke and set-permission-flags, not
    # check-permission. Record a denied runtime state even on a fresh install
    # whose unset default permission might not yet appear in dumpsys.
    require(shell("am","get-current-user")=="0","Unexpected emulator user")
    initial,_=camera_runtime_state0(shell("dumpsys","package",APP))
    print("SIGNED_MANUAL_CAMERA_INITIAL_STATE",("declared" if declared else "not-declared"),initial,flush=True)
    if declared:
        shell("pm","revoke","--user","0",APP,CAMERA_PERMISSION)
        # Test-only mark equivalent to a denial decision on this disposable
        # emulator. Never grant, never change another permission or package.
        shell("pm","set-permission-flags","--user","0",APP,CAMERA_PERMISSION,"user-set")
    verify_camera_denial(declared)
    print("SIGNED_MANUAL_CAMERA_NO_ACCESS_VERIFIED",
          ("explicit-denial-user-set" if declared else "not-declared-no-grant"),flush=True)

def verify_camera_denial(declared):
    state,user_set=camera_runtime_state0(shell("dumpsys","package",APP))
    if declared:
        require(state=="denied" and user_set,"Camera denial state not verified by PackageManager")
    else:
        require(state in ("not-recorded","denied"),"Undeclared camera permission unexpectedly granted")

def launch():
    offline()
    status=shell("am","start","-W","-n",ACT,timeout=45)
    require("Status: ok" in status,"signed launch failed")
    show(MANUAL)
    foreground()

def main():
    offline()
    require(not any(line.strip()=="package:"+APP for line in shell("pm","list","packages",APP).splitlines()),"application was not absent")
    # Exact package was verified by the preceding SDK step; no -r and no permission grants.
    install=adb("install","--no-streaming",APK_PATH,timeout=100).splitlines()
    require(bool(install) and install[-1].strip()=="Success" and not any("Failure" in l for l in install),"fresh installed APK failed")
    dump_text=shell("dumpsys","package",APP)
    require(re.search(r"\bversionCode=14\b",dump_text) and re.search(r"\bversionName=2\.5\.0\b",dump_text)
            and "primaryCpuAbi=arm64-v8a" in dump_text and "DEBUGGABLE" not in dump_text,"installed package identity/ABI mismatch")
    camera_declared=camera_declared_in_signed_manifest()
    configure_camera_denial(camera_declared)
    shell("cmd","locale","set-app-locales",APP,"--user","0","--locales","en")
    create_fixture()
    launch()
    show("Import Photo")
    show("Enable camera")
    print("SIGNED_MANUAL_FRESH_INSTALL_OFFLINE_REAL_LAUNCH",flush=True)
    for tab in ("Live Scan","Video Audit"):
        click(tab);show(LIMIT);foreground()
    print("SIGNED_MANUAL_LIVE_VIDEO_LIMITS",flush=True)
    click("History");show(HISTORY);history_visible(EMPTY)
    click("Snap & Verify");show(MANUAL)
    click("Import Photo")
    picker=re.compile(r"com(\.google)?\.android\.providers\.media(\.module)?:id/icon_thumbnail")
    def is_thumb(n):return picker.fullmatch(n.attrib.get("resource-id","")) is not None
    tree=wait_tree(lambda t:len([n for n in t.iter("node") if is_thumb(n)])==1,"Expected one synthetic Photo Picker thumbnail")
    click_node(tree,is_thumb,"synthetic photo picker thumbnail",permit_parent=False)
    show(MANUAL);show("Save Session")
    wait_tree(lambda t:marked(t,0),"Expected zero initial manual markers")
    points=screen_colors()
    for count,(x,y) in enumerate(points,1):
        offline();foreground();shell("input","tap",str(x),str(y))
        wait_tree(lambda t:marked(t,count),"Actual manual marker count did not reach "+str(count))
    print("SIGNED_MANUAL_REAL_PICKER_2_SCREEN_TAPS",flush=True)
    click("Save Session");show("Confirm manual count");show("2 Total Units")
    click("Cancel")
    wait_tree(lambda t:marked(t,2),"Cancel changed draft")
    click("History");show(HISTORY);history_visible(EMPTY)
    click("Snap & Verify");show("Save Session")
    wait_tree(lambda t:marked(t,2),"Draft not retained")
    click("Save Session");show("Confirm manual count");show("2 Total Units")
    click("Save")
    wait_tree(lambda t:not visible(t,"Confirm manual count") and visible(t,"History"),"Explicit save dialog did not finish")
    click("History");show(HISTORY)
    tree=history_visible(HISTORY_LABEL)
    require(sum(label(n,HISTORY_LABEL) for n in tree.iter("node"))==1 and visible(tree,"2 items") and visible(tree,"Local"),"Expected one local 2-item manual history session")
    print("SIGNED_MANUAL_EXPLICIT_SAVE_LOCAL_HISTORY",flush=True)
    shell("am","force-stop",APP)
    launch();click("History");show(HISTORY)
    tree=history_visible(HISTORY_LABEL)
    require(sum(label(n,HISTORY_LABEL) for n in tree.iter("node"))==1 and visible(tree,"2 items") and visible(tree,"Local"),"History did not survive cold reopen")
    click("Export / Share");show("Export & Share Inventory");show("PDF Audit Report");show("Annotated Proof Photo")
    shell("input","keyevent","4")
    show(HISTORY);offline();foreground()
    verify_camera_denial(camera_declared)
    print("SIGNED_MANUAL_COLD_HISTORY_EXPORT_MENU_NO_SHARE",flush=True)

if __name__ == "__main__":
    main()
