"""End-to-end local-only bundle backup/restore. Synthetic repos exclusively."""
import json,os,pathlib,subprocess,tempfile,sys,hashlib,time,statistics
exe=pathlib.Path(sys.argv[1]).resolve()
def run(*args):return json.loads(subprocess.check_output([str(exe),*map(str,args)]))
def fail(*args):assert subprocess.run([str(exe),*map(str,args)],capture_output=True).returncode!=0
def git(repo,*args):return subprocess.check_output(["git","-C",str(repo),*args],stderr=subprocess.DEVNULL).decode().strip()
def h(p):return hashlib.sha256(p.read_bytes()).hexdigest()
with tempfile.TemporaryDirectory() as td:
 root=pathlib.Path(td);os.environ["GIT_STUDIO_STATE"]=str(root/"state")
 src=root/"source";src.mkdir();git(src,"init","-b","main");git(src,"config","user.name","Test");git(src,"config","user.email","test@example.invalid")
 data=src/"file";data.write_text("committed");git(src,"add","file");git(src,"commit","-m","initial");git(src,"tag","-a","v1","-m","version one")
 git(src,"switch","-c","feature");data.write_text("feature");git(src,"commit","-am","feature");git(src,"switch","main")
 git(src,"update-ref","refs/remotes/test/feature","refs/heads/feature");git(src,"symbolic-ref","refs/remotes/test/HEAD","refs/remotes/test/feature");git(src,"notes","add","-m","note","HEAD")
 data.write_text("dirty working tree");(src/"untracked").write_text("private scratch")
 before=git(src,"for-each-ref","--format=%(objectname) %(refname) %(symref)");idx=h(src/".git/index");head=git(src,"symbolic-ref","HEAD")
 run("refresh","local",str(src));meta=run("snapshot","local")
 store=root/"backups"
 created=run("backup-create",src,store);snap=pathlib.Path(created["snapshot"]);assert created["status"]=="created"
 assert created["verification"]["isolated_restore"] and created["verification"]["git_fsck"]
 assert "external Git LFS objects" in created["coverage"]["excluded"]
 assert created["dirty_evidence"]["tracked_changed"]==1 and created["dirty_evidence"]["untracked_groups"]==1
 assert created["offline_metadata"]["metadata_snapshot_digest"]==meta["hash"]
 unchanged=run("backup-create",src,store);assert unchanged["status"]=="unchanged" and unchanged["verification"]["bundle_hash"] and not unchanged["verification"]["isolated_restore"]
 assert len(run("backup-list",store))==1
 verified=run("backup-verify",snap);assert verified["refs_count"]==6 and verified["verification"]["git_fsck"]
 dest=root/"restored.git";assert run("backup-restore",snap,dest)["kind"]=="bare-mirror"
 assert git(dest,"for-each-ref","--format=%(objectname) %(refname) %(symref)")==before
 assert git(dest,"symbolic-ref","HEAD")==head and git(dest,"show","HEAD:file")=="committed"
 assert not (dest/"untracked").exists();assert git(dest,"remote")==""
 assert git(src,"for-each-ref","--format=%(objectname) %(refname) %(symref)")==before and h(src/".git/index")==idx and data.read_text()=="dirty working tree"
 fail("backup-restore",snap,dest);fail("backup-create",src,src/"forbidden");assert not (src/"forbidden").exists()
 fail("backup-restore",snap,src/"forbidden");assert not (src/"forbidden").exists()
 # New ref state produces a new independently restorable full bundle.
 git(src,"tag","v2");new=run("backup-create",src,store);assert new["status"]=="created" and new["state_digest"]!=created["state_digest"] and len(run("backup-list",store))==2
 # Detached HEAD state is preserved.
 git(src,"restore","file");git(src,"switch","--detach","feature");data.write_text("detached-only commit");git(src,"commit","-am","detached fixture");assert git(src,"for-each-ref","--contains","HEAD")==""
 det=run("backup-create",src,store);dst=root/"detached.git";run("backup-restore",det["snapshot"],dst);assert git(dst,"rev-parse","HEAD")==git(src,"rev-parse","HEAD")
 assert subprocess.run(["git","-C",str(dst),"symbolic-ref","-q","HEAD"],capture_output=True).returncode==1
 assert git(dst,"show","HEAD:file")=="detached-only commit"
 # Corrupt only synthetic bundle; verification and restore must refuse.
 b=snap/"repository.bundle";v=bytearray(b.read_bytes());v[-1]^=1;b.write_bytes(v)
 fail("backup-verify",snap);fail("backup-restore",snap,root/"bad.git");assert not (root/"bad.git").exists()
 # Cache/no-change benchmark using the untouched new snapshot state.
 times=[]
 for i in range(20):
  t=time.perf_counter_ns();assert run("backup-create",src,store)["status"]=="unchanged";times.append((time.perf_counter_ns()-t)/1e6)
 times.sort();print(f"PASS refs/HEAD/notes/symbolic refs, dirty counts, metadata link, versioning, detached HEAD, integrity, no clobber/source writes; unchanged 20 runs p50={statistics.median(times):.2f}ms p95={times[18]:.2f}ms")
