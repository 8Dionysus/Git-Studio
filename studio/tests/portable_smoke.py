"""Synthetic cache projection; deliberately includes private raw extras to reject."""
import os,pathlib,tempfile,subprocess,sqlite3,json,sys
exe=str(pathlib.Path(sys.argv[1]).resolve())
with tempfile.TemporaryDirectory() as td:
 t=pathlib.Path(td);state=t/"state";(state/"cache").mkdir(parents=True);os.environ["GIT_STUDIO_STATE"]=str(state)
 c=sqlite3.connect(state/"cache/metadata.sqlite");c.execute("CREATE TABLE documents(key TEXT PRIMARY KEY,payload TEXT NOT NULL)")
 def save(key,d):c.execute("INSERT INTO documents VALUES (?,?)",(key,json.dumps({"schema":1,"provider":"github","fetched_at":1,"data":d})))
 save("github",[{"name":"sample","locator":"fixture/sample","private":False,"description":"public fixture","branch":"main","language":"Rust","url":"DO_NOT_COPY_RAW_SECRET"},{"name":"hidden","locator":"fixture/hidden","private":True}])
 save("releases:fixture/sample",[{"tag":"v1","name":"Version 1","body":"DO_NOT_COPY_RAW_SECRET","assets":[{"name":"fixture.tar","size":123,"downloads":1,"url":"DO_NOT_COPY_RAW_SECRET"}]}])
 save("profile",{"login":"fixture","public_repos":2,"followers":3,"following":4,"bio":"DO_NOT_COPY_RAW_SECRET","email":"DO_NOT_COPY_RAW_SECRET"});c.commit();c.close()
 out=t/"export.json"
 result=subprocess.check_output([exe,"export-portable","fixture/sample",str(out),"--profile"])
 d=json.loads(out.read_text());assert d["schema"]=="git-studio.portable/1" and d["profile"]["login"]=="fixture";r=d["repositories"][0]
 assert r["id"]=="github:fixture/sample" and r["source"]=="github" and r["coverage"]["releases"]=="cached"
 assert len(r["releases"])==1 and r["backup"]["git_bundle"] is None
 assert "DO_NOT_COPY_RAW_SECRET" not in out.read_text() and str(t) not in out.read_text()
 old=out.read_bytes();assert subprocess.run([exe,"export-portable","fixture/sample",str(out)],capture_output=True).returncode!=0;assert old==out.read_bytes()
 hidden=t/"hidden.json";assert subprocess.run([exe,"export-portable","fixture/hidden",str(hidden)],capture_output=True).returncode!=0 and not hidden.exists()
 assert out.stat().st_mode & 0o077==0
 print("portable synthetic projection: PASS selected metadata/profile, raw secret extras omitted, no-clobber, private default refusal, mode 0600")
