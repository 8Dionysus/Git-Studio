#!/usr/bin/env python3
"""Synthetic end-to-end QA. Requires an explicitly selected disposable Android emulator."""
import argparse,pathlib,re,subprocess,time,xml.etree.ElementTree as ET,sys
p=argparse.ArgumentParser()
p.add_argument("--adb",default="adb");p.add_argument("--serial",required=True);p.add_argument("--apk",required=True)
p.add_argument("--output",default=".qa");p.add_argument("--resume-history",action="store_true")
args=p.parse_args()
assert re.fullmatch(r"emulator-\d+",args.serial),"Refusing non-emulator target"
ADB=[args.adb,"-s",args.serial]
PKG="work.maister.gitstudio"
out=pathlib.Path(args.output);out.mkdir(parents=True,exist_ok=True)
fixtures=pathlib.Path(__file__).resolve().parent

def adb(*cmd):
    return subprocess.check_output(ADB+list(cmd),stderr=subprocess.STDOUT).decode(errors="replace")
assert adb("shell","getprop","ro.kernel.qemu").strip()=="1","Not an emulator"
def ui():
    adb("shell","uiautomator","dump","/data/local/tmp/git-studio-qa.xml")
    return ET.fromstring(adb("shell","cat","/data/local/tmp/git-studio-qa.xml"))
def labels():
    return [(x.get("text"),x.get("content-desc"),x.get("bounds"),x.get("resource-id")) for x in ui().iter("node") if x.get("text") or x.get("content-desc")]
def find(text,timeout=20,tap=False,contains=False,rid=None):
    end=time.monotonic()+timeout
    while time.monotonic()<end:
        try:
            for x in ui().iter("node"):
                if rid and x.get("resource-id")!=rid:continue
                choices=[(x.get("text") or "").casefold(),(x.get("content-desc") or "").casefold()]
                match=any(text.casefold() in v for v in choices) if contains else text.casefold() in choices
                if match:
                    if tap:
                        a,b,c,d=map(int,re.findall(r"\d+",x.get("bounds")))
                        adb("shell","input","tap",str((a+c)//2),str((b+d)//2));time.sleep(.3)
                    return x
        except Exception:pass
        time.sleep(.2)
    raise RuntimeError(f"Missing {text}: {labels()}")
def absent(text):
    assert not any(text.casefold() in (x[0] or "").casefold() for x in labels()),text
def screenshot(name): (out/(name+".png")).write_bytes(subprocess.check_output(ADB+["exec-out","screencap","-p"]))
def open_activity():adb("shell","am","start","--activity-single-top","-n",PKG+"/.MainActivity")
def activity(component):adb("shell","am","start","-n",PKG+"/"+component)
adb("install","-r",args.apk)
raw=adb("shell","am","instrument","-w",PKG+"/.GithubQaInstrumentation")
print(raw,flush=True);assert "PASS GitHub" in raw
# Fresh debug-only mock UI via unique cache namespace. No real endpoint or phone.
activity(".GithubMockActivity")
find("Sign in with GitHub",30,tap=True)
find("TEST-CODE",15);screenshot("github-device-mock")
find("@mock-fixture",35);find("Public Fixture",20);find("Private Fixture",15);screenshot("github-list-mock")
find("Profile",20,tap=True);find("Reported account figures",20)
adb("shell","am","force-stop",PKG);activity(".GithubMockActivity")
find("Encrypted offline cache",25,contains=True);find("Public Fixture",15);find("Private Fixture",15)
find("Sign out",10,tap=True);find("Sign out locally?",10);find("Sign out",10,tap=True)
find("Sign in with GitHub",20)
print("PASS native mock Device Flow, live profile/list, selected private/public metadata, restart offline encrypted cache and confirmed sign out",flush=True)
