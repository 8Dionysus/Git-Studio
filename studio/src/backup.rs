//! Private, local-only full Git bundle snapshots (no worktree or remote mutations).
use anyhow::{Result,bail,Context};
use serde::{Serialize,Deserialize};
use serde_json::{json,Value};
use std::{path::{Path,PathBuf},fs::{self,File},io::{Read,Write},process::{Command,Output},os::unix::{fs::{DirBuilderExt,OpenOptionsExt,PermissionsExt},process::CommandExt},collections::BTreeMap};
pub(crate) const MAX_BUNDLE:u64=1024*1024*1024;
pub(crate) const MAX_REFS:usize=10_000;
const MANIFEST_LIMIT:u64=4*1024*1024;

#[derive(Debug,Clone,Serialize,Deserialize,PartialEq,Eq)]
struct State{object_format:String,head:String,symbolic_head:Option<String>,refs:BTreeMap<String,String>,symrefs:BTreeMap<String,String>}
#[derive(Debug,Serialize,Deserialize)]
struct Manifest{schema:u8,kind:String,repo_id:String,repo_name:String,#[serde(default,skip_serializing_if="Option::is_none")] origin_repo:Option<String>,created_at:u64,state:State,state_digest:String,bundle_hash:String,bundle_bytes:u64,dirty_evidence:Value,offline_metadata:Option<Value>}

fn git_cmd(repo:Option<&Path>,args:&[&str],cap:bool)->Result<Output>{
 let mut cmd=Command::new("timeout");cmd.args(["--kill-after=5s","120s","git","--no-optional-locks","-c","protocol.allow=never","-c","protocol.file.allow=always","-c","pack.threads=2","-c","pack.windowMemory=64m","-c","core.hooksPath=/dev/null","-c","core.fsmonitor=false","-c","core.untrackedCache=false","-c","submodule.recurse=false"]);
 if let Some(p)=repo{cmd.arg("-C").arg(p);}
 // No inherited Git directory, alternate object overrides, credential prompts,
 // config injection or lazy fetch. Source repo's committed Git objects only.
 let vars:Vec<_>=std::env::vars_os().filter_map(|(k,_)|k.to_string_lossy().starts_with("GIT_").then_some(k)).collect();
 for k in vars{cmd.env_remove(k);}
 cmd.env("GIT_CONFIG_NOSYSTEM","1").env("GIT_CONFIG_GLOBAL","/dev/null").env("GIT_NO_LAZY_FETCH","1").env("GIT_OPTIONAL_LOCKS","0").env("GIT_TERMINAL_PROMPT","0");
 cmd.args(args);
 if cap{unsafe{cmd.pre_exec(||{let lim=libc::rlimit{rlim_cur:MAX_BUNDLE as libc::rlim_t,rlim_max:MAX_BUNDLE as libc::rlim_t};if libc::setrlimit(libc::RLIMIT_FSIZE,&lim)!=0{return Err(std::io::Error::last_os_error())}Ok(())});}}
 cmd.output().context("unable to run local Git")
}
fn git(repo:Option<&Path>,args:&[&str],cap:bool)->Result<String>{
 let o=git_cmd(repo,args,cap)?;if !o.status.success(){bail!("local Git operation '{}' failed (exit {:?}); no snapshot/restore committed",args.first().unwrap_or(&""),o.status.code())}
 if o.stdout.len()>MANIFEST_LIMIT as usize{bail!("Git metadata exceeds limit")}
 Ok(String::from_utf8(o.stdout)?.trim_end().to_owned())
}
// Only canonical github.com origin forms. No URL rewriting, includes,
/// alternate hosts, ports, HTTPS userinfo, query, fragments or arbitrary SSH
/// users. Git's fixed SSH user "git" is a transport literal, not a credential.
pub(crate) fn normalize_repo_slug(s:&str)->Option<String>{
 if !super::slug(s){return None}
 let (owner,repo)=s.split_once('/')?;
 if owner.len()>39||!owner.bytes().all(|b|b.is_ascii_alphanumeric()||b==b'-')||
    !owner.as_bytes().first()?.is_ascii_alphanumeric()||!owner.as_bytes().last()?.is_ascii_alphanumeric(){return None}
 let normalized=format!("{owner}/{repo}").to_ascii_lowercase();
 if ["ghp_","github_pat_","gho_","ghu_","ghs_","ghr_"].iter().any(|p|normalized.contains(p)){return None}
 Some(normalized)
}
fn origin_slug(url:&str)->Option<String>{
 let suffix=url.strip_prefix("https://github.com/")
  .or_else(||url.strip_prefix("ssh://git@github.com/"))
  .or_else(||url.strip_prefix("ssh://github.com/"))
  .or_else(||url.strip_prefix("git@github.com:"))?;
 normalize_repo_slug(suffix.strip_suffix(".git").unwrap_or(suffix))
}
fn local_origin(repo:&Path)->Result<Option<String>>{
 // Direct local config only, not git remote get-url (which may rewrite).
 // Never log or serialize raw config bytes, including rejected credentials.
 let o=git_cmd(Some(repo),&["config","--local","--no-includes","--null","--get-all","remote.origin.url"],false)?;
 if !o.status.success(){if o.status.code()==Some(1){return Ok(None)}bail!("cannot inspect local origin configuration")}
 if o.stdout.len()>2048{return Ok(None)}
 let Some(raw)=o.stdout.strip_suffix(&[0])else{return Ok(None)};
 if raw.contains(&0){return Ok(None)} // ambiguous/multiple origins
 Ok(std::str::from_utf8(raw).ok().and_then(origin_slug))
}
fn valid_oid(s:&str,len:usize)->bool{s.len()==len&&s.bytes().all(|b|b.is_ascii_hexdigit())}
fn read_state(repo:&Path)->Result<State>{
 let object_format=git(Some(repo),&["rev-parse","--show-object-format"],false)?;
 let len=match object_format.as_str(){"sha1"=>40,"sha256"=>64,_=>bail!("unsupported Git object format")};
 let head=git(Some(repo),&["rev-parse","--verify","HEAD"],false)?;
 if !valid_oid(&head,len){bail!("invalid HEAD")}
 let sym=git_cmd(Some(repo),&["symbolic-ref","-q","HEAD"],false)?;
 let symbolic_head=if sym.status.success(){Some(String::from_utf8(sym.stdout)?.trim_end().to_owned())}else if sym.status.code()==Some(1){None}else{bail!("cannot inspect HEAD")};
 let text=git(Some(repo),&["for-each-ref","--format=%(objectname) %(refname) %(symref)"],false)?;
 let mut refs=BTreeMap::new();let mut symrefs=BTreeMap::new();
 for line in text.lines(){let mut parts=line.splitn(3,' ');let oid=parts.next().context("invalid ref listing")?;let reference=parts.next().context("invalid ref listing")?;
 if !valid_oid(oid,len)||!reference.starts_with("refs/")||reference.len()>1024{bail!("invalid ref")};refs.insert(reference.to_owned(),oid.to_owned());
 if let Some(target)=parts.next().filter(|x|!x.is_empty()){if !target.starts_with("refs/")||target.len()>1024{bail!("invalid symbolic ref")}symrefs.insert(reference.to_owned(),target.to_owned());}
 if refs.len()>MAX_REFS{bail!("ref count exceeds limit")}}
 if refs.is_empty(){bail!("repository has no named refs")}
 if let Some(h)=&symbolic_head{if refs.get(h)!=Some(&head){bail!("symbolic HEAD changed")}}
 Ok(State{object_format,head,symbolic_head,refs,symrefs})
}
pub(crate) fn mirror_heads_tags(repo:&Path)->Result<BTreeMap<String,String>>{
 let state=read_state(repo)?;
 Ok(state.refs.into_iter().filter(|(r,_)|r.starts_with("refs/heads/")||r.starts_with("refs/tags/")).collect())
}
fn digest(s:&State)->Result<String>{Ok(blake3::hash(&serde_json::to_vec(s)?).to_hex().to_string())}
// Legacy schema-1 manifests remain readable, but malformed state cannot be
// supplied to git symbolic-ref/update-ref (even when someone rehashes it).
fn validate_state(s:&State)->Result<()>{
 let len=match s.object_format.as_str(){"sha1"=>40,"sha256"=>64,_=>bail!("unsupported Git object format")};
 if !valid_oid(&s.head,len)||s.refs.is_empty()||s.refs.len()>MAX_REFS{bail!("invalid backup state")}
 let reference=|name:&str|name.starts_with("refs/")&&name.len()<=1024;
 for (name,id) in &s.refs{if !reference(name)||!valid_oid(id,len){bail!("invalid backup ref")}}
 if let Some(h)=&s.symbolic_head{if s.refs.get(h)!=Some(&s.head){bail!("invalid symbolic HEAD")}}
 for (name,target) in &s.symrefs{
  if !reference(name)||!reference(target)||!s.refs.contains_key(name)||s.refs.get(name)!=s.refs.get(target){bail!("invalid symbolic ref relationship")}
 }
 Ok(())
}
fn coverage(m:&Manifest)->Value{
 json!({"included":["committed objects reachable from recorded refs and HEAD","recorded refs, symbolic refs and HEAD"],
        "excluded":["working tree and index changes","untracked files","reflog-only and unreachable objects","external Git LFS objects","submodule object databases","local configuration and hooks","GitHub API content and remote identity"],
        "dirty_evidence":m.dirty_evidence})
}
fn check_level(restored:bool)->Value{
 json!({"bundle_hash":true,"bundle_refs":true,"isolated_restore":restored,"git_fsck":restored,
        "scope":"local committed Git state only"})
}
fn valid_hash(v:&str)->bool{v.len()==64&&v.bytes().all(|b|b.is_ascii_digit()||(b'a'..=b'f').contains(&b))}
fn file_hash(p:&Path,limit:u64)->Result<(String,u64)>{
 let mut f=File::from(rustix::fs::open(p,rustix::fs::OFlags::RDONLY|rustix::fs::OFlags::NOFOLLOW|rustix::fs::OFlags::NONBLOCK|rustix::fs::OFlags::CLOEXEC,rustix::fs::Mode::empty())?);
 let m=f.metadata()?;if !m.is_file()||m.len()>limit{bail!("file exceeds backup limit")}
 let mut h=blake3::Hasher::new();let mut buf=[0u8;65536];let mut n=0;
 loop{let r=f.read(&mut buf)?;if r==0{break}n+=r as u64;if n>limit{bail!("file exceeds backup limit")}h.update(&buf[..r]);}
 if n!=m.len()||f.metadata()?.modified()?!=m.modified()?{bail!("file changed during hashing")}
 Ok((h.finalize().to_hex().to_string(),n))
}
pub(crate) fn new_private(p:&Path)->Result<()>{fs::DirBuilder::new().mode(0o700).create(p)?;Ok(())}
pub(crate) fn private_dir(p:&Path)->Result<PathBuf>{
 let m=fs::symlink_metadata(p)?;if !m.is_dir()||m.file_type().is_symlink()||m.permissions().mode()&0o077!=0{bail!("backup directory must be private (0700), not a symlink")}
 Ok(p.canonicalize()?)
}
pub(crate) fn resolve_new(p:&Path)->Result<PathBuf>{
 let name=p.file_name().context("destination must name a new folder")?;
 let parent=p.parent().filter(|x|!x.as_os_str().is_empty()).unwrap_or(Path::new(".")).canonicalize()?;
 let target=parent.join(name);
 if fs::symlink_metadata(&target).is_ok(){bail!("destination already exists")}
 Ok(target)
}
pub(crate) struct Staging(pub(crate) PathBuf);
impl Staging{
 pub(crate) fn new(parent:&Path)->Result<Self>{
   for i in 0..100{let p=parent.join(format!(".git-studio-stage-{}-{}-{i}",std::process::id(),super::now()));match new_private(&p){Ok(())=>return Ok(Self(p)),Err(_) if p.exists()=>continue,Err(e)=>return Err(e)}}
   bail!("unable to reserve private staging directory")
 }
}
impl Drop for Staging{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
pub(crate) fn publish(from:&Path,to:&Path)->Result<()>{use rustix::fs::{renameat_with,CWD,RenameFlags};renameat_with(CWD,from,CWD,to,RenameFlags::NOREPLACE)?;File::open(to.parent().context("missing destination parent")?)?.sync_all()?;Ok(())}
fn bundle_path(dir:&Path)->PathBuf{dir.join("repository.bundle")}
fn manifest(dir:&Path)->Result<Manifest>{
 let dir=private_dir(dir)?;
 let p=dir.join("manifest.json");
 let mut f=File::from(rustix::fs::open(&p,rustix::fs::OFlags::RDONLY|rustix::fs::OFlags::NOFOLLOW|rustix::fs::OFlags::NONBLOCK|rustix::fs::OFlags::CLOEXEC,rustix::fs::Mode::empty())?);
 if !f.metadata()?.is_file()||f.metadata()?.len()>MANIFEST_LIMIT{bail!("invalid backup manifest")}
 let mut data=vec![];(&mut f).take(MANIFEST_LIMIT+1).read_to_end(&mut data)?;if data.len()>MANIFEST_LIMIT as usize{bail!("oversized manifest")}
 let m:Manifest=serde_json::from_slice(&data)?;
 if !matches!(m.schema,1|2)||m.kind!="git-bundle-full"||!valid_hash(&m.repo_id)||!valid_hash(&m.state_digest)||!valid_hash(&m.bundle_hash)||digest(&m.state)?!=m.state_digest||m.bundle_bytes>MAX_BUNDLE||m.state.refs.len()>MAX_REFS{bail!("invalid backup manifest")}
 if (m.schema==1&&m.origin_repo.is_some())||m.origin_repo.as_ref().is_some_and(|v|normalize_repo_slug(v).as_ref()!=Some(v)){bail!("invalid local origin identity")}
 validate_state(&m.state)?;
 Ok(m)
}
fn check_bundle(dir:&Path,m:&Manifest)->Result<()>{
 let (hash,n)=file_hash(&bundle_path(dir),MAX_BUNDLE)?;
 if hash!=m.bundle_hash||n!=m.bundle_bytes{bail!("bundle integrity mismatch")}
 let p=bundle_path(dir);let s=p.to_str().context("non UTF-8 bundle path")?;
 let text=git(None,&["bundle","list-heads",s],false)?;
 let mut values=BTreeMap::new();
 for l in text.lines(){let (oid,r)=l.split_once(' ').context("invalid bundle ref")?;if values.insert(r.to_owned(),oid.to_owned()).is_some(){bail!("duplicate bundle ref")}}
 if values.remove("HEAD").as_ref()!=Some(&m.state.head){bail!("missing or mismatched bundle HEAD")}
 if values!=m.state.refs{bail!("bundle refs differ from manifest")}
 Ok(())
}
fn init_verify(dir:&Path,m:&Manifest,temp:&Path)->Result<()>{
 let check=temp.join("verify.git");let checkstr=check.to_str().context("non UTF-8 temp")?;
 git(None,&["init","--bare",&format!("--object-format={}",m.state.object_format),checkstr],true)?;
 let bundle=bundle_path(dir);let bundle=bundle.to_str().context("non UTF-8 bundle")?;
 git(Some(&check),&["bundle","verify",bundle],false)?;
 Ok(())
}
pub(crate) fn ensure_external_destination(parent:&Path)->Result<()>{
 let inside=git_cmd(Some(parent),&["rev-parse","--is-inside-work-tree"],false)?;
 let bare=git_cmd(Some(parent),&["rev-parse","--is-bare-repository"],false)?;
 if (inside.status.success()&&inside.stdout.starts_with(b"true"))||(bare.status.success()&&bare.stdout.starts_with(b"true")){bail!("destination cannot be inside an existing Git repository")}
 Ok(())
}
fn dirty_evidence(repo:&Path,bare:bool)->Value{
 if bare{return json!({"status":"bare","tracked_changed":0,"untracked_groups":0})}
 let Ok(o)=git_cmd(Some(repo),&["status","--porcelain=v1","-z","--untracked-files=normal","--ignore-submodules=all"],false)else{return json!({"status":"unknown"})};
 if !o.status.success()||o.stdout.len()>MANIFEST_LIMIT as usize{return json!({"status":"unknown"})}
 let mut tracked=0;let mut untracked=0;let mut parts=o.stdout.split(|b|*b==0);
 while let Some(item)=parts.next(){if item.len()<3{continue}match &item[..2]{b"??"=>untracked+=1,b"!!"=>{},xy=>{tracked+=1;if xy.contains(&b'R')||xy.contains(&b'C'){let _=parts.next();}}}}
 json!({"status":if tracked+untracked==0{"clean"}else{"dirty"},"tracked_changed":tracked,"untracked_groups":untracked,"submodules_ignored":true})
}
pub fn create(repo:&Path,store:&Path,metadata:Option<Value>)->Result<Value>{create_inner(repo,store,metadata,None)}
pub(crate) fn create_remote(repo:&Path,store:&Path,metadata:Value,slug:&str,github_id:u64)->Result<Value>{
 create_inner(repo,store,Some(metadata),Some((slug,github_id)))
}
fn create_inner(repo:&Path,store:&Path,metadata:Option<Value>,remote:Option<(&str,u64)>)->Result<Value>{
 let repo=repo.canonicalize()?;if !repo.is_dir(){bail!("not a repository directory")}
 // Require exact repository root, not subdirectory. Bare repos also allowed.
 let bare=git(Some(&repo),&["rev-parse","--is-bare-repository"],false)?=="true";
 let top=if bare{git(Some(&repo),&["rev-parse","--absolute-git-dir"],false)?}else{git(Some(&repo),&["rev-parse","--show-toplevel"],false)?};
 if Path::new(&top).canonicalize()?!=repo{bail!("select exact repository root")}
 if git(Some(&repo),&["rev-parse","--is-shallow-repository"],false)?=="true"{bail!("shallow repository cannot provide a complete bundle")}
 let promisor=git_cmd(Some(&repo),&["config","--get-regexp","^remote[.].*[.]promisor$"],false)?;
 if promisor.status.success(){bail!("partial/promisor repository refused; offline completeness unavailable")}
 let alternate=git(Some(&repo),&["rev-parse","--git-path","objects/info/alternates"],false)?;
 let alt=Path::new(&alternate);let alt=if alt.is_absolute(){alt.to_path_buf()}else{repo.join(alt)};
 if alt.exists(){bail!("alternate object database refused for isolated backup")}
 let store=if fs::symlink_metadata(store).is_ok(){private_dir(store)?}else{
  let target=resolve_new(store)?;ensure_external_destination(target.parent().context("missing backup parent")?)?;if target.starts_with(&repo){bail!("backup destination must be outside source repository")}new_private(&target)?;target
 };
 ensure_external_destination(&store)?;
 if store.starts_with(&repo)||repo.starts_with(&store){bail!("backup store and source repository must be separate")}
 let origin_repo=local_origin(&repo)?;let state=read_state(&repo)?;let dirty=dirty_evidence(&repo,bare);
 let state_digest=digest(&state)?;
 let repo_id=if let Some((slug,id))=remote{
  if !bare||origin_repo.as_deref()!=Some(slug)||id==0{bail!("remote capture mirror identity mismatch")}
  blake3::hash(format!("github.com:{id}:{slug}").as_bytes()).to_hex().to_string()
 }else{blake3::hash(repo.as_os_str().as_encoded_bytes()).to_hex().to_string()};
 let snapshot_id=blake3::hash(format!("v2:{repo_id}:{state_digest}:{}",origin_repo.as_deref().unwrap_or("no-origin")).as_bytes()).to_hex().to_string();
 let dest=store.join(&snapshot_id);
 if fs::symlink_metadata(&dest).is_ok(){
  let m=manifest(&dest)?;if m.schema!=2||m.repo_id!=repo_id||m.state!=state||m.origin_repo!=origin_repo{bail!("existing backup identity mismatch")}check_bundle(&dest,&m)?;
  if local_origin(&repo)?!=origin_repo{bail!("local origin changed during backup; retry")}
  return Ok(json!({"status":"unchanged","snapshot":dest,"origin_repo":m.origin_repo,"state_digest":state_digest,"bundle_bytes":m.bundle_bytes,"bundle_hash":m.bundle_hash,"dirty_evidence":dirty,"snapshot_dirty_evidence":m.dirty_evidence,"offline_metadata":m.offline_metadata,"coverage":coverage(&m),"verification":check_level(false)}))
 }
 let stage=Staging::new(&store)?;let snapshot=stage.0.join("snapshot");new_private(&snapshot)?;
 let bundle=bundle_path(&snapshot);let b=bundle.to_str().context("non UTF-8 path")?;
 git(Some(&repo),&["bundle","create",b,"--all","HEAD"],true)?;
 fs::set_permissions(&bundle,fs::Permissions::from_mode(0o600))?;
 if read_state(&repo)?!=state{bail!("repository refs changed during backup; retry")}
 let (bundle_hash,bundle_bytes)=file_hash(&bundle,MAX_BUNDLE)?;
 let m=Manifest{schema:2,kind:"git-bundle-full".into(),repo_id,repo_name:repo.file_name().unwrap_or_default().to_string_lossy().into(),origin_repo:origin_repo.clone(),created_at:super::now(),state,state_digest:state_digest.clone(),bundle_hash:bundle_hash.clone(),bundle_bytes,dirty_evidence:dirty.clone(),offline_metadata:metadata.clone()};
 check_bundle(&snapshot,&m)?;init_verify(&snapshot,&m,&stage.0)?;restore_checked(&snapshot,&m,&stage.0)?;
 if local_origin(&repo)?!=origin_repo{bail!("local origin changed during backup; retry")}
 let mut f=fs::OpenOptions::new().create_new(true).write(true).mode(0o600).open(snapshot.join("manifest.json"))?;f.write_all(&serde_json::to_vec_pretty(&m)?)?;f.sync_all()?;
 File::open(&bundle)?.sync_all()?;File::open(&snapshot)?.sync_all()?;
 publish(&snapshot,&dest)?;
 Ok(json!({"status":"created","snapshot":dest,"origin_repo":m.origin_repo,"state_digest":state_digest,"bundle_bytes":bundle_bytes,"bundle_hash":bundle_hash,"dirty_evidence":dirty,"offline_metadata":metadata,"coverage":coverage(&m),"verification":check_level(true)}))
}
pub fn list(store:&Path)->Result<Value>{
 let store=private_dir(store)?;let mut items=vec![];
 for e in fs::read_dir(store)?{let e=e?;if items.len()>=1000{bail!("snapshot listing exceeds 1000 entries")}if !valid_hash(&e.file_name().to_string_lossy())||!e.file_type()?.is_dir(){continue}
  if let Ok(m)=manifest(&e.path()){items.push(json!({"snapshot":e.path(),"repo_name":m.repo_name,"origin_repo":m.origin_repo,"created_at":m.created_at,"state_digest":m.state_digest,"bundle_bytes":m.bundle_bytes,"refs_count":m.state.refs.len(),"head":m.state.symbolic_head,"verified":false,"dirty_evidence":m.dirty_evidence,"offline_metadata":m.offline_metadata,"coverage":coverage(&m)}));}
 }
 items.sort_by_key(|v|std::cmp::Reverse(v["created_at"].as_u64()));
 Ok(json!(items))
}
pub fn verify(dir:&Path)->Result<Value>{
 let dir=private_dir(dir)?;let m=manifest(&dir)?;check_bundle(&dir,&m)?;
 // Verification is deliberately independent of source repo.
 let parent=dir.parent().context("snapshot parent missing")?;let stage=Staging::new(parent)?;init_verify(&dir,&m,&stage.0)?;restore_checked(&dir,&m,&stage.0)?;
 Ok(json!({"status":"verified","origin_repo":m.origin_repo,"state_digest":m.state_digest,"bundle_hash":m.bundle_hash,"bundle_bytes":m.bundle_bytes,"refs_count":m.state.refs.len(),"coverage":coverage(&m),"verification":check_level(true)}))
}
// Materialize only in a private temporary repository. 'git bundle verify'
// checks headers/prerequisites, not the pack data; clone and fsck are needed
// before treating a snapshot as independently restorable.
fn restore_checked(dir:&Path,m:&Manifest,temp:&Path)->Result<PathBuf>{
 let restored=temp.join("restore.git");let r=restored.to_str().context("non UTF-8 path")?;
 let bundle=bundle_path(&dir);let b=bundle.to_str().context("non UTF-8 path")?;
 git(None,&["clone","--mirror","--no-local","--no-hardlinks","--",b,r],true)?;
 // Remove only the local transport configuration, not refs/remotes; no network.
 git(Some(&restored),&["config","--remove-section","remote.origin"],false)?;
 for (reference,target) in &m.state.symrefs{git(Some(&restored),&["symbolic-ref",reference,target],false)?;}
 if let Some(h)=&m.state.symbolic_head {git(Some(&restored),&["symbolic-ref","HEAD",h],false)?;}else{git(Some(&restored),&["update-ref","--no-deref","HEAD",&m.state.head],false)?;}
 if read_state(&restored)?!=m.state{bail!("restored reference state differs")}
 git(Some(&restored),&["fsck","--full","--no-dangling"],false)?;
 fs::set_permissions(&restored,fs::Permissions::from_mode(0o700))?;
 File::open(&restored)?.sync_all()?;
 check_bundle(dir,m)?;
 Ok(restored)
}
pub fn restore(dir:&Path,dest:&Path)->Result<Value>{
 let dir=private_dir(dir)?;let m=manifest(&dir)?;check_bundle(&dir,&m)?;
 let dest=resolve_new(dest)?;if dest.starts_with(&dir){bail!("restore must be outside snapshot")}
 let parent=dest.parent().context("missing parent")?;ensure_external_destination(parent)?;let stage=Staging::new(parent)?;
 init_verify(&dir,&m,&stage.0)?;
 let restored=restore_checked(&dir,&m,&stage.0)?;
 publish(&restored,&dest)?;
 Ok(json!({"status":"restored","kind":"bare-mirror","destination":dest,"state_digest":m.state_digest,"refs_count":m.state.refs.len(),"coverage":coverage(&m),"verification":check_level(true)}))
}

/// An explicit local-config association only, never remote attestation.
/// Legacy schema-1 remains readable/restoreable but cannot be newly linked.
fn require_origin<'a>(m:&'a Manifest,slug:&str)->Result<&'a str>{
 let expected=normalize_repo_slug(slug).context("invalid GitHub repository slug")?;
 let actual=m.origin_repo.as_deref().context("local backup has no safe recorded GitHub origin; create a new backup from the original checkout with a canonical github.com origin")?;
 if actual!=expected{bail!("local backup origin does not match the selected GitHub owner/repository")}
 Ok(actual)
}
pub(crate) fn linked_receipt(dir:&Path,slug:&str)->Result<Value>{
 let dir=private_dir(dir)?;let m=manifest(&dir)?;let origin=require_origin(&m,slug)?;
 check_bundle(&dir,&m)?;
 Ok(json!({"relationship":"user_selected_local_git_config_origin_match","origin_repo":origin,"remote_identity_verified":false,"state_digest":m.state_digest,"bundle_hash":m.bundle_hash,"created_at":m.created_at,"local_bundle_repo_id":m.repo_id,"refs_count":m.state.refs.len(),"bundle_bytes":m.bundle_bytes}))
}
pub(crate) fn portable_receipt(dir:&Path,slug:&str)->Result<(Value,Vec<Value>)>{
 let dir=private_dir(dir)?;let m=manifest(&dir)?;let origin=require_origin(&m,slug)?;
 check_bundle(&dir,&m)?;
 let refs=m.state.refs.iter().map(|(name,id)|json!({"name":name,"object_id":id,"symbolic_target":m.state.symrefs.get(name)})).collect();
 Ok((json!({"relationship":"user_selected_local_git_config_origin_match","origin_repo":origin,"state_digest":m.state_digest,"bundle_hash":m.bundle_hash,"created_at":m.created_at,"refs_count":m.state.refs.len(),"bundle_bytes":m.bundle_bytes,"remote_identity_verified":false}),refs))
}

// These tests use disposable local repositories only. No account or network.
#[cfg(test)]mod tests{
 use super::*;
 #[test]fn canonical_origin_links_checkout_not_basename_and_legacy_remains_readable(){
  let temp=Staging::new(&std::env::temp_dir()).unwrap();
  let repo=temp.0.join("arbitrary-checkout-name");fs::create_dir(&repo).unwrap();
  git(Some(&repo),&["init","-b","main"],false).unwrap();
  git(Some(&repo),&["config","user.name","Fixture"],false).unwrap();
  git(Some(&repo),&["config","user.email","fixture@example.invalid"],false).unwrap();
  git(Some(&repo),&["commit","--allow-empty","-m","fixture"],false).unwrap();
  let store=temp.0.join("backups");let old=create(&repo,&store,None).unwrap();
  let original=Path::new(old["snapshot"].as_str().unwrap());let mut old_manifest=manifest(original).unwrap();
  // Reconstruct genuine legacy path/manifest only in the synthetic fixture.
  let legacy_name=blake3::hash(format!("{}:{}",old_manifest.repo_id,old_manifest.state_digest).as_bytes()).to_hex().to_string();
  let legacy_path=store.join(legacy_name);fs::rename(original,&legacy_path).unwrap();let old_path=legacy_path.as_path();
  old_manifest.schema=1;fs::write(old_path.join("manifest.json"),serde_json::to_vec(&old_manifest).unwrap()).unwrap();
  let old_bytes=fs::read(old_path.join("manifest.json")).unwrap();
  assert!(verify(old_path).is_ok());assert!(linked_receipt(old_path,"fixture/arbitrary-checkout-name").is_err());
  git(Some(&repo),&["config","--local","remote.origin.url","https://github.com/Fixture/RealRepo.git"],false).unwrap();
  let new=create(&repo,&store,None).unwrap();let path=Path::new(new["snapshot"].as_str().unwrap());
  assert_ne!(path,old_path);assert_eq!(new["origin_repo"],"fixture/realrepo");
  assert_eq!(fs::read(old_path.join("manifest.json")).unwrap(),old_bytes);
  let receipt=linked_receipt(path,"FIXTURE/RealRepo").unwrap();
  assert_eq!(receipt["remote_identity_verified"],false);assert_eq!(receipt["origin_repo"],"fixture/realrepo");
  assert!(linked_receipt(path,"other/realrepo").is_err());assert!(portable_receipt(path,"fixture/other").is_err());
  assert!(portable_receipt(path,"fixture/realrepo").is_ok());
  assert_eq!(create(&repo,&store,None).unwrap()["status"],"unchanged");
  for valid in ["git@github.com:Fixture/RealRepo.git","ssh://git@github.com/Fixture/RealRepo.git","ssh://github.com/Fixture/RealRepo"]{assert_eq!(origin_slug(valid).as_deref(),Some("fixture/realrepo"))}
  for invalid in ["https://user:token@github.com/Fixture/RealRepo.git","https://github.com.evil.invalid/Fixture/RealRepo","https://github.com/Fixture/RealRepo?token=x","https://github.com/Fixture/RealRepo#fragment","ssh://user@github.com/Fixture/RealRepo","https://github.com:443/Fixture/RealRepo","https://github.com/Fixture/RealRepo/extra","https://github.com/Fixture/ghp_secret"]{assert!(origin_slug(invalid).is_none())}
  git(Some(&repo),&["config","--add","remote.origin.url","git@github.com:another/repo"],false).unwrap();
  assert_eq!(local_origin(&repo).unwrap(),None);assert_eq!(create(&repo,&store,None).unwrap()["origin_repo"],Value::Null);
 }
 #[test]fn verifies_pack_not_only_its_rehashed_header(){
  let temp=Staging::new(&std::env::temp_dir()).unwrap();
  let repo=temp.0.join("repo");fs::create_dir(&repo).unwrap();
  git(Some(&repo),&["init","-b","main"],false).unwrap();
  git(Some(&repo),&["config","user.name","Fixture"],false).unwrap();
  git(Some(&repo),&["config","user.email","fixture@example.invalid"],false).unwrap();
  fs::write(repo.join("file"),"test content").unwrap();
  git(Some(&repo),&["add","file"],false).unwrap();
  git(Some(&repo),&["commit","-m","fixture"],false).unwrap();
  let store=temp.0.join("backups");let a=create(&repo,&store,None).unwrap();
  let p=Path::new(a["snapshot"].as_str().unwrap());let mut m=manifest(p).unwrap();
  assert_eq!(verify(p).unwrap()["verification"]["git_fsck"],true);
  let b=bundle_path(p);let mut bytes=fs::read(&b).unwrap();
  *bytes.last_mut().unwrap()^=1;fs::write(&b,&bytes).unwrap();
  // Recompute BLAKE3, as a damaged archive/export might carry a fresh hash.
  // Its Git pack checksum/object graph remains wrong. Header-only verification
  // really does pass here (negative control for the former implementation).
  m.bundle_hash=file_hash(&b,MAX_BUNDLE).unwrap().0;
  fs::write(p.join("manifest.json"),serde_json::to_vec_pretty(&m).unwrap()).unwrap();
  check_bundle(p,&m).unwrap();
  let old_check=Staging::new(&temp.0).unwrap();
  init_verify(p,&m,&old_check.0).unwrap();
  assert!(verify(p).is_err());
  let dest=temp.0.join("bad-restore");assert!(restore(p,&dest).is_err());assert!(!dest.exists());
  // Bad pack must not leave staging residue in the store.
  assert_eq!(fs::read_dir(store).unwrap().count(),1);
 }
}
