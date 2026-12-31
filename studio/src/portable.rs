//! Explicit selected-repository portable projection, not a private archive.
use anyhow::{Result,bail,Context};
use serde_json::{Value,json};
use std::{path::Path,fs,io::Write,os::unix::fs::OpenOptionsExt};
fn safe_text(s:&str)->bool{let l=s.to_ascii_lowercase();!["ghp_","github_pat_","gho_","ghu_","ghs_","ghr_","bearer ","private key-----"].iter().any(|p|l.contains(p))}
fn str_field(v:&Value,k:&str)->Value{v.get(k).and_then(Value::as_str).filter(|s|s.len()<=1024&&safe_text(s)).map(|s|json!(s)).unwrap_or(Value::Null)}
fn num(v:&Value,k:&str)->Value{v.get(k).and_then(Value::as_u64).map(|n|json!(n)).unwrap_or(Value::Null)}
fn flag(v:&Value,k:&str)->Value{v.get(k).and_then(Value::as_bool).map(|n|json!(n)).unwrap_or(Value::Null)}
fn release(v:&Value)->Value{
 json!({"tag":str_field(v,"tag"),"name":str_field(v,"name"),"published":str_field(v,"published"),"draft":flag(v,"draft"),"prerelease":flag(v,"prerelease"),
 "assets":v["assets"].as_array().into_iter().flatten().take(500).map(|a|json!({"name":str_field(a,"name"),"size":num(a,"size"),"downloads":num(a,"downloads")})).collect::<Vec<_>>()})
}
pub fn export(base:&Path,slug:&str,dest:&Path,include_profile:bool,allow_private:bool,archive:Option<&Path>,bundle:Option<&Path>)->Result<Value>{
 if !super::slug(slug){bail!("invalid repo slug")}
 let (raw,releases,releases_state)=if let Some(a)=archive{let (r,rel)=super::github_archive::portable_data(a,slug)?;(r,rel,"archived")}else{
  let d=super::load(base,"github")?.context("no cached GitHub repository metadata; refresh or supply archive")?;
  let r=d.data.as_array().context("invalid cache")?.iter().find(|r|r["locator"].as_str().is_some_and(|n|n.eq_ignore_ascii_case(slug))).context("selected repo not cached")?;
  let r=json!({"name":r["name"],"slug":slug,"description":r["description"],"branch":r["branch"],"updated":r["updated"],"language":r["language"],"private":r["private"],"stars":r["stars"],"archived":r["archived"]});
  let cached=super::load(base,&format!("releases:{slug}"))?.and_then(|d|d.data.as_array().cloned());
  let state=if cached.is_some(){"cached"}else{"unknown"};
  (r,cached.unwrap_or_default(),state)
 };
 if raw["private"]!=false&&!allow_private{bail!("private portable export requires explicit --allow-private")}
 let github=archive.map(|a|super::github_archive::portable_receipt(a,slug)).transpose()?;
 let releases_state=if github.as_ref().is_some_and(|r|r["release_metadata_complete"]==false){"archived_partial"}else{releases_state};
 let (git,refs)=match bundle{Some(b)=>{let (v,refs)=super::backup::portable_receipt(b,slug)?;(Some(v),refs)},None=>(archive.map(|a|super::github_archive::linked_local_receipt(a,slug)).transpose()?.flatten(),vec![])};
 let omitted_refs=refs.iter().any(|r|!r["name"].as_str().is_some_and(safe_text));
 let refs:Vec<_>=refs.into_iter().filter(|r|r["name"].as_str().is_some_and(safe_text)&&r["symbolic_target"].as_str().is_none_or(safe_text)).collect();
 let profile=if include_profile{super::load(base,"profile")?.map(|d|{let v=d.data;json!({"login":str_field(&v,"login"),"public_repos":num(&v,"public_repos"),"followers":num(&v,"followers"),"following":num(&v,"following")})})}else{None};
 let coverage=vec!["repository metadata","release tags and asset metadata only",if github.is_some(){"GitHub metadata archive receipt"}else{"no GitHub metadata archive"},if git.is_some(){"user-selected local bundle receipt and refs; remote identity not verified"}else{"no local bundle"},"no issue bodies, comments, credentials, working tree or local paths"];
 // Free-text descriptions may be sensitive; leave private repository descriptions
 // out even in an explicitly approved private export. Never project raw bodies.
 let repo=json!({"id":format!("github:{}",slug.to_ascii_lowercase()),"source":"github","coverage":{"repository":"available","releases":releases_state,"refs":if bundle.is_some()&&omitted_refs{"partial"}else if bundle.is_some(){"available"}else{"unknown"},"github_metadata":if github.is_some(){"available"}else{"unknown"},"git_bundle":if bundle.is_some(){"available"}else if git.is_some(){"receipt"}else{"unknown"}},"name":str_field(&raw,"name"),"slug":slug,"description":if raw["private"]==false{str_field(&raw,"description")}else{Value::Null},"branch":str_field(&raw,"branch"),"updated":str_field(&raw,"updated"),"language":str_field(&raw,"language"),"private":flag(&raw,"private"),"stars":num(&raw,"stars"),"archived":flag(&raw,"archived"),"releases":releases.iter().take(500).map(release).collect::<Vec<_>>(),"refs":refs,"backup":{"git_bundle":git,"github_metadata":github,"coverage":coverage}});
 let doc=json!({"schema":"git-studio.portable/1","exported_at":super::now(),"profile":profile,"repositories":[repo]});
 let bytes=serde_json::to_vec_pretty(&doc)?;if bytes.len()>8*1024*1024{bail!("portable export exceeds 8 MiB")}
 let dest=super::backup::resolve_new(dest)?;let parent=dest.parent().context("missing parent")?;super::backup::ensure_external_destination(parent)?;let stage=super::backup::Staging::new(parent)?;let tmp=stage.0.join("portable.json");
 let mut f=fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&tmp)?;f.write_all(&bytes)?;f.sync_all()?;super::backup::publish(&tmp,&dest)?;
 Ok(json!({"status":"exported","schema":"git-studio.portable/1","repository_count":1,"bytes":bytes.len(),"digest":blake3::hash(&bytes).to_hex().to_string()}))
}
