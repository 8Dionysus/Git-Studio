package work.maister.gitstudio

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*

private enum class Page(val title:Int,val icon:ImageVector){Repositories(R.string.repositories,Icons.repos),Profile(R.string.profile,Icons.profile),Snapshots(R.string.snapshots,Icons.archive),GitHub(R.string.gh_page,Icons.branch)}
private enum class Order(val title:Int){Fresh(R.string.sort_fresh),Name(R.string.sort_name),Language(R.string.sort_language),Stars(R.string.sort_stars)}
private enum class Source(val title:Int){All(R.string.filter_all),Github(R.string.source_github),Local(R.string.source_local)}
private enum class Detail(val title:Int){Overview(R.string.overview),Releases(R.string.releases),Refs(R.string.refs),Backups(R.string.backups)}
private data class Notice(val title:Int,val detail:String?=null,val error:Boolean=false)

@Composable
internal fun StudioScreen(store:SnapshotStore){
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    var stored by remember{mutableStateOf(Stored(null,null,emptyList()))}
    var busy by remember{mutableStateOf(true)}
    var notice by remember{mutableStateOf<Notice?>(null)}
    var page by rememberSaveable{mutableStateOf(if(BuildConfig.GITHUB_CLIENT_ID.isNotBlank())Page.GitHub else Page.Repositories)}
    var selected by rememberSaveable{mutableStateOf<String?>(null)}
    var searchOpen by rememberSaveable{mutableStateOf(false)}
    var query by rememberSaveable{mutableStateOf("")}
    var order by rememberSaveable{mutableStateOf(Order.Fresh)}
    var source by rememberSaveable{mutableStateOf(Source.All)}
    var menu by remember{mutableStateOf(false)}
    val snapshot=stored.snapshot
    val selectedRepo=snapshot?.repositories?.firstOrNull{it.key==selected}
    fun update(data:Stored){
        stored=data
        if(selected!=null&&data.snapshot?.repositories?.none{it.key==selected}!=false)selected=null
    }
    LaunchedEffect(Unit){
        try{
            update(withContext(Dispatchers.IO){store.load()})
            if(stored.recovered)notice=Notice(R.string.fallback,error=true)
        }catch(_:Exception){notice=Notice(R.string.load_failed,error=true)}
        finally{busy=false}
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null&&!busy){
            busy=true;notice=null
            scope.launch{
                try{
                    val data=withContext(Dispatchers.IO){
                        val input=context.contentResolver.openInputStream(uri)?:error("Selected file is unavailable")
                        input.use{store.importSnapshot(it)}
                    }
                    val hadPrevious=stored.history.isNotEmpty()
                    update(data);selected=null;page=Page.Repositories;query="";searchOpen=false;source=Source.All
                    notice=Notice(if(hadPrevious)R.string.imported else R.string.first_imported)
                }catch(e:CancellationException){throw e}catch(e:Exception){
                    notice=Notice(R.string.import_failed,null,true)
                }finally{busy=false}
            }
        }
    }
    fun choose(){picker.launch(arrayOf("application/json","text/plain","application/octet-stream","*/*"))}
    fun selectHistory(entry:HistoryEntry){
        if(busy)return
        busy=true;notice=null
        scope.launch{
            try{
                update(withContext(Dispatchers.IO){store.select(entry.digest)})
                selected=null;page=Page.Repositories;query="";source=Source.All
                notice=Notice(R.string.selected_snapshot)
            }catch(e:CancellationException){throw e}catch(_:Exception){notice=Notice(R.string.select_failed,error=true)}
            finally{busy=false}
        }
    }
    BackHandler(selectedRepo!=null||searchOpen){
        if(selectedRepo!=null)selected=null else{searchOpen=false;query=""}
    }
    val t=LocalTones.current
    Surface(Modifier.fillMaxSize(),color=t.ground){
        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()){
            Row(Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically){
                if(selectedRepo!=null)IconButton(onClick={selected=null}){Icon(Icons.back,stringResource(R.string.back))}
                Column(Modifier.weight(1f)){
                    Text(if(selectedRepo!=null)selectedRepo.name else stringResource(page.title),fontSize=30.sp,fontWeight=FontWeight.Medium,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                    Text(if(snapshot!=null&&page!=Page.GitHub)"Git Studio · "+stringResource(R.string.offline) else "Git Studio",color=t.soft,fontSize=13.sp)
                }
                if(page==Page.Repositories&&selectedRepo==null&&snapshot!=null){
                    IconButton(onClick={searchOpen=!searchOpen;if(!searchOpen)query=""}){Icon(if(searchOpen)Icons.close else Icons.search,stringResource(if(searchOpen)R.string.close else R.string.search))}
                }
                if(page!=Page.GitHub)IconButton(enabled=!busy,onClick={choose()}){Icon(Icons.importFile,stringResource(if(snapshot==null)R.string.import_snapshot else R.string.refresh),tint=t.accent)}
            }
            if(stored.active!=null&&page!=Page.GitHub){
                Row(Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically){
                    Icon(Icons.clock,null,Modifier.size(16.dp),tint=t.soft)
                    Spacer(Modifier.width(7.dp))
                    Text(stringResource(R.string.exported_at)+" · "+stamp(snapshot?.exportedAt),fontSize=12.sp,color=t.soft)
                }
            }
            if(busy){LinearProgressIndicator(Modifier.fillMaxWidth());Text(stringResource(if(snapshot==null)R.string.loading else R.string.validating),fontSize=12.sp,color=t.soft,modifier=Modifier.padding(horizontal=20.dp,vertical=5.dp))}
            notice?.let{n->
                Card(Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=4.dp),colors=CardDefaults.cardColors(containerColor=if(n.error)t.bad.copy(alpha=.12f) else t.accent.copy(alpha=.09f))){
                    Row(Modifier.padding(10.dp),verticalAlignment=Alignment.CenterVertically){
                        Column(Modifier.weight(1f)){
                            Text(stringResource(n.title),fontSize=13.sp,color=if(n.error)t.bad else t.ink)
                            n.detail?.let{Text(it,fontSize=11.sp,color=t.soft,maxLines=2,overflow=TextOverflow.Ellipsis)}
                        }
                        IconButton(onClick={notice=null},modifier=Modifier.size(34.dp)){Icon(Icons.close,stringResource(R.string.close),Modifier.size(15.dp))}
                    }
                }
            }
            if(page==Page.GitHub){Box(Modifier.weight(1f)){GithubScreen()}}else if(snapshot==null && page!=Page.Snapshots){
                Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp),contentAlignment=Alignment.Center){
                    Column(horizontalAlignment=Alignment.Start,verticalArrangement=Arrangement.spacedBy(13.dp)){
                        Box(Modifier.size(54.dp).background(t.raised,RoundedCornerShape(17.dp)),contentAlignment=Alignment.Center){Icon(Icons.archive,null,Modifier.size(29.dp),tint=t.accent)}
                        Text(stringResource(R.string.no_snapshot),fontSize=24.sp,fontWeight=FontWeight.Medium)
                        Text(stringResource(R.string.empty_description),color=t.soft)
                        Text(stringResource(R.string.empty_detail),style=MaterialTheme.typography.bodySmall,color=t.soft)
                        Button(enabled=!busy,onClick={choose()}){Icon(Icons.importFile,null,Modifier.size(18.dp));Spacer(Modifier.width(8.dp));Text(stringResource(R.string.import_snapshot))}
                        if(BuildConfig.GITHUB_CLIENT_ID.isNotBlank())OutlinedButton(onClick={page=Page.GitHub}){Text(stringResource(R.string.gh_sign_in))}
                    }
                }
            }else if(selectedRepo!=null){
                Box(Modifier.weight(1f)){RepoDetail(selectedRepo)}
            }else when(page){
                Page.Repositories->Column(Modifier.weight(1f)){
                    if(searchOpen)OutlinedTextField(query,{query=it},singleLine=true,placeholder={Text(stringResource(R.string.search))},
                        leadingIcon={Icon(Icons.search,null)},modifier=Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=5.dp))
                    Row(Modifier.fillMaxWidth().padding(horizontal=20.dp),verticalAlignment=Alignment.CenterVertically){
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                            Source.entries.forEach{f->FilterChip(selected=source==f,onClick={source=f},label={Text(stringResource(f.title))})}
                        }
                        Box{
                            IconButton(onClick={menu=true}){Icon(Icons.sort,stringResource(R.string.sort))}
                            DropdownMenu(expanded=menu,onDismissRequest={menu=false}){
                                Order.entries.forEach{o->DropdownMenuItem(text={Text(stringResource(o.title))},onClick={order=o;menu=false})}
                            }
                        }
                    }
                    RepositoryList(snapshot?.repositories.orEmpty(),query,order,source,onOpen={selected=it.key})
                }
                Page.Profile->Box(Modifier.weight(1f)){ProfileScreen(snapshot!!)}
                Page.Snapshots->Box(Modifier.weight(1f)){HistoryScreen(stored,busy,onImport={choose()},onSelect={selectHistory(it)})}
                Page.GitHub->Unit
            }
            if(selectedRepo==null){
                Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=8.dp).background(t.card,RoundedCornerShape(24.dp)).padding(5.dp),horizontalArrangement=Arrangement.SpaceEvenly){
                    Page.entries.forEach{p->
                        Column(Modifier.weight(1f).background(if(page==p)t.raised else androidx.compose.ui.graphics.Color.Transparent,RoundedCornerShape(19.dp))
                            .clickable{page=p;selected=null}.padding(vertical=10.dp),horizontalAlignment=Alignment.CenterHorizontally){
                            Icon(p.icon,stringResource(p.title),Modifier.size(22.dp),tint=if(page==p)t.accent else t.soft)
                            Text(stringResource(p.title),fontSize=11.sp,color=if(page==p)t.accent else t.soft,maxLines=1)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun sourceName(source:String?)=stringResource(when(source){"github"->R.string.source_github;"local"->R.string.source_local;"both"->R.string.source_both;else->R.string.unknown})
@Composable private fun statusName(status:String?)=stringResource(when(status){"available"->R.string.available;"cached"->R.string.cached;"archived"->R.string.archived_source;"archived_partial","partial"->R.string.partial;"receipt"->R.string.receipt_only_short;else->R.string.not_included})
@Composable private fun Small(text:String,modifier:Modifier=Modifier){Text(text,modifier,fontSize=12.sp,color=LocalTones.current.soft)}
@Composable private fun CardBox(content:@Composable ColumnScope.()->Unit){
    val t=LocalTones.current
    Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(17.dp),colors=CardDefaults.cardColors(containerColor=t.card)){
        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(7.dp),content=content)
    }
}
@Composable private fun PairLine(label:String,value:String?){
    if(value==null)return
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.Top){
        Small(label,Modifier.weight(.46f));Text(value,Modifier.weight(.54f),fontSize=13.sp)
    }
}
@Composable private fun Header(text:String){Text(text,fontSize=18.sp,fontWeight=FontWeight.Medium,modifier=Modifier.padding(top=7.dp))}
@Composable private fun Missing(){Text(stringResource(R.string.not_included),color=LocalTones.current.soft,modifier=Modifier.padding(vertical=18.dp))}
@Composable private fun RepositoryList(repos:List<Repo>,query:String,order:Order,source:Source,onOpen:(Repo)->Unit){
    val t=LocalTones.current
    val shown=remember(repos,query,order,source){
        val q=query.trim().lowercase()
        val filtered=repos.filter{r->
            (source==Source.All||source==Source.Github&&r.source in listOf("github","both")||source==Source.Local&&r.source in listOf("local","both")) &&
            (q.isEmpty()||listOfNotNull(r.name,r.slug,r.description,r.language,r.branch).any{q in it.lowercase()})
        }
        when(order){
            Order.Fresh->filtered.sortedWith(compareByDescending<Repo>{timeSort(it.updated)}.thenBy{it.name.lowercase()})
            Order.Name->filtered.sortedBy{it.name.lowercase()}
            Order.Language->filtered.sortedWith(compareBy<Repo>{it.language?.lowercase()?:"\uffff"}.thenBy{it.name.lowercase()})
            Order.Stars->filtered.sortedWith(compareByDescending<Repo>{it.stars?:Long.MIN_VALUE}.thenBy{it.name.lowercase()})
        }
    }
    Small("${shown.size} / ${repos.size} · "+stringResource(R.string.captured)+" · "+stringResource(order.title),Modifier.padding(horizontal=20.dp,vertical=8.dp))
    if(shown.isEmpty())Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){Text(stringResource(R.string.empty_repos),color=t.soft)}
    else LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(horizontal=20.dp,vertical=6.dp),verticalArrangement=Arrangement.spacedBy(9.dp)){
        items(shown,key={it.key}){r->
            Card(Modifier.fillMaxWidth().clickable{onOpen(r)},shape=RoundedCornerShape(17.dp),colors=CardDefaults.cardColors(containerColor=t.card)){
                Row(Modifier.padding(13.dp),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically){
                    Box(Modifier.size(41.dp).background(t.raised,RoundedCornerShape(12.dp)),contentAlignment=Alignment.Center){Icon(Icons.repos,null,Modifier.size(23.dp),tint=t.accent)}
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)){
                        Text(r.name,fontWeight=FontWeight.Medium,fontSize=17.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                        r.slug?.let{Small(it)}
                        if(!r.description.isNullOrBlank())Text(r.description,fontSize=12.sp,color=t.soft,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Small(listOfNotNull(sourceName(r.source),r.language,r.branch,r.stars?.let{"☆ $it"},r.isPrivate?.let{stringResource(if(it)R.string.private_repo else R.string.public_repo)}).joinToString(" · "))
                    }
                }
            }
        }
    }
}
@Composable internal fun RepoDetail(repo:Repo){
    var detail by remember(repo.key){mutableStateOf(Detail.Overview)}
    Column(Modifier.fillMaxSize()){
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal=20.dp),horizontalArrangement=Arrangement.spacedBy(6.dp)){
            Detail.entries.forEach{d->FilterChip(selected=detail==d,onClick={detail=d},label={Text(stringResource(d.title))})}
        }
        when(detail){
            Detail.Overview->LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                item{
                    CardBox{
                        repo.slug?.let{Text(it,color=LocalTones.current.accent,fontWeight=FontWeight.Medium)}
                        repo.description?.takeIf{it.isNotBlank()}?.let{Text(it)}
                        PairLine(stringResource(R.string.branch),repo.branch)
                        PairLine(stringResource(R.string.language),repo.language)
                        PairLine(stringResource(R.string.updated),stampIso(repo.updated))
                        PairLine(stringResource(R.string.stars),repo.stars?.toString())
                        PairLine(stringResource(R.string.repository_metadata),sourceName(repo.source))
                        repo.isPrivate?.let{Text(stringResource(if(it)R.string.private_repo else R.string.public_repo),fontSize=12.sp)}
                        if(repo.archived==true)Small(stringResource(R.string.archived))
                    }
                }
                item{Header(stringResource(R.string.coverage))}
                item{
                    CardBox{
                        PairLine(stringResource(R.string.repository_metadata),statusName(repo.coverage.repository))
                        PairLine(stringResource(R.string.releases),statusName(repo.coverage.releases))
                        PairLine(stringResource(R.string.refs),statusName(repo.coverage.refs))
                        PairLine(stringResource(R.string.git_bundle),statusName(repo.coverage.gitBundle))
                        PairLine(stringResource(R.string.github_metadata),statusName(repo.coverage.githubMetadata))
                    }
                }
                item{Small(stringResource(R.string.capture_notice))}
            }
            Detail.Releases->ReleaseList(repo)
            Detail.Refs->RefList(repo)
            Detail.Backups->BackupDetails(repo)
        }
    }
}
@Composable private fun ReleaseList(repo:Repo){
    var expanded by remember(repo.key){mutableIntStateOf(-1)}
    val releases=repo.releases.orEmpty()
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
        item{Small(stringResource(R.string.coverage)+" · "+statusName(repo.coverage.releases))}
        if(releases.isEmpty())item{if(repo.coverage.releases in listOf("cached","archived","archived_partial"))Text(stringResource(R.string.empty_releases),color=LocalTones.current.soft) else Missing()}
        releases.forEachIndexed{idx,r->
            item(key="release-$idx"){
                CardBox{
                    Text(r.name?.takeIf{it.isNotBlank()}?:r.tag?:"—",fontWeight=FontWeight.Medium,fontSize=17.sp)
                    if(r.name!=null&&r.tag!=null&&r.name!=r.tag)Text(r.tag,color=LocalTones.current.accent)
                    stampIso(r.published)?.let{Small(it)}
                    if(r.draft==true||r.prerelease==true)Small(listOfNotNull(if(r.draft==true)stringResource(R.string.draft) else null,if(r.prerelease==true)stringResource(R.string.prerelease) else null).joinToString(" · "))
                    if(r.assets!=null){
                        TextButton(onClick={expanded=if(expanded==idx)-1 else idx}){Text(stringResource(if(expanded==idx)R.string.hide_assets else R.string.show_assets)+" · "+r.assets.size)}
                    }else Small(stringResource(R.string.not_included))
                }
            }
            if(expanded==idx)itemsIndexed(r.assets.orEmpty(),key={n,_->"release-$idx-asset-$n"}){_,a->
                CardBox{Text(a.name?:"—",fontSize=14.sp);Small(listOfNotNull(a.size?.let(::sizeText),a.downloads?.let{"$it "+stringResource(R.string.downloads)}).joinToString(" · "))}
            }
        }
    }
}
@Composable private fun RefList(repo:Repo){
    val refs=repo.refs.orEmpty()
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(9.dp)){
        item{Small(stringResource(R.string.coverage)+" · "+statusName(repo.coverage.refs))}
        if(refs.isEmpty())item{if(repo.coverage.refs in listOf("available","partial"))Text(stringResource(R.string.empty_refs),color=LocalTones.current.soft) else Missing()}
        items(refs,key={it.name}){r->
            CardBox{Text(r.name,fontWeight=FontWeight.Medium);SelectionContainer{Small(r.objectId)};r.target?.let{Small("→ $it")}}
        }
    }
}
@Composable private fun Digest(label:String,value:String){Small(label);SelectionContainer{Text(value,fontSize=11.sp)}}
@Composable private fun BackupDetails(repo:Repo){
    val b=repo.backup
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
        item{Small(stringResource(R.string.receipt_only))}
        item{Header(stringResource(R.string.git_bundle))}
        if(b?.gitBundle==null)item{Missing()}else item{
            val g=b.gitBundle
            CardBox{
                PairLine(stringResource(R.string.created),stamp(g.createdAt))
                PairLine(stringResource(R.string.refs_count),g.refsCount?.toString())
                PairLine(stringResource(R.string.bytes),sizeText(g.bundleBytes))
                if(g.receiptOnly==true)Small(stringResource(R.string.receipt_only_short))
                Digest(stringResource(R.string.state_digest),g.stateDigest);Digest(stringResource(R.string.bundle_hash),g.bundleHash)
                Text(stringResource(if(g.remoteIdentityVerified==true)R.string.remote_verified else R.string.remote_not_verified),color=LocalTones.current.soft,fontSize=12.sp)
            }
        }
        item{Header(stringResource(R.string.github_metadata))}
        if(b?.githubMetadata==null)item{Missing()}else item{
            val m=b.githubMetadata
            CardBox{
                if(m.complete!=null)Text(stringResource(if(m.complete)R.string.complete else R.string.partial),fontWeight=FontWeight.Medium)
                PairLine(stringResource(R.string.created),stamp(m.captureFinishedAt))
                PairLine(stringResource(R.string.endpoint_count),m.endpointCount?.toString())
                PairLine(stringResource(R.string.bytes),sizeText(m.metadataBytes))
                Digest(stringResource(R.string.state_digest),m.stateDigest);Digest(stringResource(R.string.metadata_hash),m.metadataHash)
                if(m.releaseMetadataComplete==false)Small(stringResource(R.string.release_partial))
                m.limitations.forEach{Small(it)}
            }
        }
        if(!b?.coverage.isNullOrEmpty()){
            item{Header(stringResource(R.string.limitations))}
            items(b!!.coverage){Small(it)}
        }
    }
}
@Composable internal fun ProfileScreen(snapshot:Snapshot){
    val repos=snapshot.repositories
    val languages=remember(repos){repos.mapNotNull{it.language}.groupingBy{it}.eachCount().entries.sortedByDescending{it.value}}
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
        item{Header(stringResource(R.string.profile_reported))}
        val p=snapshot.profile
        if(p==null)item{Text(stringResource(R.string.profile_missing),color=LocalTones.current.soft)}else item{
            CardBox{
                p.login?.let{Text("@$it",fontSize=21.sp,fontWeight=FontWeight.Medium)}
                PairLine(stringResource(R.string.profile_public),p.publicRepos?.toString())
                PairLine(stringResource(R.string.followers),p.followers?.toString())
                PairLine(stringResource(R.string.following),p.following?.toString())
            }
        }
        item{Header(stringResource(R.string.capture_aggregate))}
        item{
            CardBox{
                PairLine(stringResource(R.string.repositories),repos.size.toString())
                PairLine(stringResource(R.string.known_public),repos.count{it.isPrivate==false}.toString())
                PairLine(stringResource(R.string.known_private),repos.count{it.isPrivate==true}.toString())
                PairLine(stringResource(R.string.unknown),repos.count{it.isPrivate==null}.toString())
                PairLine(stringResource(R.string.known_stars),repos.mapNotNull{it.stars}.takeIf{it.isNotEmpty()}?.fold(java.math.BigInteger.ZERO){a,n->a+java.math.BigInteger.valueOf(n)}?.toString())
                Small(stringResource(R.string.coverage_detail))
            }
        }
        if(languages.isNotEmpty()){
            item{Header(stringResource(R.string.language_mix))}
            items(languages,key={it.key}){entry->CardBox{PairLine(entry.key,entry.value.toString())}}
        }
    }
}
@Composable private fun HistoryScreen(stored:Stored,busy:Boolean,onImport:()->Unit,onSelect:(HistoryEntry)->Unit){
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(11.dp)){
        item{Small(stringResource(R.string.privacy_notice))}
        item{OutlinedButton(enabled=!busy,onClick=onImport){Icon(Icons.importFile,null,Modifier.size(17.dp));Spacer(Modifier.width(8.dp));Text(stringResource(R.string.import_snapshot))}}
        item{Header(stringResource(R.string.snapshot_history))}
        if(stored.history.isEmpty())item{Text(stringResource(R.string.history_empty),color=LocalTones.current.soft)}
        items(stored.history,key={it.digest}){e->
            val active=e.digest==stored.active?.digest
            CardBox{
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                    Text(stamp(e.exportedAt),fontWeight=FontWeight.Medium)
                    if(active)Text(stringResource(if(stored.recovered)R.string.displayed_fallback else R.string.active),color=LocalTones.current.accent,fontSize=12.sp)
                }
                Small(stringResource(R.string.imported_at)+" · "+stamp(e.importedAt))
                Small("${e.repositories} · "+stringResource(R.string.repositories))
                Digest(stringResource(R.string.local_digest),e.sourceDigest)
                Small(stringResource(R.string.metadata_scope))
                if(!active||stored.recovered)TextButton(enabled=!busy,onClick={onSelect(e)}){Text(stringResource(R.string.select_snapshot))}
            }
        }
    }
}
