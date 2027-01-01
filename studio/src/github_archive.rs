//! Explicit, bounded read-only archive of one selected GitHub repository.
use anyhow::{Context,Result,bail};
use serde::{Deserialize,Serialize};
use serde_json::{Value,json};
use std::{collections::BTreeMap,fs::{self,File},io::{Read,Write},path::Path,process::{Command,Stdio},os::unix::fs::OpenOptionsExt};
use crate::backup::{private_dir,new_private,resolve_new,Staging,publish,ensure_external_destination,linked_receipt};
const PAGE_ITEMS:usize=100;
const PAGE_MAX:usize=5;
const PR_MAX:usize=20;
const CI_RUN_MAX:usize=20;
const REQUEST_MAX:usize=120;
const RESPONSE_MAX:usize=8*1024*1024;
const ARCHIVE_MAX:usize=64*1024*1024;
const MANIFEST_MAX:usize=2*1024*1024;

struct Reply { body:Value,etag:Option<String>,next:bool }
trait Source{fn get(&mut self,endpoint:&str)->Result<Reply>;}
struct Gh;
fn parse_reply(raw:&[u8])->Result<Reply>{
 let text=std::str::from_utf8(raw)?;
 let (header,body)=text.split_once("\r\n\r\n").or_else(||text.split_once("\n\n")).context("missing API response headers")?;
 let mut lines=header.lines();
 let status=lines.next().context("missing HTTP status")?.split_whitespace().nth(1).context("invalid status")?.parse::<u16>()?;
 if status==403||status==429{bail!("GitHub request refused or rate limited; no archive committed")}
 if status!=200{bail!("GitHub GET failed ({status}); no archive committed")}
 let mut etag=None;let mut next=false;
 for l in lines{if let Some((k,v))=l.split_once(':'){if k.eq_ignore_ascii_case("etag"){etag=Some(v.trim().to_owned())}
 if k.eq_ignore_ascii_case("link")&&v.contains("rel=\"next\""){next=true}}}
 Ok(Reply{body:serde_json::from_str(body)?,etag,next})
}
impl Source for Gh{
 fn get(&mut self,endpoint:&str)->Result<Reply>{
   let mut child=Command::new("timeout").args(["--kill-after=5s","30s","gh","api","--hostname","github.com","--method","GET","--include",endpoint])
     .env("GH_PROMPT_DISABLED","1").env("GIT_TERMINAL_PROMPT","0").env_remove("GH_DEBUG")
     .stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::null()).spawn()?;
   let mut raw=Vec::new();let read=child.stdout.take().context("missing response stream")?.take((RESPONSE_MAX+1) as u64).read_to_end(&mut raw);
   if read.is_err()||raw.len()>RESPONSE_MAX{let _=child.kill();let _=child.wait();bail!("GitHub response exceeds 8 MiB or interrupted")}
   let status=child.wait()?;
   // gh emits headers for HTTP failures too; keep rate-limit distinction when available.
   let reply=parse_reply(&raw)?;
   if !status.success(){bail!("GitHub request interrupted; no archive committed")}
   Ok(reply)
 }
}
#[derive(Clone,Debug,Serialize,Deserialize)]
struct Coverage{endpoint:String,pages:usize,items:usize,complete:bool,etags:Vec<Option<String>>}
#[derive(Serialize,Deserialize)]
struct ArchiveManifest{schema:u8,kind:String,repo:String,capture_started_at:u64,capture_finished_at:u64,state_digest:String,metadata_hash:String,metadata_bytes:u64,request_count:usize,coverage:Vec<Coverage>,limitations:Vec<String>,complete:bool,local_bundle:Option<Value>}
struct Capture{metadata:BTreeMap<String,Value>,coverage:Vec<Coverage>,requests:usize,limitations:Vec<String>,size:usize}
fn normalized_array(a:&mut [Value]){
 // Stable canonical order independent of pagination order. Preserve full records.
 a.sort_by(|x,y| {
  let key=|v:&Value|v["id"].as_u64().or_else(||v["number"].as_u64());
  key(x).cmp(&key(y)).then_with(||x["name"].as_str().cmp(&y["name"].as_str())).then_with(||x.to_string().cmp(&y.to_string()))
 });
}
impl Capture{
 fn new()->Self{Self{metadata:BTreeMap::new(),coverage:vec![],requests:0,limitations:vec![],size:0}}
 fn get(&mut self,src:&mut impl Source,path:&str)->Result<Reply>{
  if self.requests>=REQUEST_MAX{bail!("request budget exhausted unexpectedly")}
  self.requests+=1;src.get(path)
 }
 fn put(&mut self,key:&str,value:Value,c:Coverage)->Result<()>{
  self.size+=serde_json::to_vec(&value)?.len();
  if self.size>ARCHIVE_MAX{bail!("metadata archive exceeds 64 MiB; no snapshot committed")}
  if !c.complete{self.limitations.push(format!("{}: bounded partial endpoint",c.endpoint));}
  self.metadata.insert(key.to_owned(),value);self.coverage.push(c);Ok(())
 }
 fn object(&mut self,src:&mut impl Source,key:&str,path:&str)->Result<Value>{
  if self.requests>=REQUEST_MAX{self.put(key,Value::Null,Coverage{endpoint:path.into(),pages:0,items:0,complete:false,etags:vec![]})?;return Ok(Value::Null)}
  let r=self.get(src,path)?;if !r.body.is_object(){bail!("expected GitHub object")}
  self.put(key,r.body.clone(),Coverage{endpoint:path.into(),pages:1,items:1,complete:true,etags:vec![r.etag]})?;
  Ok(r.body)
 }
 fn pages(&mut self,src:&mut impl Source,key:&str,path:&str)->Result<Vec<Value>>{
  self.pages_wrapped(src,key,path,None)
 }
 // GitHub Actions list APIs wrap records with total_count. This is metadata
 // only: no logs, artifact downloads, or workflow execution endpoints.
 fn pages_wrapped(&mut self,src:&mut impl Source,key:&str,path:&str,array_key:Option<&str>)->Result<Vec<Value>>{
  let mut out=vec![];let mut etags=vec![];let mut complete=false;let mut expected=None;
  for page in 1..=PAGE_MAX{
   if self.requests>=REQUEST_MAX{break}
   let sep=if path.contains('?'){'&'}else{'?'};
   let endpoint=format!("{path}{sep}per_page={PAGE_ITEMS}&page={page}");
   let r=self.get(src,&endpoint)?;
   let a=if let Some(k)=array_key{
    let total=r.body["total_count"].as_u64().context("missing Actions total_count")?;
    if expected.is_some_and(|e|e!=total){bail!("Actions total_count changed during capture")}
    expected=Some(total);
    r.body[k].as_array().context("expected Actions page records")?
   }else{r.body.as_array().context("expected GitHub page array")?};
   if a.len()>PAGE_ITEMS{bail!("unexpected GitHub page size")}
   if array_key.is_some()&&a.iter().any(|v|v["id"].as_u64().is_none_or(|n|n==0)){bail!("invalid Actions record ID")}
   out.extend(a.iter().cloned());etags.push(r.etag);
   if !r.next{complete=true;break}
  }
  if let Some(total)=expected{
   if out.len() as u64>total{bail!("Actions capture has more records than total_count")}
   if out.len() as u64!=total{complete=false}
  }
  // Canonical sorting means changed pagination order doesn't duplicate states.
  normalized_array(&mut out);
  if out.windows(2).any(|w|w[0]["id"].is_number()&&w[0]["id"]==w[1]["id"]){bail!("duplicate GitHub item ID across pages; inconsistent capture")}
  self.put(key,json!(out),Coverage{endpoint:path.into(),pages:etags.len(),items:out.len(),complete,etags})?;
  Ok(out)
 }
}
fn slug_valid(s:&str)->bool{super::slug(s)}
fn acquire(src:&mut impl Source,slug:&str,allow_private:bool,include_ci:bool)->Result<Capture>{acquire_expected(src,slug,allow_private,include_ci,None)}
fn acquire_expected(src:&mut impl Source,slug:&str,allow_private:bool,include_ci:bool,expected_id:Option<u64>)->Result<Capture>{
 if !slug_valid(slug){bail!("invalid owner/repository slug")}
 let mut c=Capture::new();
 let actor=c.get(src,"user")?;let login=actor.body["login"].as_str().context("authenticated login unavailable")?;
 if !slug.split('/').next().unwrap_or("").eq_ignore_ascii_case(login){bail!("only currently authenticated user's repositories may be archived")}
 let prefix=format!("repos/{slug}");
 let info=c.object(src,"repository",&prefix)?;
 if !info["full_name"].as_str().is_some_and(|n|n.eq_ignore_ascii_case(slug)){bail!("repository identity mismatch")}
 if let Some(id)=expected_id{if info["id"].as_u64()!=Some(id){bail!("GitHub numeric repository identity changed before metadata capture")}}
 if info["private"]!=false&&!allow_private{bail!("private repository requires explicit --allow-private")}
 c.pages(src,"issues",&format!("{prefix}/issues?state=all&sort=created&direction=asc"))?;
 c.pages(src,"issue_comments",&format!("{prefix}/issues/comments?sort=created&direction=asc"))?;
 let pulls=c.pages(src,"pull_requests",&format!("{prefix}/pulls?state=all&sort=created&direction=asc"))?;
 c.pages(src,"pull_review_comments",&format!("{prefix}/pulls/comments?sort=created&direction=asc"))?;
 let releases=c.pages(src,"releases",&format!("{prefix}/releases"))?;
 c.pages(src,"tags",&format!("{prefix}/tags"))?;
 if include_ci{
  c.pages_wrapped(src,"actions/workflows",&format!("{prefix}/actions/workflows"),Some("workflows"))?;
  let runs=c.pages_wrapped(src,"actions/runs",&format!("{prefix}/actions/runs"),Some("workflow_runs"))?;
  if runs.len()>CI_RUN_MAX{c.limitations.push(format!("Actions job detail capped at {CI_RUN_MAX} of {} listed runs",runs.len()));}
  for run in runs.iter().take(CI_RUN_MAX){
   let n=run["id"].as_u64().filter(|n|*n>0).context("invalid Actions run ID")?;
   c.pages_wrapped(src,&format!("actions/run/{n}/jobs"),&format!("{prefix}/actions/runs/{n}/jobs?filter=all"),Some("jobs"))?;
  }
 }
 if pulls.len()>PR_MAX{c.limitations.push(format!("PR detail/reviews capped at {PR_MAX} of {} listed PRs",pulls.len()));}
 for pr in pulls.iter().take(PR_MAX){
  let n=pr["number"].as_u64().filter(|n|*n>0).context("invalid PR number")?;
  c.object(src,&format!("pull/{n}"),&format!("{prefix}/pulls/{n}"))?;
  c.pages(src,&format!("pull/{n}/reviews"),&format!("{prefix}/pulls/{n}/reviews"))?;
 }
 // The embedded assets array may be truncated; enumerate actual release asset
 // metadata (not bytes) up to the same bounded per-endpoint cap.
 if releases.len()>PR_MAX{c.limitations.push(format!("release asset lists capped at {PR_MAX} of {} releases",releases.len()));}
 for r in releases.iter().take(PR_MAX){
  let n=r["id"].as_u64().filter(|n|*n>0).context("invalid release ID")?;
  c.pages(src,&format!("release/{n}/assets"),&format!("{prefix}/releases/{n}/assets"))?;
 }
 Ok(c)
}
fn digest_bytes(b:&[u8])->String{blake3::hash(b).to_hex().to_string()}
fn valid_hash(s:&str)->bool{s.len()==64&&s.bytes().all(|b|b.is_ascii_digit()||(b'a'..=b'f').contains(&b))}
fn read_file(p:&Path,max:usize)->Result<Vec<u8>>{
 let mut f=File::from(rustix::fs::open(p,rustix::fs::OFlags::RDONLY|rustix::fs::OFlags::NOFOLLOW|rustix::fs::OFlags::NONBLOCK|rustix::fs::OFlags::CLOEXEC,rustix::fs::Mode::empty())?);
 if !f.metadata()?.is_file()||f.metadata()?.len()>max as u64{bail!("archive file invalid/oversize")}
 let mut b=vec![];(&mut f).take((max+1) as u64).read_to_end(&mut b)?;if b.len()>max{bail!("archive file oversized")}Ok(b)
}
fn manifest(dir:&Path)->Result<ArchiveManifest>{
 let d=private_dir(dir)?;let m:ArchiveManifest=serde_json::from_slice(&read_file(&d.join("github-manifest.json"),MANIFEST_MAX)?)?;
 if m.schema!=1||m.kind!="github-metadata"||!slug_valid(&m.repo)||!valid_hash(&m.state_digest)||!valid_hash(&m.metadata_hash)||m.metadata_bytes>ARCHIVE_MAX as u64{bail!("invalid GitHub archive manifest")}
 Ok(m)
}
fn state_digest(metadata:&BTreeMap<String,Value>,coverage:&[Coverage],limitations:&[String],bundle:&Option<Value>)->Result<String>{
 let c:Vec<_>=coverage.iter().map(|x|json!({"endpoint":x.endpoint,"complete":x.complete,"items":x.items})).collect();
 Ok(digest_bytes(&serde_json::to_vec(&json!({"schema":1,"metadata":metadata,"coverage":c,"limitations":limitations,"local_bundle":bundle}))?))
}
fn validate(dir:&Path,m:&ArchiveManifest)->Result<()>{
 let b=read_file(&dir.join("github-metadata.json"),ARCHIVE_MAX)?;
 if b.len() as u64!=m.metadata_bytes||digest_bytes(&b)!=m.metadata_hash{bail!("archive metadata integrity mismatch")}
 let data:BTreeMap<String,Value>=serde_json::from_slice(&b)?;
 if state_digest(&data,&m.coverage,&m.limitations,&m.local_bundle)?!=m.state_digest{bail!("archive state digest mismatch")}
 if m.complete!=m.limitations.is_empty()||m.complete&&m.coverage.iter().any(|c|!c.complete){bail!("archive coverage summary inconsistent")}
 Ok(())
}
fn write_file(p:&Path,b:&[u8])->Result<()>{
 let mut f=fs::OpenOptions::new().create_new(true).write(true).mode(0o600).open(p)?;f.write_all(b)?;f.sync_all()?;Ok(())
}
fn create_with(src:&mut impl Source,slug:&str,store:&Path,allow_private:bool,bundle:Option<Value>,include_ci:bool)->Result<Value>{
 create_with_expected(src,slug,store,allow_private,bundle,include_ci,None)
}
fn create_with_expected(src:&mut impl Source,slug:&str,store:&Path,allow_private:bool,bundle:Option<Value>,include_ci:bool,expected_id:Option<u64>)->Result<Value>{
 // Validate destination policy before requests, without creating any store.
 if fs::symlink_metadata(store).is_ok(){let d=private_dir(store)?;ensure_external_destination(&d)?;}else{let d=resolve_new(store)?;ensure_external_destination(d.parent().context("missing parent")?)?;}
 let started=super::now();let c=if expected_id.is_some(){acquire_expected(src,slug,allow_private,include_ci,expected_id)?}else{acquire(src,slug,allow_private,include_ci)?};
 let finished=super::now();let state_digest=state_digest(&c.metadata,&c.coverage,&c.limitations,&bundle)?;
 let data=serde_json::to_vec(&c.metadata)?;if data.len()>ARCHIVE_MAX{bail!("metadata archive exceeds 64 MiB")}
 let hash=digest_bytes(&data);
 let store=if fs::symlink_metadata(store).is_ok(){private_dir(store)?}else{let d=resolve_new(store)?;ensure_external_destination(d.parent().context("missing parent")?)?;new_private(&d)?;d};
 ensure_external_destination(&store)?;
 let dest=store.join(digest_bytes(format!("github:{}:{state_digest}",slug.to_ascii_lowercase()).as_bytes()));
 if fs::symlink_metadata(&dest).is_ok(){let m=manifest(&dest)?;validate(&dest,&m)?;if m.state_digest!=state_digest||!m.repo.eq_ignore_ascii_case(slug){bail!("existing archive identity mismatch")}
 return Ok(json!({"status":"unchanged","snapshot":dest,"state_digest":state_digest,"checked_at":finished,"capture_finished_at":m.capture_finished_at,"complete":m.complete,"request_count":c.requests,"limitations":m.limitations,"metadata_bytes":m.metadata_bytes}))
 }
 let stage=Staging::new(&store)?;let snap=stage.0.join("snapshot");new_private(&snap)?;
 let m=ArchiveManifest{schema:1,kind:"github-metadata".into(),repo:slug.to_owned(),capture_started_at:started,capture_finished_at:finished,state_digest:state_digest.clone(),metadata_hash:hash.clone(),metadata_bytes:data.len() as u64,request_count:c.requests,complete:c.limitations.is_empty(),coverage:c.coverage,limitations:c.limitations,local_bundle:bundle};
 let mb=serde_json::to_vec_pretty(&m)?;if mb.len()>MANIFEST_MAX{bail!("manifest too large")}
 write_file(&snap.join("github-metadata.json"),&data)?;write_file(&snap.join("github-manifest.json"),&mb)?;
 validate(&snap,&m)?;File::open(&snap)?.sync_all()?;publish(&snap,&dest)?;
 Ok(json!({"status":"created","snapshot":dest,"state_digest":state_digest,"metadata_hash":hash,"metadata_bytes":m.metadata_bytes,"capture_finished_at":finished,"complete":m.complete,"request_count":m.request_count,"limitations":m.limitations,"local_bundle":m.local_bundle}))
}
pub fn create(slug:&str,store:&Path,allow_private:bool,bundle:Option<&Path>,include_ci:bool)->Result<Value>{
 let bundle=bundle.map(|p|linked_receipt(p,slug)).transpose()?;
 create_with(&mut Gh,slug,store,allow_private,bundle,include_ci)
}
// Remote backup reuses the same bounded GET implementation, but also
// imposes an overall metadata acquisition deadline.
struct DeadlineSource{until:std::time::Instant}
impl Source for DeadlineSource{
 fn get(&mut self,endpoint:&str)->Result<Reply>{
  if std::time::Instant::now()>=self.until{bail!("GitHub metadata time budget reached")}
  let result=Gh.get(endpoint)?;
  if std::time::Instant::now()>=self.until{bail!("GitHub metadata time budget reached")}
  Ok(result)
 }
}
pub(crate) fn remote_plan(slug:&str,allow_private:bool)->Result<super::remote_backup::Plan>{
 let mut gh=Gh;
 let actor=gh.get("user")?.body;
 if !actor["login"].as_str().is_some_and(|login|slug.split('/').next().is_some_and(|owner|owner.eq_ignore_ascii_case(login))){bail!("only currently authenticated user repositories may be backed up")}
 let info=gh.get(&format!("repos/{slug}"))?.body;
 super::remote_backup::plan(slug,&actor,&info,allow_private)
}
pub(crate) fn capture_remote_metadata(slug:&str,store:&Path,allow_private:bool,bundle:&Path,include_ci:bool,github_id:u64)->Result<Value>{
 let receipt=linked_receipt(bundle,slug)?;
 create_with_expected(&mut DeadlineSource{until:std::time::Instant::now()+std::time::Duration::from_secs(300)},slug,store,allow_private,Some(receipt),include_ci,Some(github_id))
}
pub fn list(store:&Path)->Result<Value>{
 let store=private_dir(store)?;let mut out=vec![];
 for e in fs::read_dir(store)?{let e=e?;if out.len()>=1000{bail!("archive listing exceeds 1000 entries")}if !valid_hash(&e.file_name().to_string_lossy())||!e.file_type()?.is_dir(){continue}
 if let Ok(m)=manifest(&e.path()){out.push(json!({"snapshot":e.path(),"repo_name":m.repo,"created_at":m.capture_finished_at,"state_digest":m.state_digest,"metadata_bytes":m.metadata_bytes,"complete":m.complete,"limitations":m.limitations,"endpoint_count":m.coverage.len(),"request_count":m.request_count,"local_bundle":m.local_bundle,"archive_type":"github-metadata"}));}}
 out.sort_by_key(|x|std::cmp::Reverse(x["created_at"].as_u64()));Ok(json!(out))
}
pub fn verify(dir:&Path)->Result<Value>{let dir=private_dir(dir)?;let m=manifest(&dir)?;validate(&dir,&m)?;Ok(json!({"status":"verified","state_digest":m.state_digest,"metadata_hash":m.metadata_hash,"complete":m.complete,"coverage":m.coverage,"limitations":m.limitations,"local_bundle":m.local_bundle}))}

pub(crate) fn portable_receipt(dir:&Path,slug:&str)->Result<Value>{
 let m=manifest(dir)?;if !m.repo.eq_ignore_ascii_case(slug){bail!("archive belongs to a different repository")}
 validate(dir,&m)?;
 let release_metadata_complete=m.coverage.iter().filter(|c|c.endpoint.contains("/releases")).all(|c|c.complete)&&!m.limitations.iter().any(|x|x.starts_with("release asset lists capped"));
 Ok(json!({"state_digest":m.state_digest,"metadata_hash":m.metadata_hash,"capture_finished_at":m.capture_finished_at,"complete":m.complete,"endpoint_count":m.coverage.len(),"metadata_bytes":m.metadata_bytes,"limitations":m.limitations,"release_metadata_complete":release_metadata_complete}))
}
#[cfg(test)]mod tests{
 use super::*;
 struct Fake{calls:usize,revision:u64,fail_at:Option<usize>,many_pages:bool,private:bool,flip_order:bool,ci_total:u64,paths:Vec<String>}
 impl Source for Fake{
  fn get(&mut self,path:&str)->Result<Reply>{
   self.paths.push(path.to_owned());self.calls+=1;if self.fail_at==Some(self.calls){bail!("rate limited or interrupted")}
   let mut next=false;
   let body=if path=="user"{json!({"login":"fixture"})}
   else if path=="repos/fixture/sample"{json!({"full_name":"fixture/sample","private":self.private,"updated":self.revision})}
   else if path.contains("/actions/workflows?"){json!({"total_count":1,"workflows":[{"id":81,"name":"Fixture CI"}]})}
   else if path.contains("/actions/runs?"){json!({"total_count":self.ci_total,"workflow_runs":[{"id":82,"status":"completed","conclusion":"success"}]})}
   else if path.contains("/actions/runs/82/jobs?"){json!({"total_count":1,"jobs":[{"id":83,"name":"test","conclusion":"success"}]})}
   else if path.contains("/issues?"){
    let page=path.rsplit("page=").next().unwrap().parse::<u64>()?;
    next=self.many_pages||page==1;
    let mut a=vec![json!({"id":page*100+1,"number":page*100+1}),json!({"id":page*100+2,"number":page*100+2})];
    if self.flip_order{a.reverse()}json!(a)
   }else if path=="repos/fixture/sample/pulls/7"{json!({"number":7,"state":"closed","merged":true})}
   else if path.contains("/pulls?"){json!([{"id":77,"number":7}])}
   else if path.contains("/releases?"){json!([{"id":99,"tag_name":"v1"}])}
   else if path.contains("/reviews?"){json!([{"id":123,"state":"APPROVED"}])}
   else if path.contains("/assets?"){json!([{"id":456,"name":"test.zip","size":123}])}
   else{json!([])};
   Ok(Reply{body,etag:Some(format!("\"capture-{}\"",self.calls)),next})
  }
 }
 struct Tmp(std::path::PathBuf);impl Tmp{fn new()->Self{let p=std::env::temp_dir().join(format!("github-archive-{}-{}",std::process::id(),std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));fs::create_dir(&p).unwrap();Self(p)}}impl Drop for Tmp{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
 fn fake()->Fake{Fake{calls:0,revision:1,fail_at:None,many_pages:false,private:false,flip_order:false,ci_total:1,paths:vec![]}}
 #[test]fn pages_and_dedup(){
  let t=Tmp::new();let store=t.0.join("store");let mut f=fake();let a=create_with(&mut f,"fixture/sample",&store,false,None,false).unwrap();
  assert_eq!(a["status"],"created");assert_eq!(a["complete"],true);
  let p=Path::new(a["snapshot"].as_str().unwrap());let m=manifest(p).unwrap();assert!(m.coverage.iter().any(|c|c.endpoint.contains("/issues?")&&c.pages==2&&c.items==4));
  assert!(m.coverage.iter().any(|c|c.endpoint.contains("/pulls/7/reviews")&&c.complete));
  assert!(m.coverage.iter().any(|c|c.endpoint.contains("/releases/99/assets")&&c.complete));
  let mut f=fake();f.flip_order=true;let b=create_with(&mut f,"fixture/sample",&store,false,None,false).unwrap();assert_eq!(b["status"],"unchanged");
  assert_eq!(list(&store).unwrap().as_array().unwrap().len(),1);
  let mut f=fake();f.revision=2;let b=create_with(&mut f,"fixture/sample",&store,false,None,false).unwrap();assert_ne!(a["state_digest"],b["state_digest"]);assert_eq!(list(&store).unwrap().as_array().unwrap().len(),2);
  fs::write(p.join("github-metadata.json"),"{}").unwrap();assert!(verify(p).is_err());let mut f=fake();assert!(create_with(&mut f,"fixture/sample",&store,false,None,false).is_err());assert_eq!(fs::read_to_string(p.join("github-metadata.json")).unwrap(),"{}");
 }
 #[test]fn bounded_fail_closed(){
  let t=Tmp::new();let store=t.0.join("store");
  let mut f=fake();f.fail_at=Some(5);assert!(create_with(&mut f,"fixture/sample",&store,false,None,false).is_err());assert!(!store.exists());
  let mut f=fake();f.private=true;assert!(create_with(&mut f,"fixture/sample",&store,false,None,false).is_err());assert!(!store.exists());
  let mut f=fake();f.many_pages=true;let a=create_with(&mut f,"fixture/sample",&store,false,None,false).unwrap();assert_eq!(a["complete"],false);
  let p=Path::new(a["snapshot"].as_str().unwrap());let m=manifest(p).unwrap();assert!(m.coverage.iter().any(|c|c.pages==PAGE_MAX&&!c.complete));
  let old=fs::read(p.join("github-metadata.json")).unwrap();let mut f=fake();f.fail_at=Some(6);assert!(create_with(&mut f,"fixture/sample",&store,false,None,false).is_err());assert_eq!(old,fs::read(p.join("github-metadata.json")).unwrap());
  assert_eq!(list(&store).unwrap().as_array().unwrap().len(),1);
 }
 #[test]fn actions_metadata_opt_in_and_partial(){
  let t=Tmp::new();let store=t.0.join("store");
  let mut f=fake();let old=create_with(&mut f,"fixture/sample",&store,false,None,false).unwrap();
  assert!(f.paths.iter().all(|p|!p.contains("/actions/")));
  let mut f=fake();let fresh=create_with(&mut f,"fixture/sample",&store,false,None,true).unwrap();
  assert_ne!(old["state_digest"],fresh["state_digest"]);assert_eq!(fresh["complete"],true);
  let p=Path::new(fresh["snapshot"].as_str().unwrap());
  let m=manifest(p).unwrap();
  assert!(m.coverage.iter().any(|c|c.endpoint.contains("/actions/workflows")&&c.items==1&&c.complete));
  assert!(m.coverage.iter().any(|c|c.endpoint.contains("/actions/runs/82/jobs")&&c.items==1&&c.complete));
  assert_eq!(inspect(p,"actions/run/82/jobs").unwrap()[0]["conclusion"],"success");
  assert!(f.paths.iter().all(|p|!p.contains("/logs")&&!p.contains("/artifacts")&&!p.contains("/secrets")));
  let mut f=fake();f.ci_total=2;let part=create_with(&mut f,"fixture/sample",&store,false,None,true).unwrap();
  assert_eq!(part["complete"],false);
  let p=Path::new(part["snapshot"].as_str().unwrap());
  let m=manifest(p).unwrap();assert!(m.coverage.iter().any(|c|c.endpoint.ends_with("/actions/runs")&&!c.complete));
  assert!(verify(p).is_ok());
 }
 #[test]fn parse_http(){
  let r=parse_reply(b"HTTP/2 200 OK\r\nETag: abc\r\nLink: <x>; rel=\"next\"\r\n\r\n[]").unwrap();assert_eq!(r.etag.as_deref(),Some("abc"));assert!(r.next);
  assert!(parse_reply(b"HTTP/2 429 Too Many Requests\n\n{}").is_err());assert!(parse_reply(b"HTTP/2 200 OK\n\n{").is_err());
 }
}

pub(crate) fn portable_data(dir:&Path,slug:&str)->Result<(Value,Vec<Value>)>{
 let m=manifest(dir)?;if !m.repo.eq_ignore_ascii_case(slug){bail!("archive belongs to a different repository")}
 validate(dir,&m)?;
 let data:BTreeMap<String,Value>=serde_json::from_slice(&read_file(&dir.join("github-metadata.json"),ARCHIVE_MAX)?)?;
 let repo=data.get("repository").context("archive lacks repository metadata")?;
 let r=super::field;
 let repo=json!({"name":r(repo,"name"),"slug":r(repo,"full_name"),"description":r(repo,"description"),"branch":r(repo,"default_branch"),"updated":r(repo,"updated_at"),"language":r(repo,"language"),"private":repo["private"],"stars":repo["stargazers_count"],"archived":repo["archived"]});
 let releases=data.get("releases").and_then(Value::as_array).into_iter().flatten().map(|r|{
  let assets=r["id"].as_u64().and_then(|id|data.get(&format!("release/{id}/assets"))).and_then(Value::as_array).or_else(||r["assets"].as_array());
  json!({"tag":r["tag_name"],"name":r["name"],"published":r["published_at"],"draft":r["draft"],"prerelease":r["prerelease"],"assets":assets.into_iter().flatten().map(|a|json!({"name":a["name"],"size":a["size"],"downloads":a["download_count"]})).collect::<Vec<_>>()})
 }).collect();
 Ok((repo,releases))
}

/// Explicit local read only. This can contain private GitHub content and is
/// deliberately separate from portable projections.
pub fn inspect(dir:&Path,key:&str)->Result<Value>{
 let m=manifest(dir)?;validate(dir,&m)?;
 let data:BTreeMap<String,Value>=serde_json::from_slice(&read_file(&dir.join("github-metadata.json"),ARCHIVE_MAX)?)?;
 if key=="--keys"{return Ok(json!(data.keys().collect::<Vec<_>>()))}
 data.get(key).cloned().context("unknown archive endpoint key")
}
pub(crate) fn linked_local_receipt(dir:&Path,slug:&str)->Result<Option<Value>>{
 let m=manifest(dir)?;if !m.repo.eq_ignore_ascii_case(slug){bail!("archive belongs to a different repo")}
 Ok(m.local_bundle.map(|r|{let configured=r["relationship"]=="user_selected_local_git_config_origin_match"&&r["origin_repo"].as_str().is_some_and(|s|s.eq_ignore_ascii_case(slug));json!({"relationship":if configured{"user_selected_local_git_config_origin_match"}else{"legacy_or_unknown_local_bundle_relationship"},"origin_repo":if configured{Some(slug.to_ascii_lowercase())}else{None},"state_digest":r["state_digest"],"bundle_hash":r["bundle_hash"],"created_at":r["created_at"],"refs_count":r["refs_count"],"bundle_bytes":r["bundle_bytes"],"remote_identity_verified":false,"receipt_only":true})}))
}
