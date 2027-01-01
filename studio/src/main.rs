mod portable;
mod github_archive;
mod backup;
mod remote_backup;
use anyhow::{anyhow,bail,Context,Result};
use serde::{Deserialize,Serialize};
use serde_json::{json,Value};
use std::{collections::BTreeSet,env,fs,path::{Path,PathBuf},process::Command,time::{SystemTime,UNIX_EPOCH,Instant}};
use std::os::unix::fs::{DirBuilderExt,OpenOptionsExt,PermissionsExt};
use rusqlite::{params,Connection,OptionalExtension};

#[derive(Debug,Serialize,Deserialize,Clone)]
struct Repo { name:String, source:String, locator:String, description:Option<String>, branch:Option<String>, updated:Option<String>, language:Option<String>, private:Option<bool>, stars:Option<u64>, archived:Option<bool> }
#[derive(Debug,Serialize,Deserialize)]
struct Document { schema:u8, provider:String, fetched_at:u64, data:Value }
fn now()->u64 {SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs()}
fn doc(provider:&str,data:Value)->Document {Document{schema:1,provider:provider.into(),fetched_at:now(),data}}
fn call(binary:&str,args:&[&str])->Result<String>{
    let output=Command::new("timeout").arg("45").arg(binary).args(args).env("GH_PROMPT_DISABLED","1").env("GIT_TERMINAL_PROMPT","0").output().context("could not start read-only provider")?;
    if !output.status.success(){bail!("{} provider failed (exit {:?}); saved data is unchanged",binary,output.status.code())}
    String::from_utf8(output.stdout).context("provider returned invalid UTF-8")
}
fn local_git(p:&Path,args:&[&str])->Option<String>{
    let output=Command::new("timeout").arg("5").arg("git").arg("--no-optional-locks").arg("-C").arg(p).args(args).env("GIT_OPTIONAL_LOCKS","0").output().ok()?;
    if output.status.success(){Some(String::from_utf8_lossy(&output.stdout).trim().to_string())}else{None}
}
fn scan(p:&Path,depth:u8,seen:&mut BTreeSet<PathBuf>,repos:&mut Vec<Repo>)->Result<()>{
    if repos.len()>=1000 || depth>4{return Ok(())}
    let canonical=p.canonicalize()?;
    if !seen.insert(canonical.clone()){return Ok(())}
    if canonical.join(".git").exists(){
        if local_git(&canonical,&["rev-parse","--show-toplevel"]).is_some(){
            repos.push(Repo{name:canonical.file_name().unwrap_or_default().to_string_lossy().into(),source:"local".into(),locator:canonical.to_string_lossy().into(),description:None,branch:local_git(&canonical,&["branch","--show-current"]).filter(|s|!s.is_empty()),updated:local_git(&canonical,&["log","-1","--format=%cI"]),language:None,private:None,stars:None,archived:None});
        }
        return Ok(())
    }
    if depth==4{return Ok(())}
    let mut entries:Vec<_>=fs::read_dir(&canonical)?.filter_map(Result::ok).collect();entries.sort_by_key(|e|e.file_name());
    for e in entries{let name=e.file_name();if name.to_string_lossy().starts_with('.')||matches!(name.to_str(),Some("node_modules"|"target"|"build"|"vendor"|"release-assets")){continue}
        if e.file_type().map(|t|t.is_dir()&&!t.is_symlink()).unwrap_or(false){let _=scan(&e.path(),depth+1,seen,repos);}
    }
    Ok(())
}
trait Provider {
    fn name(&self)->&'static str;
    fn repos(&self)->Result<Vec<Repo>>;
    fn profile(&self)->Result<Value>{bail!("profile unavailable for this provider")}
    fn releases(&self,_repo:&str)->Result<Value>{bail!("releases unavailable for this provider")}
}
struct Local(Vec<PathBuf>);
impl Provider for Local{
    fn name(&self)->&'static str{"local"}
    fn repos(&self)->Result<Vec<Repo>>{let mut seen=BTreeSet::new();let mut repos=vec![];for root in &self.0{scan(root,0,&mut seen,&mut repos)?}repos.sort_by_key(|r|r.name.to_lowercase());Ok(repos)}
}
struct Github;
fn gh(endpoint:&str,paged:bool)->Result<Value>{
    let args=if paged{vec!["api","--method","GET","--paginate","--slurp",endpoint]}else{vec!["api","--method","GET",endpoint]};
    let v:Value=serde_json::from_str(&call("gh",&args)?)?;
    if paged{let pages=v.as_array().context("expected page array")?;let mut out=vec![];for page in pages{out.extend(page.as_array().context("expected array page")?.iter().cloned())}Ok(json!(out))}else{Ok(v)}
}
fn field(v:&Value,k:&str)->Option<String>{v.get(k)?.as_str().map(str::to_string)}
fn slug(s:&str)->bool{let mut parts=s.split('/');let valid=|p:&str|!p.is_empty()&&p!="."&&p!=".."&&p.len()<=100&&p.bytes().all(|c|c.is_ascii_alphanumeric()||b"-_.".contains(&c));matches!((parts.next(),parts.next(),parts.next()),(Some(a),Some(b),None) if valid(a)&&valid(b))}
impl Provider for Github{
    fn name(&self)->&'static str{"github"}
    fn repos(&self)->Result<Vec<Repo>>{
        let data=gh("user/repos?affiliation=owner&per_page=100",true)?;
        let repos=data.as_array().context("invalid GitHub repository result")?.iter().map(|r|Ok(Repo{name:field(r,"name").context("no name")?,source:"github".into(),locator:field(r,"full_name").context("no locator")?,description:field(r,"description"),branch:field(r,"default_branch"),updated:field(r,"updated_at"),language:field(r,"language"),private:r["private"].as_bool(),stars:r["stargazers_count"].as_u64(),archived:r["archived"].as_bool()})).collect::<Result<_>>()?;
        Ok(repos)
    }
    fn profile(&self)->Result<Value>{let v=gh("user",false)?;Ok(json!({"login":v["login"],"name":v["name"],"bio":v["bio"],"public_repos":v["public_repos"],"followers":v["followers"],"following":v["following"]}))}
    fn releases(&self,repo:&str)->Result<Value>{if !slug(repo){bail!("invalid owner/repository")}let v=gh(&format!("repos/{repo}/releases?per_page=100"),true)?;Ok(json!(v.as_array().context("invalid release result")?.iter().map(|r|json!({"tag":r["tag_name"],"name":r["name"],"published":r["published_at"],"draft":r["draft"],"prerelease":r["prerelease"],"body":r["body"],"assets":r["assets"].as_array().map(|a|a.iter().map(|x|json!({"name":x["name"],"size":x["size"],"downloads":x["download_count"]})).collect::<Vec<_>>())})).collect::<Vec<_>>()))}
}
fn mkdir_private(path:&Path)->Result<()>{fs::DirBuilder::new().recursive(true).mode(0o700).create(path)?;if fs::symlink_metadata(path)?.file_type().is_symlink(){bail!("state directory must not be a symlink")}fs::set_permissions(path,fs::Permissions::from_mode(0o700))?;Ok(())}
fn state()->PathBuf{env::var_os("GIT_STUDIO_STATE").map(PathBuf::from).unwrap_or_else(||env::var_os("XDG_DATA_HOME").map(PathBuf::from).unwrap_or_else(||PathBuf::from(env::var_os("HOME").unwrap_or_default()).join(".local/share")).join("git-studio"))}
fn db(base:&Path)->Result<Connection>{mkdir_private(base)?;let d=base.join("cache");mkdir_private(&d)?;let p=d.join("metadata.sqlite");if !p.exists(){fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&p)?;}if fs::symlink_metadata(&p)?.file_type().is_symlink(){bail!("cache file must not be a symlink")}let conn=Connection::open(&p)?;conn.busy_timeout(std::time::Duration::from_secs(3))?;conn.execute_batch("PRAGMA journal_mode=DELETE; CREATE TABLE IF NOT EXISTS documents (key TEXT PRIMARY KEY, payload TEXT NOT NULL);")?;Ok(conn)}
fn save(base:&Path,key:&str,d:&Document)->Result<()>{db(base)?.execute("INSERT INTO documents VALUES (?1,?2) ON CONFLICT(key) DO UPDATE SET payload=excluded.payload",params![key,serde_json::to_string(d)?])?;Ok(())}
fn load(base:&Path,key:&str)->Result<Option<Document>>{if !base.join("cache/metadata.sqlite").exists(){return Ok(None)}let value:Option<String>=db(base)?.query_row("SELECT payload FROM documents WHERE key=?1",params![key],|r|r.get(0)).optional()?;value.map(|s|serde_json::from_str(&s).map_err(Into::into)).transpose()}
fn snapshot(base:&Path,key:&str)->Result<Value>{
    let d=load(base,key)?.context("no saved document")?;let bytes=serde_json::to_vec_pretty(&d)?;
    let digest=blake3::hash(&bytes).to_hex().to_string();let dest=base.join("snapshots");mkdir_private(&dest)?;let p=dest.join(format!("{digest}.json"));
    use std::io::Write;match fs::OpenOptions::new().create_new(true).write(true).mode(0o600).open(&p){Ok(mut f)=>{f.write_all(&bytes)?;f.sync_all()?},Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists=>{if fs::read(&p)?!=bytes{bail!("snapshot integrity mismatch")}},Err(e)=>return Err(e.into())}
    Ok(json!({"kind":"metadata-only","hash":digest,"path":p,"fetched_at":d.fetched_at}))
}
fn backup_metadata(base:&Path,repo:&Path)->Option<Value>{
 let canonical=repo.canonicalize().ok()?;
 let d=load(base,"local").ok().flatten()?;
 let found=d.data.as_array()?.iter().find(|r|Path::new(r["locator"].as_str().unwrap_or("")).canonicalize().ok().as_ref()==Some(&canonical))?;
 let cache_hash=blake3::hash(&serde_json::to_vec_pretty(&d).ok()?).to_hex().to_string();
 let snapshot_path=base.join("snapshots").join(format!("{cache_hash}.json"));
 let existing=fs::read(&snapshot_path).ok().is_some_and(|v|blake3::hash(&v).to_hex().as_str()==cache_hash);
 Some(json!({"cache_document_digest":cache_hash,"metadata_snapshot_digest":if existing{Some(cache_hash)}else{None},"fetched_at":d.fetched_at,"selected_repo_digest":blake3::hash(&serde_json::to_vec(found).ok()?).to_hex().to_string(),"branch":found["branch"],"updated":found["updated"]}))
}
fn main()->Result<()>{
    let mut a:Vec<String>=env::args().skip(1).collect();let no_cache=a.iter().any(|x|x=="--no-cache");a.retain(|x|x!="--no-cache");let base=state();
    let metrics=abyss_metrics::Metrics::default();let start=Instant::now();
    let output=match a.first().map(String::as_str){
        Some("export-portable")=>{let slug=a.get(1).context("export-portable OWNER/REPO NEW_FILE")?;let dest=Path::new(a.get(2).context("export-portable OWNER/REPO NEW_FILE")?);let option=|k|a.iter().position(|x|x==k).and_then(|i|a.get(i+1)).map(Path::new);portable::export(&base,slug,dest,a.iter().any(|x|x=="--profile"),a.iter().any(|x|x=="--allow-private"),option("--archive"),option("--bundle"))?},
        Some("github-backup")=>{let slug=a.get(1).context("github-backup OWNER/REPO PRIVATE_BUNDLE_STORE PRIVATE_METADATA_STORE")?;let bundle=Path::new(a.get(2).context("missing private bundle store")?);let metadata=Path::new(a.get(3).context("missing private metadata store")?);if a[4..].iter().any(|x|!matches!(x.as_str(),"--allow-private"|"--include-ci")){bail!("unknown github-backup option")}remote_backup::capture(slug,bundle,metadata,a.iter().any(|x|x=="--allow-private"),a.iter().any(|x|x=="--include-ci"))?},
        Some("github-archive")=>{let slug=a.get(1).context("github-archive OWNER/REPO PRIVATE_STORE")?;let store=Path::new(a.get(2).context("github-archive OWNER/REPO PRIVATE_STORE")?);let bundle=a.iter().position(|x|x=="--bundle").and_then(|i|a.get(i+1)).map(Path::new);github_archive::create(slug,store,a.iter().any(|x|x=="--allow-private"),bundle,a.iter().any(|x|x=="--include-ci"))?},
        Some("github-archive-list")=>github_archive::list(Path::new(a.get(1).context("github-archive-list PRIVATE_STORE")?))?,
        Some("github-archive-inspect")=>github_archive::inspect(Path::new(a.get(1).context("github-archive-inspect SNAPSHOT --keys|KEY")?),a.get(2).context("github-archive-inspect SNAPSHOT --keys|KEY")?)?,
        Some("github-archive-verify")=>github_archive::verify(Path::new(a.get(1).context("github-archive-verify SNAPSHOT")?))?,
        Some("backup-create")=>{let repo=Path::new(a.get(1).context("backup-create REPO PRIVATE_STORE")?);backup::create(repo,Path::new(a.get(2).context("backup-create REPO PRIVATE_STORE")?),backup_metadata(&base,repo))?},
        Some("backup-list")=>backup::list(Path::new(a.get(1).context("backup-list PRIVATE_STORE")?))?,
        Some("backup-verify")=>backup::verify(Path::new(a.get(1).context("backup-verify SNAPSHOT")?))?,
        Some("backup-restore")=>backup::restore(Path::new(a.get(1).context("backup-restore SNAPSHOT NEW_DEST")?),Path::new(a.get(2).context("backup-restore SNAPSHOT NEW_DEST")?))?,
        Some("cached")=>{let k=a.get(1).context("cached KEY")?;let r=load(&base,k)?;metrics.cache(r.is_some());json!(r)},
        Some("snapshot")=>snapshot(&base,a.get(1).context("snapshot KEY")?)?,
        Some("metrics")=>json!(metrics.snapshot(Path::new("/"))),
        Some("refresh")=>{
            let source=a.get(1).context("refresh local ROOT... | github | profile | releases OWNER/REPO")?;
            let (key,d)=match source.as_str(){
                "local"=>{if a.len()<3{bail!("supply one or more local roots")}let p=Local(a[2..].iter().map(PathBuf::from).collect());("local".to_string(),doc(p.name(),json!(p.repos()?)))},
                "github"=>{let p=Github;("github".into(),doc(p.name(),json!(p.repos()?)))},
                "profile"=>{let p=Github;("profile".into(),doc(p.name(),p.profile()?))},
                "releases"=>{let p=Github;let repo=a.get(2).context("supply owner/repository")?;(format!("releases:{repo}"),doc(p.name(),p.releases(repo)?))},
                _=>bail!("unknown provider")
            };
            if !no_cache{save(&base,&key,&d)?}json!(d)
        },
        Some("self-test")=>{if !slug("owner/repo")||slug("../repo")||slug("owner/repo?")||slug("a/b/c"){bail!("bad slug validation")}json!({"ok":true})},
        _=>return Err(anyhow!("Git Studio 0.3.3 — github-backup OWNER/REPO PRIVATE_BUNDLE_STORE PRIVATE_METADATA_STORE [--allow-private] [--include-ci] | github-archive OWNER/REPO PRIVATE_STORE [--allow-private] [--bundle SNAPSHOT] [--include-ci] | github-archive-list STORE | github-archive-verify SNAPSHOT | backup-create REPO PRIVATE_STORE | backup-list PRIVATE_STORE | backup-verify SNAPSHOT | backup-restore SNAPSHOT NEW_DEST | cached KEY | refresh local ROOT... | refresh github | refresh profile | refresh releases OWNER/REPO | snapshot KEY | metrics; --no-cache disables storage on refresh"))
    };
    metrics.observe("command",start.elapsed());println!("{}",serde_json::to_string(&output)?);Ok(())
}
#[cfg(test)]
mod tests{
use super::*;
#[test]fn test_slug(){for bad in ["../a","a/..","a/b/c","a/b?x","/b","a/"]{assert!(!slug(bad))}assert!(slug("a/b-c_1"))}
#[test]fn cache_snapshot(){let p=std::env::temp_dir().join(format!("git-studio-test-{}-{}",std::process::id(),now()));let d=doc("local",json!([1]));assert!(load(&p,"local").unwrap().is_none());save(&p,"local",&d).unwrap();assert_eq!(load(&p,"local").unwrap().unwrap().data,json!([1]));assert_eq!(snapshot(&p,"local").unwrap()["hash"],snapshot(&p,"local").unwrap()["hash"]);fs::remove_dir_all(p).unwrap()}
}
