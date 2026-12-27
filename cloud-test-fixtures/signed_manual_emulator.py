#!/usr/bin/env python3
"""Minimal real signed-APK launch and no-model functional-limit test.
No permission-state parsing, grant/revoke, user data, photo or share operation.
"""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ADB,SERIAL,APK=sys.argv[1:]
APP="com.shelfpulse.ai"
ACT=APP+"/.ui.MainActivity"
MANUAL="Manual photo review • No AI"
IMPORT="Import Photo"
LIMIT="This interim build has no AI model. Live Scan and Video Audit are unavailable. Use manual photo review."
CONTROLLER={"com.google.android.permissioncontroller","com.android.permissioncontroller"}
UIDUMP="/sdcard/signed-manual-limits.xml"

def require(ok,reason):
    if not ok:raise AssertionError(reason)

def adb(*args,binary=False,timeout=30):
    p=subprocess.run([ADB,"-s",SERIAL,*args],stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=timeout)
    require(p.returncode==0,"adb "+args[0]+" failed")
    return p.stdout if binary else p.stdout.decode("utf-8","replace").strip()

def shell(*args,timeout=30):
    return adb("shell",*args,timeout=timeout)

def offline():
    require(shell("settings","get","global","airplane_mode_on")=="1","airplane mode absent")
    require(shell("settings","get","global","mobile_data")=="0","mobile data enabled")
    require("Wifi is disabled" in shell("cmd","wifi","status"),"Wi-Fi enabled")

def tree():
    # Delete only this harness's synthetic UI dump path, never application data.
    shell("rm","-f",UIDUMP)
    result=shell("uiautomator","dump",UIDUMP,timeout=25)
    require("dumped to:" in result.lower() and UIDUMP in result,"UI dump unavailable")
    raw=adb("exec-out","cat",UIDUMP,binary=True)
    require(0<len(raw)<=2_000_000 and b"<!DOCTYPE" not in raw,"invalid UI tree")
    return ET.fromstring(raw)

def label(node,value,pkg=APP):
    return node.attrib.get("package")==pkg and value in (node.attrib.get("text"),node.attrib.get("content-desc"))

def visible(t,value,pkg=APP):
    return any(label(n,value,pkg) for n in t.iter("node"))

def foreground(t,value):
    require(visible(t,value),"expected app-package UI not visible")
    require(bool(shell("pidof",APP)),"signed app process absent")
    activity=shell("dumpsys","activity","activities")
    lines=[l for l in activity.splitlines() if "topResumedActivity" in l or "mResumedActivity" in l or "ResumedActivity:" in l]
    active=any(re.search(r"\b"+re.escape(APP)+r"/",l) for l in lines)
    if not active:
        focus=[l for l in shell("dumpsys","window").splitlines() if "mCurrentFocus=" in l]
        active=any(re.search(r"\b"+re.escape(APP)+r"/",l) for l in focus)
    require(active,"signed app not resumed/focused")
    offline()

def click(t,predicate,reason):
    parent={c:n for n in t.iter("node") for c in n if c.tag=="node"}
    points=set()
    for n in t.iter("node"):
        if not predicate(n):continue
        q=n
        while q is not None and q.attrib.get("clickable")!="true":q=parent.get(q)
        if q is None or q.attrib.get("enabled")!="true":continue
        m=re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",q.attrib.get("bounds",""))
        if not m:continue
        a,b,c,d=map(int,m.groups())
        require(0<=a<c<=480 and 0<=b<d<=960,"control outside checked viewport")
        points.add(((a+c)//2,(b+d)//2))
    require(len(points)==1,"ambiguous visible control: "+reason)
    offline()
    x,y=next(iter(points));shell("input","tap",str(x),str(y))

def observed_deny_button(t):
    # Only a visible, app-specific system permission prompt may be denied.
    nodes=[n for n in t.iter("node") if n.attrib.get("package") in CONTROLLER]
    text=" ".join(n.attrib.get("text","")+" "+n.attrib.get("content-desc","") for n in nodes)
    if "ShelfPulse AI" not in text or not re.search(r"camera|pictures|record video",text,re.I):
        return False
    return any(n.attrib.get("text","").replace("’","'").casefold()=="don't allow" for n in nodes)

def wait_state(value,allow_visible_deny=False,seconds=45):
    until=time.monotonic()+seconds;denied_once=False;last="no matching app UI"
    while time.monotonic()<until:
        try:
            t=tree()
        except (subprocess.TimeoutExpired,ET.ParseError,AssertionError) as e:
            last=type(e).__name__
            time.sleep(0.5);continue
        if visible(t,value):
            foreground(t,value);return t
        if allow_visible_deny and not denied_once and observed_deny_button(t):
            click(t,lambda n:n.attrib.get("package") in CONTROLLER and n.attrib.get("text","").replace("’","'").casefold()=="don't allow",
                  "app-specific system permission Don't allow")
            denied_once=True
            print("SIGNED_MANUAL_MINIMAL_VISIBLE_PERMISSION_DIALOG_DENIED",flush=True)
        time.sleep(0.5)
    raise AssertionError("Expected visible "+value+" ("+last+")")

def main():
    offline()
    require(not any(l.strip()=="package:"+APP for l in shell("pm","list","packages",APP).splitlines()),"application was not absent")
    result=adb("install","--no-streaming",APK,timeout=100).splitlines()
    require(result and result[-1].strip()=="Success" and not any("Failure" in l for l in result),"literal signed install unsuccessful")
    package_dump=shell("dumpsys","package",APP)
    require(re.search(r"\bversionCode=14\b",package_dump) and re.search(r"\bversionName=2\.5\.0\b",package_dump)
            and "primaryCpuAbi=arm64-v8a" in package_dump and "DEBUGGABLE" not in package_dump,"installed identity/ABI mismatch")
    # No CAMERA grant parsing or mutation. Fresh install did not request -g.
    # Launch the release binary now, not a debug/instrumentation replacement.
    result=shell("am","start","-W","-n",ACT,timeout=45)
    require("Status: ok" in result,"signed launch failed")
    t=wait_state(MANUAL,allow_visible_deny=True)
    require(visible(t,IMPORT),"manual import control not visible")
    print("SIGNED_MANUAL_MINIMAL_FRESH_LAUNCH_NO_AI",flush=True)
    for tab,marker in (("Live Scan","LIVE"),("Video Audit","VIDEO")):
        # exact visible app control; never navigate an arbitrary app or share.
        click(t,lambda n:label(n,tab),tab)
        t=wait_state(LIMIT)
        print("SIGNED_MANUAL_MINIMAL_"+marker+"_UNAVAILABLE",flush=True)
    click(t,lambda n:label(n,"Snap & Verify"),"Snap & Verify")
    t=wait_state(MANUAL);require(visible(t,IMPORT),"return manual import control unavailable")
    print("SIGNED_MANUAL_MINIMAL_RETURN_MANUAL_NO_AI",flush=True)
    # No synthetic photo upload, save, export or external sharing in this test.
    # Earlier source-level tests independently cover those richer paths.

if __name__=="__main__":main()
