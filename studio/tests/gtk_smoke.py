"""Run the real GTK entry point against synthetic state, under a private Broadway display."""
import json, os, pathlib, runpy, subprocess, sys, tempfile, time
import gi
gi.require_version("Gtk", "4.0")
from gi.repository import Gtk, GLib

gtk = pathlib.Path(sys.argv[1]).resolve()
core = pathlib.Path(sys.argv[2]).resolve()
assert os.environ.get("GDK_BACKEND") == "broadway", "use a private Broadway display"
os.environ["GIT_STUDIO_CORE"] = str(core)
ctx = GLib.MainContext.default()

def wait(pred):
    deadline = time.monotonic() + 10
    while not pred():
        while ctx.pending():
            ctx.iteration(False)
        if time.monotonic() >= deadline:
            raise AssertionError("GTK callback timeout")
        time.sleep(.01)

def execute(*args):
    return json.loads(subprocess.check_output([str(core), *map(str,args)]))

def git(repo,*args):
    subprocess.run(["git","-C",str(repo),*args],check=True,capture_output=True)

def widgets(box):
    cur=box.get_first_child()
    while cur:
        yield cur
        yield from widgets(cur)
        cur=cur.get_next_sibling()

with tempfile.TemporaryDirectory() as tmp:
    root=pathlib.Path(tmp)
    os.environ["GIT_STUDIO_STATE"]=str(root/"state")
    source=root/"repo";source.mkdir()
    git(source,"init","-b","main")
    git(source,"config","user.name","Fixture")
    git(source,"config","user.email","fixture@example.invalid")
    (source/"file").write_text("fixture")
    git(source,"add","file");git(source,"commit","-m","fixture")
    store=root/"backups"
    created=execute("backup-create",source,store)
    module=runpy.run_path(str(gtk),run_name="GitStudioSmoke")
    app=module["App"]()
    assert app.register(None)
    window=module["Window"](app)
    window.present()
    wait(lambda:not window.busy)
    window.backup_store=str(store);window.switch("backups")
    wait(lambda:not window.busy and window.lst.get_row_at_index(0) is not None)
    window.lst.select_row(window.lst.get_row_at_index(0))
    buttons=[w for w in widgets(window.detail) if isinstance(w,Gtk.Button)]
    next(w for w in buttons if w.get_label()=="Проверить целостность").emit("clicked")
    wait(lambda:not window.busy and "пробное восстановление и fsck" in window.status.get_label())
    assert len(list(store.iterdir()))==1
    # Opt-in button forwards include_ci=True and never downloads on selection.
    seen=[]
    window.create_github_archive=lambda r,bundle=None,include_ci=False:seen.append((r["locator"],include_ci))
    window.source="github"
    row=Gtk.ListBoxRow();row.entry={"name":"fixture","locator":"fixture/repo","source":"github","private":False}
    window.selected(None,row)
    next(w for w in widgets(window.detail) if isinstance(w,Gtk.Button) and w.get_label()=="Архив GitHub + метаданные CI…").emit("clicked")
    assert seen==[("fixture/repo",True)]
    window.destroy()
    print("GTK Broadway smoke PASS: actual backup-list → details → verify button invokes CLI restore/fsck; CI opt-in button dispatches no network.")
