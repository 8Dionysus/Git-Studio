//! Explicit remote backup of one selected, owner-controlled GitHub repository.
//! Remote Git only uses HTTPS and a private, disposable bare mirror.
use anyhow::{Context,Result,bail};
use serde_json::{Value,json};
use std::{collections::BTreeMap,fs::{self,File,OpenOptions},io::Read,path::{Path,PathBuf},process::{Command,Stdio,Child},os::unix::process::CommandExt,time::{Instant,Duration}};
use crate::backup::{self,MAX_BUNDLE,MAX_REFS,Staging};
const REF_LIMIT:u64=4*1024*1024;
const MIRROR_SECONDS:u64=120;
const ADVERTISE_SECONDS:u64=30;
const ENTRY_LIMIT:usize=100_000;

pub(crate) struct Plan{slug:String,url:String,id:u64,size_kib:u64,private:bool}
pub(crate) fn plan(slug:&str,actor:&Value,info:&Value,allow_private:bool)->Result<Plan>{
 let slug=backup::normalize_repo_slug(slug).context("invalid GitHub repository slug")?;
 let login=actor["login"].as_str().context("authenticated login unavailable")?;
 if !slug.split('/').next().unwrap().eq_ignore_ascii_case(login){bail!("only currently authenticated user's repositories may be backed up")}
 if info["full_name"].as_str().and_then(backup::normalize_repo_slug).as_deref()!=Some(slug.as_str()){
  bail!("GitHub repository identity mismatch")
 }
 let id=info["id"].as_u64().filter(|id|*id>0).context("GitHub repository numeric ID missing")?;
 let private=info["private"].as_bool().context("GitHub visibility unavailable")?;
 if private&&!allow_private{bail!("private repository requires explicit --allow-private")}
 let size_kib=info["size"].as_u64().context("GitHub repository size unavailable")?;
 if size_kib>MAX_BUNDLE/1024{bail!("GitHub reported repository exceeds 1 GiB backup budget")}
 let full=info["full_name"].as_str().context("GitHub repository name missing")?;
 let url=format!("https://github.com/{full}.git");
 if info["clone_url"].as_str()!=Some(url.as_str()){bail!("noncanonical GitHub HTTPS clone URL refused")}
 Ok(Plan{slug,url,id,size_kib,private})
}
fn approved_path(p:&Path)->Result<PathBuf>{
 if fs::symlink_metadata(p).is_ok(){
  let d=backup::private_dir(p)?;backup::ensure_external_destination(&d)?;Ok(d)
 }else{let d=backup::resolve_new(p)?;backup::ensure_external_destination(d.parent().context("missing destination parent")?)?;Ok(d)}
}
fn bounded_tree(root:&Path)->Result<u64>{
 let mut dirs=vec![root.to_path_buf()];let mut total=0u64;let mut count=0usize;
 while let Some(dir)=dirs.pop(){
  let list=match fs::read_dir(dir){Ok(x)=>x,Err(e) if e.kind()==std::io::ErrorKind::NotFound=>continue,Err(e)=>return Err(e.into())};
  for item in list{
   let item=item?;count+=1;if count>ENTRY_LIMIT{bail!("mirror exceeds 100,000 filesystem entries")}
   let m=match fs::symlink_metadata(item.path()){Ok(m)=>m,Err(e) if e.kind()==std::io::ErrorKind::NotFound=>continue,Err(e)=>return Err(e.into())};
   if m.is_dir(){dirs.push(item.path())}else if m.is_file(){total=total.checked_add(m.len()).context("mirror size overflow")?;if total>MAX_BUNDLE{bail!("mirror exceeds 1 GiB actual-size budget")}}else{bail!("unexpected nonregular mirror entry")}
  }
 }
 Ok(total)
}
struct Running(Child);
impl Drop for Running{fn drop(&mut self){if self.0.try_wait().ok().flatten().is_none(){
  unsafe{libc::kill(-(self.0.id() as i32),libc::SIGKILL)};let _=self.0.wait();
}}}
fn git_remote(plan:&Plan,args:&[&str],output:Option<&Path>,stage:&Path,seconds:u64)->Result<()>{
 let mut cmd=Command::new("git");
 let inherited:Vec<_>=std::env::vars_os().filter_map(|(k,_)|k.to_string_lossy().starts_with("GIT_").then_some(k)).collect();
 for k in inherited{cmd.env_remove(k);}
 cmd.env("GIT_CONFIG_NOSYSTEM","1").env("GIT_CONFIG_GLOBAL","/dev/null").env("GIT_TERMINAL_PROMPT","0").env("GH_PROMPT_DISABLED","1").env("GIT_NO_LAZY_FETCH","1").env("GIT_OPTIONAL_LOCKS","0").env_remove("GH_DEBUG");
 cmd.current_dir(stage).args(["--no-optional-locks","-c","protocol.allow=never","-c","protocol.https.allow=always","-c","http.followRedirects=false","-c","http.sslVerify=true","-c","credential.helper=","-c","core.hooksPath=/dev/null","-c","submodule.recurse=false","-c","maintenance.auto=false","-c","gc.auto=0","-c","pack.threads=2","-c","pack.windowMemory=64m"]);
 if plan.private{cmd.args(["-c","credential.helper=!gh auth git-credential"]);}
 cmd.args(args).stdin(Stdio::null()).stderr(Stdio::null());
 let limit=if let Some(p)=output{cmd.stdout(Stdio::from(OpenOptions::new().write(true).create_new(true).open(p)?));REF_LIMIT}else{cmd.stdout(Stdio::null());MAX_BUNDLE};
 cmd.process_group(0);
 unsafe{cmd.pre_exec(move||{libc::umask(0o077);let lim=libc::rlimit{rlim_cur:limit as libc::rlim_t,rlim_max:limit as libc::rlim_t};if libc::setrlimit(libc::RLIMIT_FSIZE,&lim)!=0{return Err(std::io::Error::last_os_error())}Ok(())});}
 let mut running=Running(cmd.spawn().context("cannot start bounded Git HTTPS subprocess")?);
 let deadline=Instant::now()+Duration::from_secs(seconds);
 loop{
  // Enforce aggregate logical mirror size during transfer and again at exit.
  // RLIMIT_FSIZE separately bounds every file even between polls.
  bounded_tree(stage)?;
  if let Some(status)=running.0.try_wait()?{
   if !status.success(){bail!("Git HTTPS operation failed (exit {:?}); no new remote mirror accepted",status.code())}
   if Instant::now()>=deadline{bail!("Git HTTPS time budget reached")}
   break
  }
  if Instant::now()>=deadline{bail!("Git HTTPS time budget reached")}
  std::thread::sleep(Duration::from_millis(100));
 }
 bounded_tree(stage)?;Ok(())
}
fn parse_refs(raw:&str)->Result<BTreeMap<String,String>>{
 if raw.len() as u64>REF_LIMIT{bail!("remote advertisement exceeds 4 MiB")}
 let mut refs=BTreeMap::new();
 for l in raw.lines(){
  let (id,name)=l.split_once('\t').context("invalid remote ref advertisement")?;
  if !(id.len()==40||id.len()==64)||!id.bytes().all(|b|b.is_ascii_hexdigit())||
   !(name.starts_with("refs/heads/")||name.starts_with("refs/tags/"))||name.len()>1024||
   name.ends_with("^{}")||name.bytes().any(|b|b.is_ascii_control()||b==b' '){bail!("invalid advertised branch or tag")}
  if refs.insert(name.to_owned(),id.to_ascii_lowercase()).is_some(){bail!("duplicate advertised ref")}
  if refs.len()>MAX_REFS{bail!("advertised refs exceed 10,000")}
 }
 if refs.is_empty(){bail!("empty repository cannot provide a restorable Git bundle")}
 Ok(refs)
}
fn advertise(p:&Plan,stage:&Path,name:&str)->Result<BTreeMap<String,String>>{
 let file=stage.join(name);
 git_remote(p,&["ls-remote","--refs","--heads","--tags","--",&p.url],Some(&file),stage,ADVERTISE_SECONDS)?;
 let mut raw=String::new();File::open(&file)?.take(REF_LIMIT+1).read_to_string(&mut raw)?;
 let refs=parse_refs(&raw)?;fs::remove_file(&file)?;Ok(refs)
}
fn exact_compare(before:&BTreeMap<String,String>,mirror:&BTreeMap<String,String>,after:&BTreeMap<String,String>)->Result<()>{
 if before!=mirror||mirror!=after{bail!("advertised GitHub branches/tags changed or are absent from the mirror; no new backup committed; retry")}
 Ok(())
}
pub fn capture(slug:&str,bundle_store:&Path,metadata_store:&Path,allow_private:bool,include_ci:bool)->Result<Value>{
 let slug=backup::normalize_repo_slug(slug).context("invalid GitHub repository slug")?;
 let bundle_store=approved_path(bundle_store)?;let metadata_store=approved_path(metadata_store)?;
 if bundle_store.starts_with(&metadata_store)||metadata_store.starts_with(&bundle_store){bail!("bundle and metadata stores must be separate directories")}
 let p=super::github_archive::remote_plan(&slug,allow_private)?;
 let stage=Staging::new(bundle_store.parent().context("bundle store parent missing")?)?;
 let before=advertise(&p,&stage.0,"before.refs")?;
 let mirror=stage.0.join("remote.git");let dst=mirror.to_str().context("non UTF-8 staging path")?;
 git_remote(&p,&["clone","--mirror","--no-local","--no-hardlinks","--template=","--",&p.url,dst],None,&stage.0,MIRROR_SECONDS)?;
 let mirror_bytes=bounded_tree(&mirror)?;
 let actual=backup::mirror_heads_tags(&mirror)?;
 let after=advertise(&p,&stage.0,"after.refs")?;
 exact_compare(&before,&actual,&after)?;
 // The authenticated API identity/visibility is rechecked before durable
 // publication. This is observation over a window, not server-atomic state.
 let recheck=super::github_archive::remote_plan(&slug,allow_private)?;
 if recheck.id!=p.id||recheck.private!=p.private||recheck.slug!=p.slug{bail!("GitHub repository identity or visibility changed")}
 let branches=actual.keys().filter(|r|r.starts_with("refs/heads/")).count();
 let tags=actual.len()-branches;
 let proof=json!({"source":"read_only_github_https_mirror","github_repository_id":p.id,"github_reported_size_kib":p.size_kib,"mirror_bytes":mirror_bytes,"heads":branches,"tags":tags,"advertised_heads_tags_exact":true,"observed_at":super::now(),"atomic_remote_snapshot":false});
 let bundle=backup::create_remote(&mirror,&bundle_store,proof.clone(),&p.slug,p.id)?;
 let snapshot=Path::new(bundle["snapshot"].as_str().context("backup snapshot missing")?);
 // Reused bundles must pass the same isolated restore proof, not only headers.
 let verified=if bundle["verification"]["isolated_restore"]==true{bundle["verification"].clone()}else{backup::verify(snapshot)?["verification"].clone()};
 drop(stage);
 let metadata=super::github_archive::capture_remote_metadata(&p.slug,&metadata_store,allow_private,snapshot,include_ci,p.id)
  .with_context(||format!("Verified Git bundle preserved at {}; GitHub metadata archive failed; retry separately",snapshot.display()))?;
 Ok(json!({"status":"captured","origin_repo":p.slug,"github_repository_id":p.id,"remote_git":proof,"bundle":bundle,"bundle_verification":verified,"metadata":metadata,"limitations":["Git branches/tags matched two advertisements; other refs limited to those exposed by GitHub","No LFS object bodies, working tree, untracked files, external submodule databases or binary release assets","GitHub metadata capture is bounded/read-only, separate in time, not full remote restore"]}))
}
#[cfg(test)]mod tests{
 use super::*;
 #[test]fn remote_admission_and_exact_refs(){
  let actor=json!({"login":"Fixture"});
  let mut info=json!({"full_name":"Fixture/Repo","id":42,"private":false,"size":17,"clone_url":"https://github.com/Fixture/Repo.git"});
  let p=plan("fixture/repo",&actor,&info,false).unwrap();assert_eq!(p.id,42);
  assert!(plan("other/repo",&actor,&info,false).is_err());
  info["private"]=json!(true);assert!(plan("fixture/repo",&actor,&info,false).is_err());assert!(plan("fixture/repo",&actor,&info,true).is_ok());
  info["size"]=json!(MAX_BUNDLE/1024+1);assert!(plan("fixture/repo",&actor,&info,true).is_err());
  info["size"]=json!(17);info["clone_url"]=json!("https://user:secret@github.com/Fixture/Repo.git");assert!(plan("fixture/repo",&actor,&info,true).is_err());
  let oid="a".repeat(40);let refs=parse_refs(&format!("{oid}\trefs/heads/main\n{oid}\trefs/tags/v1\n")).unwrap();
  let mut missing=refs.clone();missing.remove("refs/tags/v1");assert!(exact_compare(&refs,&missing,&refs).is_err());assert!(exact_compare(&refs,&refs,&refs).is_ok());
  assert!(parse_refs(&format!("{oid}\trefs/tags/v1^{{}}\n")).is_err());assert!(parse_refs(&format!("{oid}\trefs/heads/main\n{oid}\trefs/heads/main\n")).is_err());
 }
}
