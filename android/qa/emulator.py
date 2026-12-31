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
def choose(name,first=False):
    find("Import snapshot" if first else "Import a newer snapshot",15,tap=True)
    try:find(name,5,tap=True,rid="android:id/title");return
    except Exception:pass
    # Document roots and actual item title resource IDs, not type-filter chips.
    find("Show roots",10,tap=True)
    for title in ["Android SDK built for x86_64","Internal storage","Phone"]:
        try:find(title,3,tap=True,rid="android:id/title");break
        except Exception:continue
    else:raise RuntimeError("No internal storage root")
    try:find(name,3,tap=True,rid="android:id/title");return
    except Exception:pass
    find("Documents",10,tap=True,rid="android:id/title")
    find("GitStudioQA",10,tap=True,rid="android:id/title")
    find(name,10,tap=True,rid="android:id/title")

def verify_history():
    for _ in range(3):
        find("Snapshots",tap=True)
        try:find("Active",5);break
        except RuntimeError:pass
    else:raise RuntimeError("Could not open history screen")
    # History cards expose full hashes; scroll to the older snapshot's action.
    for _ in range(5):
        try:find("Open snapshot",3,tap=True);break
        except RuntimeError:adb("shell","input","swipe","500","1500","500","620","350")
    else:raise RuntimeError("Could not open older snapshot")
    find("Sample Studio",25);absent("Sample Studio Updated")
    screenshot("history-reopened")
    paths=adb("shell","run-as",PKG,"ls","no_backup/git-studio-v1/snapshots").strip().splitlines()
    assert len(paths)==2 and all(re.fullmatch(r"[a-f0-9]{64}\.json",x) for x in paths),paths
    print("PASS actual offline history selection and exactly two valid immutable cache blobs, malformed input not retained",flush=True)

if args.resume_history:
    open_activity();find("Sample Studio Updated",35);time.sleep(2);verify_history();sys.exit(0)

adb("install","-r",args.apk)
# Destructive reset applies ONLY to the explicit disposable emulator's synthetic app.
adb("shell","pm","clear",PKG)
instrument=adb("shell","am","instrument","-w",PKG+"/.SnapshotQaInstrumentation")
print(instrument,flush=True);assert "PASS:" in instrument
adb("shell","mkdir","-p","/sdcard/Documents/GitStudioQA")
for src,name in [("studio-multi-v1.json","Studio-01.json"),("studio-update-v1.json","Studio-02.json"),("studio-malformed.json","Studio-broken.json")]:
    adb("push",str(fixtures/src),"/sdcard/Documents/GitStudioQA/"+name)
open_activity();find("No snapshot yet",25)
choose("Studio-01.json",first=True)
find("Sample Studio",25);find("Alpha Notes");find("Beta Toolkit")
screenshot("repositories")
find("Find a repository",tap=True)
# Search field may be focusable by placeholder; tap explicitly then type.
find("Find a repository",tap=True)
adb("shell","input","text","Beta")
find("Beta Toolkit",15);absent("Alpha Notes")
find("Close",tap=True)
try:find("Close",2,tap=True)
except Exception:pass
find("Local",tap=True);find("Alpha Notes",15);absent("Beta Toolkit")
find("All",tap=True)
find("Sort",tap=True);find("Name",tap=True)
find("Alpha Notes",15)
names=[x[0] for x in labels() if x[0] in ("Alpha Notes","Beta Toolkit","Sample Studio")]
assert names==["Alpha Notes","Beta Toolkit","Sample Studio"],names
find("Sample Studio",tap=True)
find("Snapshot coverage",15)
find("Releases",tap=True);find("First offline backup",15)
find("Show assets",contains=True,tap=True);find("sample.tar.gz",15)
screenshot("releases")
find("Refs",tap=True);find("refs/heads/main",15);find("refs/tags/v0.2.0",15)
find("Backups",tap=True);find("Git bundle receipt",15);find("Remote identity not verified",15)
screenshot("backup")
find("Back",tap=True)
find("Profile",tap=True);find("@fixture-developer",15);find("Captured repository aggregate",15)
find("Snapshots",tap=True);find("Active",15)
choose("Studio-02.json")
find("Sample Studio Updated",25)
choose("Studio-broken.json")
find("Import failed",20,contains=True);find("Sample Studio Updated",15)
adb("shell","am","force-stop",PKG);open_activity()
find("Sample Studio Updated",25)
print("PASS actual SAF import, repo search/sort, release/asset/refs/backup/profile details, update, malformed prior preservation, process restart",flush=True)
verify_history()
