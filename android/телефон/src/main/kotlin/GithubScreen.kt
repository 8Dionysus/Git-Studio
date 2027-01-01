package work.maister.gitstudio

import android.content.Intent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*

@Composable internal fun GithubScreen(apiOverride:GithubApi?=null,namespaceOverride:String?=null){
    val context=LocalContext.current
    val life=LocalLifecycleOwner.current.lifecycle
    val scope=rememberCoroutineScope()
    val vault=remember{GithubVault(context.applicationContext,namespaceOverride?:"github-live-v1-"+SnapshotCodec.digest(BuildConfig.GITHUB_CLIENT_ID.toByteArray()).take(16))}
    val api=remember{apiOverride?:BuildConfig.GITHUB_CLIENT_ID.takeIf{it.isNotBlank()}?.let{GithubApi(it)}}
    val t=LocalTones.current
    var token by remember{mutableStateOf<GithubTokens?>(null)}
    var capture by remember{mutableStateOf<GithubCaptured?>(null)}
    var device by remember{mutableStateOf<DeviceCode?>(null)}
    var busy by remember{mutableStateOf(true)}
    var message by remember{mutableStateOf<Int?>(null)}
    var selected by remember{mutableStateOf<String?>(null)}
    var query by remember{mutableStateOf("")}
    var newest by remember{mutableStateOf(true)}
    var profile by remember{mutableStateOf(false)}
    var statusLive by remember{mutableStateOf(false)}
    var launchJob by remember{mutableStateOf<Job?>(null)}
    var logout by remember{mutableStateOf(false)}
    fun error(e:Exception):Int=when(e){
        is HttpFailure->when(e.status){401->R.string.gh_reauth;403,429->R.string.gh_limited;else->R.string.gh_failed}
        is GithubFailure->when(e.kind){
            "expired_token","incorrect_device_code","bad_verification_code","bad_refresh_token"->R.string.gh_expired
            "access_denied"->R.string.gh_denied
            "incorrect_client_credentials","device_flow_disabled"->R.string.gh_config_bad
            "unsafe_permissions"->R.string.gh_unsafe
            else->R.string.gh_failed
        }
        else->R.string.gh_failed
    }
    fun browser(url:String){
        try{context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)))}catch(_:Exception){message=R.string.gh_browser_failed}
    }
    LaunchedEffect(Unit){
        try{
            val data=withContext(Dispatchers.IO){vault.loadTokens() to vault.loadCapture()}
            token=data.first;capture=data.second
        }catch(e:CancellationException){throw e}catch(_:Exception){message=R.string.gh_storage_failed}
        finally{busy=false}
    }
    fun refresh(){
        val a=api?:return
        val original=token?:return
        if(busy||device!=null)return
        busy=true;message=null;statusLive=false
        launchJob=scope.launch{
            try{
                val result=withContext(Dispatchers.IO){
                    val job=currentCoroutineContext()
                    fun rotate(old:GithubTokens):GithubTokens{
                        val next=a.refresh(old)
                        job.ensureActive();vault.saveTokens(next);return next
                    }
                    var current=original
                    if(System.currentTimeMillis()/1000>=current.expiresAt-60)current=rotate(current)
                    val fetched=try{a.fetch(current){job.ensureActive()}}
                    catch(e:HttpFailure){if(e.status!=401)throw e;current=rotate(current);a.fetch(current){job.ensureActive()}}
                    job.ensureActive()
                    // Capture only metadata from this authenticated user, never imported snapshots.
                    vault.saveCapture(fetched);current to fetched
                }
                token=result.first;capture=result.second;statusLive=true
            }catch(e:CancellationException){throw e}catch(e:Exception){
                // Refresh may have rotated a token before metadata networking failed.
                token=withContext(Dispatchers.IO){runCatching{vault.loadTokens()}.getOrNull()}?:token
                message=error(e)
            }finally{busy=false}
        }
    }
    fun begin(){
        val a=api?:return
        if(busy)return
        busy=true;message=null
        launchJob=scope.launch{
            try{device=withContext(Dispatchers.IO){a.begin()}}
            catch(e:CancellationException){throw e}catch(e:Exception){message=error(e)}
            finally{busy=false}
        }
    }
    val currentDevice=device
    // Background browser authorization does not poll. On return, resume at the server interval.
    LaunchedEffect(currentDevice,api){
        val a=api?:return@LaunchedEffect;val d=currentDevice?:return@LaunchedEffect
        life.repeatOnLifecycle(Lifecycle.State.RESUMED){
            try{
                while(device===d){
                    val remaining=d.expiresAt-System.currentTimeMillis()/1000
                    if(remaining<=0)throw GithubFailure("expired_token")
                    delay(minOf(d.nextDelay(),remaining)*1000)
                    when(val p=withContext(Dispatchers.IO){a.poll(d)}){
                        PollResult.Pending->{if(message==R.string.gh_poll_retry)message=null}
                        is PollResult.Slower->{d.interval=p.interval;if(message==R.string.gh_poll_retry)message=null}
                        is PollResult.Retry->{message=R.string.gh_poll_retry}
                        is PollResult.Granted->{
                            // Only a fresh authorization with no previous token is possible in this path.
                            withContext(Dispatchers.IO){currentCoroutineContext().ensureActive();vault.clear();vault.saveTokens(p.tokens)}
                            token=p.tokens;capture=null;device=null;message=R.string.gh_authorized
                            break
                        }
                    }
                }
            }catch(e:CancellationException){throw e}catch(e:Exception){device=null;message=error(e)}
        }
    }
    // Fetch after explicit login completion, but never on app startup or in a service.
    LaunchedEffect(message){
        if(message==R.string.gh_authorized&&!busy){refresh()}
    }
    if(logout)AlertDialog(onDismissRequest={logout=false},title={Text(stringResource(R.string.gh_logout_title))},
        text={Text(stringResource(R.string.gh_logout_detail))},confirmButton={
            TextButton(onClick={
                logout=false;device=null;busy=true
                scope.launch{
                    launchJob?.cancelAndJoin()
                    try{withContext(Dispatchers.IO){vault.clear()};token=null;capture=null;selected=null;statusLive=false;message=R.string.gh_logged_out}
                    catch(e:CancellationException){throw e}catch(_:Exception){message=R.string.gh_storage_failed}
                    finally{busy=false}
                }
            }){Text(stringResource(R.string.gh_logout))}
        },dismissButton={TextButton(onClick={logout=false}){Text(stringResource(R.string.close))}})
    val chosen=capture?.snapshot?.repositories?.firstOrNull{it.key==selected}
    BackHandler(chosen!=null){selected=null}
    if(chosen!=null){
        Column(Modifier.fillMaxSize()){
            Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){
                IconButton(onClick={selected=null}){Icon(Icons.back,stringResource(R.string.back))}
                Text(chosen.slug?:chosen.name,fontWeight=FontWeight.Medium)
            }
            RepoDetail(chosen)
        }
        return
    }
    Column(Modifier.fillMaxSize().padding(horizontal=20.dp)){
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let{m->Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            Text(stringResource(m),Modifier.weight(1f),color=t.soft,fontSize=13.sp)
            IconButton(onClick={message=null}){Icon(Icons.close,stringResource(R.string.close),Modifier.size(16.dp))}
        }}
        if(api==null){
            Text(stringResource(R.string.gh_config_missing),fontWeight=FontWeight.Medium,fontSize=18.sp,modifier=Modifier.padding(top=20.dp))
            Text(stringResource(R.string.gh_config_detail),color=t.soft,modifier=Modifier.padding(vertical=10.dp))
            return@Column
        }
        if(token==null){
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(12.dp)){
                Text(stringResource(R.string.gh_login_title),fontSize=24.sp,fontWeight=FontWeight.Medium)
                Text(stringResource(R.string.gh_login_desc),color=t.soft)
                val d=device
                if(d==null)Button(enabled=!busy,onClick={begin()}){Text(stringResource(R.string.gh_sign_in))}
                else{
                    Text(stringResource(R.string.gh_device_code),color=t.soft)
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        SelectionContainer{Text(d.user,fontSize=34.sp,fontWeight=FontWeight.Medium,color=t.accent)}
                        TextButton(onClick={
                            try{
                                val clip=ClipData.newPlainText("GitHub device code",d.user)
                                clip.description.extras=PersistableBundle().apply{putBoolean(ClipDescription.EXTRA_IS_SENSITIVE,true)}
                                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                                message=R.string.gh_code_copied
                            }catch(_:Exception){message=R.string.gh_code_copy_failed}
                        }){Text(stringResource(R.string.gh_copy_code))}
                    }
                    Text(stringResource(R.string.gh_device_detail),color=t.soft,fontSize=13.sp)
                    Button(onClick={browser(DEVICE_URI)}){Text(stringResource(R.string.gh_open_browser))}
                    TextButton(onClick={device=null}){Text(stringResource(R.string.gh_cancel))}
                }
                TextButton(onClick={browser(REVOKE_URI)}){Text(stringResource(R.string.gh_revoke_browser))}
                if(message==R.string.gh_storage_failed)TextButton(onClick={logout=true}){Text(stringResource(R.string.gh_logout))}
            }
            return@Column
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
            Text(capture?.login?.let{"@$it"}?:stringResource(R.string.gh_authorized),fontWeight=FontWeight.Medium,fontSize=20.sp,modifier=Modifier.weight(1f))
            TextButton(enabled=!busy,onClick={logout=true}){Text(stringResource(R.string.gh_logout))}
        }
        Text(stringResource(if(statusLive)R.string.gh_live else R.string.gh_offline)+
            (capture?.snapshot?.exportedAt?.let{" · "+stamp(it)}?:""),fontSize=12.sp,color=t.soft)
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
            Button(enabled=!busy,onClick={refresh()}){Text(stringResource(R.string.gh_refresh))}
            if(BuildConfig.GITHUB_APP_SLUG.isNotBlank())OutlinedButton(onClick={browser("https://github.com/apps/"+BuildConfig.GITHUB_APP_SLUG+"/installations/new")}){Text(stringResource(R.string.gh_install))}
        }
        val c=capture
        if(c==null){
            Text(stringResource(R.string.gh_no_cache),color=t.soft,modifier=Modifier.padding(vertical=10.dp))
            return@Column
        }
        Text(stringResource(R.string.gh_install_count,c.installations),fontSize=12.sp,color=t.soft)
        if(c.installations==0)Text(stringResource(R.string.gh_public_only),color=t.soft,fontSize=13.sp)
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
            FilterChip(selected=!profile,onClick={profile=false},label={Text(stringResource(R.string.repositories))})
            FilterChip(selected=profile,onClick={profile=true},label={Text(stringResource(R.string.profile))})
        }
        if(profile){
            ProfileScreen(c.snapshot)
        }else{
            OutlinedTextField(query,{query=it},singleLine=true,placeholder={Text(stringResource(R.string.search))},
                leadingIcon={Icon(Icons.search,null)},modifier=Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Text(stringResource(R.string.gh_metadata_only),Modifier.weight(1f),fontSize=12.sp,color=t.soft)
                TextButton(onClick={newest=!newest}){Text(stringResource(if(newest)R.string.sort_fresh else R.string.sort_name))}
            }
            val list=remember(c,query,newest){
                val rs=c.snapshot.repositories.filter{r->listOf(r.name,r.slug,r.language).any{it?.contains(query,true)==true}}
                if(newest)rs.sortedByDescending{timeSort(it.updated)} else rs.sortedBy{it.name.lowercase()}
            }
            LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(bottom=12.dp)){
                items(list,key={it.key}){r->
                    Card(onClick={selected=r.key},modifier=Modifier.fillMaxWidth()){
                        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                            Text(r.name,fontWeight=FontWeight.Medium,fontSize=18.sp)
                            Text(r.slug?:"",fontSize=12.sp,color=t.soft)
                            r.description?.let{Text(it,maxLines=2,fontSize=13.sp)}
                            Text(listOfNotNull(r.language,r.branch,r.stars?.let{"☆ $it"},stringResource(if(r.isPrivate==true)R.string.private_repo else R.string.public_repo)).joinToString(" · "),fontSize=12.sp,color=t.soft)
                        }
                    }
                }
            }
        }
    }
}
