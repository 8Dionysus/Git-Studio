package work.maister.gitstudio

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.SocketException
import java.net.UnknownHostException
import java.net.URI
import java.net.URLEncoder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*

internal const val DEVICE_URI = "https://github.com/login/device"
internal const val REVOKE_URI = "https://github.com/settings/apps/authorizations"
internal class GithubFailure(val kind:String):Exception(kind)
internal class HttpFailure(val status:Int,val retryAfterSeconds:Long?=null):Exception("HTTP")
internal interface GithubTransport {
    fun post(path:String, fields:Map<String,String>):JSONObject
    fun get(path:String,token:String?):Any
}
internal class OfficialTransport:GithubTransport {
    private fun request(host:String,path:String,fields:Map<String,String>?,token:String?):Any {
        require(host=="github.com"||host=="api.github.com")
        val url=URI("https://"+host+path)
        require(url.host==host&&url.scheme=="https"&&url.userInfo==null&&url.fragment==null)
        val c=url.toURL().openConnection() as HttpsURLConnection
        c.instanceFollowRedirects=false
        c.connectTimeout=12000;c.readTimeout=15000
        c.setRequestProperty("Accept",if(fields==null)"application/vnd.github+json" else "application/json")
        c.setRequestProperty("User-Agent","Git-Studio-Android")
        c.setRequestProperty("Cache-Control","no-store")
        c.useCaches=false
        if(host=="api.github.com")c.setRequestProperty("X-GitHub-Api-Version","2026-03-10")
        if(token!=null){require(host=="api.github.com");c.setRequestProperty("Authorization","Bearer "+token)}
        try{
            if(fields!=null){
                c.requestMethod="POST";c.doOutput=true
                c.setRequestProperty("Content-Type","application/x-www-form-urlencoded")
                val encoded=fields.entries.joinToString("&"){URLEncoder.encode(it.key,"UTF-8")+"="+URLEncoder.encode(it.value,"UTF-8")}.toByteArray()
                try{c.setFixedLengthStreamingMode(encoded.size);c.outputStream.use{it.write(encoded)}}finally{encoded.fill(0)}
            }
            val status=c.responseCode
            if(status !in 200..299){
                val header=c.getHeaderField("Retry-After")
                val retry=header?.toLongOrNull()?.coerceAtLeast(0L) ?: header?.let{
                    runCatching{java.time.ZonedDateTime.parse(it,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()-System.currentTimeMillis()/1000}.getOrNull()?.coerceAtLeast(0L)
                }
                throw HttpFailure(status,retry)
            }
            val raw=c.inputStream.use{SnapshotCodec.read(it)}
            return try{JSONTokener(raw.toString(Charsets.UTF_8)).nextValue()}finally{raw.fill(0)}
        }finally{c.disconnect()}
    }
    override fun post(path:String,fields:Map<String,String>):JSONObject {
        require(path=="/login/device/code"||path=="/login/oauth/access_token")
        return request("github.com",path,fields,null) as? JSONObject?:throw GithubFailure("invalid_response")
    }
    override fun get(path:String,token:String?):Any {
        require(path.matches(Regex("/[A-Za-z0-9_./?=&%-]+")))
        return request("api.github.com",path,null,token)
    }
}
// Secrets deliberately not data classes: no generated toString exposing tokens.
internal class DeviceCode(val device:String,val user:String,val expiresAt:Long,var interval:Long){
    var retryInterval=0L
        private set
    fun nextDelay()=maxOf(interval,retryInterval)
    fun clearRetry(){retryInterval=0L}
    fun retry(serverDelay:Long?=null):PollResult.Retry{
        val backoff=(maxOf(interval,retryInterval).coerceAtMost(3600)*2).coerceAtMost(120)
        retryInterval=maxOf(interval,backoff,serverDelay?:0L)
        return PollResult.Retry(retryInterval)
    }
}
internal class GithubTokens(val access:String,val refresh:String,val expiresAt:Long,val refreshExpiresAt:Long)
internal sealed interface PollResult{
    data object Pending:PollResult
    data class Slower(val interval:Long):PollResult
    data class Retry(val interval:Long):PollResult
    class Granted(val tokens:GithubTokens):PollResult
}
internal class GithubApi(private val clientId:String,private val transport:GithubTransport=OfficialTransport(),
    private val clock:()->Long={System.currentTimeMillis()/1000}){
    init{require(clientId.matches(Regex("[A-Za-z0-9_.-]{8,128}")))}
    private fun positive(o:JSONObject,k:String,max:Long):Long{
        val n=o.opt(k) as? Number?:throw GithubFailure("invalid_response")
        require(n.toLong() in 1..max);return n.toLong()
    }
    private fun error(o:JSONObject):String?=o.optString("error","").takeIf{it.isNotEmpty()}
    private fun tokens(o:JSONObject):GithubTokens{
        error(o)?.let{throw GithubFailure(it)}
        val a=o.optString("access_token");val r=o.optString("refresh_token")
        // Accept only expiring GitHub App user tokens. Never broaden to OAuth scopes.
        require(a.matches(Regex("ghu_[A-Za-z0-9]{16,512}"))&&r.matches(Regex("ghr_[A-Za-z0-9]{16,512}")))
        require(o.optString("token_type").equals("bearer",true))
        require(o.optString("scope","") in listOf("","offline_access"))
        return GithubTokens(a,r,clock()+positive(o,"expires_in",86400),clock()+positive(o,"refresh_token_expires_in",32000000))
    }
    fun begin():DeviceCode{
        val o=transport.post("/login/device/code",mapOf("client_id" to clientId,"scope" to "offline_access"))
        error(o)?.let{throw GithubFailure(it)}
        require(o.optString("verification_uri")==DEVICE_URI)
        val d=o.optString("device_code");val u=o.optString("user_code")
        require(d.length in 16..512&&d.all{it.isLetterOrDigit()||it=='-'||it=='_'})
        require(u.matches(Regex("[A-Z0-9]{4}-[A-Z0-9]{4}")))
        return DeviceCode(d,u,clock()+positive(o,"expires_in",3600),positive(o,"interval",600).coerceAtLeast(5))
    }
    fun poll(code:DeviceCode):PollResult{
        if(clock()>=code.expiresAt)throw GithubFailure("expired_token")
        // Do not discard an in-progress code after temporary transport failure.
        // Only a transient network error or 5xx response is retryable. Terminal
        // OAuth denial/expiry and TLS identity errors retain fail-closed behavior.
        val o=try{transport.post("/login/oauth/access_token",mapOf("client_id" to clientId,"device_code" to code.device,"grant_type" to "urn:ietf:params:oauth:grant-type:device_code"))}
        catch(e:HttpFailure){if(e.status in 500..599)return code.retry(e.retryAfterSeconds);throw e}
        catch(e:SocketTimeoutException){return code.retry()}
        catch(e:UnknownHostException){return code.retry()}
        catch(e:NoRouteToHostException){return code.retry()}
        catch(e:ConnectException){return code.retry()}
        catch(e:SocketException){return code.retry()}
        code.clearRetry()
        return when(val e=error(o)){
            "authorization_pending"->PollResult.Pending
            "slow_down"->PollResult.Slower(maxOf(code.interval+5,o.optLong("interval",0)).coerceAtMost(3600))
            null->PollResult.Granted(tokens(o))
            else->throw GithubFailure(e)
        }
    }
    fun refresh(old:GithubTokens):GithubTokens{
        if(clock()>=old.refreshExpiresAt)throw GithubFailure("bad_refresh_token")
        return tokens(transport.post("/login/oauth/access_token",mapOf("client_id" to clientId,"grant_type" to "refresh_token","refresh_token" to old.refresh)))
    }
    private fun obj(v:Any):JSONObject=v as? JSONObject?:throw GithubFailure("invalid_response")
    private fun arr(v:Any?):JSONArray=v as? JSONArray?:throw GithubFailure("invalid_response")
    private fun pageList(path:(Int)->String,token:String?,key:String?=null,guard:()->Unit):List<JSONObject>{
        var expected:Long?=null
        val all=mutableListOf<JSONObject>()
        val identities=mutableSetOf<String>()
        for(page in 1..50){
            guard()
            val response=transport.get(path(page),token)
            val items=if(key==null)arr(response) else {
                val o=obj(response);val count=o.opt("total_count") as? Number?:throw GithubFailure("invalid_response")
                if(expected==null)expected=count.toLong() else if(count.toLong()!=expected)throw GithubFailure("changing_pages")
                require(count.toLong() in 0..5000)
                arr(o.opt(key))
            }
            require(items.length()<=100)
            for(i in 0 until items.length()){
                val item=items.getJSONObject(i)
                val identity=(item.opt("id") as? Number)?.toLong()?.toString()
                    ?:safe(item,"full_name",201)?.lowercase(java.util.Locale.ROOT)
                    ?:throw GithubFailure("invalid_response")
                if(!identities.add(identity))throw GithubFailure("changing_pages")
                all.add(item)
            }
            if(items.length()<100 || expected==all.size.toLong()){
                if(expected!=null&&expected!=all.size.toLong())throw GithubFailure("incomplete_pages")
                return all
            }
        }
        throw GithubFailure("limit")
    }
    // Do not persist arbitrary response bodies or credential-looking descriptions.
    private fun safe(o:JSONObject,k:String,max:Int):String? {
        val v=o.opt(k) as? String?:return null
        val low=v.lowercase()
        return v.takeIf{it.length<=max&&it.none{c->c.isISOControl()&&c!='\n'&&c!='\r'&&c!='\t'}&&listOf("ghp_","github_pat_","gho_","ghu_","ghs_","ghr_","bearer ","private key-----").none{m->m in low}}
    }
    private fun sanitizedRepo(r:JSONObject):JSONObject {
        val slug=safe(r,"full_name",201)?:throw GithubFailure("invalid_response")
        val name=safe(r,"name",1024)?:throw GithubFailure("invalid_response")
        val privacy=r.opt("private") as? Boolean?:throw GithubFailure("invalid_response")
        return JSONObject().put("id","github:"+slug.lowercase(java.util.Locale.ROOT)).put("slug",slug).put("name",name)
            .put("source","github").put("private",privacy).apply {
                for((a,b) in listOf("description" to "description","default_branch" to "branch","updated_at" to "updated","language" to "language"))
                    safe(r,a,if(a=="description")8192 else 1024)?.let{put(b,it)}
                (r.opt("stargazers_count") as? Number)?.let{put("stars",it.toLong())}
                (r.opt("archived") as? Boolean)?.let{put("archived",it)}
            }.put("coverage",JSONObject().put("repository","available"))
    }
    fun fetch(t:GithubTokens,guard:()->Unit={}):GithubCaptured{
        guard()
        val profile=obj(transport.get("/user",t.access))
        val login=safe(profile,"login",100)?.takeIf{it.matches(Regex("[A-Za-z0-9-]+"))}?:throw GithubFailure("invalid_response")
        val p=JSONObject().put("login",login)
        for(k in listOf("public_repos","followers","following"))(profile.opt(k) as? Number)?.let{p.put(k,it.toLong())}
        val installations=pageList({"/user/installations?per_page=100&page=$it"},t.access,"installations",guard)
        val seenInst=mutableSetOf<Long>()
        val repos=linkedMapOf<String,JSONObject>()
        fun add(r:JSONObject,publicOnly:Boolean){
            val s=sanitizedRepo(r)
            if(publicOnly)require(!s.getBoolean("private"))
            repos[s.getString("id")]=s
            require(repos.size<=5000)
        }
        // Public owned repositories are always readable, independent of app installation.
        pageList({"/users/$login/repos?type=owner&per_page=100&page=$it"},null,null,guard).forEach{add(it,true)}
        for(i in installations){
            val id=(i.opt("id") as? Number)?.toLong()?.takeIf{it>0}?:throw GithubFailure("invalid_response")
            require(seenInst.add(id))
            val permissions=i.optJSONObject("permissions")?:throw GithubFailure("invalid_response")
            if(permissions.keys().asSequence().any{permissions.optString(it)!="read"})throw GithubFailure("unsafe_permissions")
            pageList({"/user/installations/$id/repositories?per_page=100&page=$it"},t.access,"repositories",guard).forEach{add(it,false)}
        }
        guard()
        val json=JSONObject().put("schema",SCHEMA).put("exported_at",clock()).put("profile",p)
            .put("repositories",JSONArray(repos.values.toList()))
        val validated=SnapshotCodec.validate(json.toString().toByteArray())
        return GithubCaptured(validated.snapshot,validated.canonical,installations.size,login)
    }
}
internal class GithubCaptured(val snapshot:Snapshot,val bytes:ByteArray,val installations:Int,val login:String)

/** Device-only encrypted atomic cache; separate from imported portable snapshots. */
internal class GithubVault(context:Context,private val namespace:String="github-live-v1",root:File?=null){
    private val dir=(root?:File(context.noBackupFilesDir,namespace)).apply{mkdirs()}
    private val alias="gitstudio."+namespace
    private val keyStore=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
    private fun key(create:Boolean):SecretKey {
        (keyStore.getKey(alias,null) as? SecretKey)?.let{return it}
        check(create){"Key unavailable"}
        return KeyGenerator.getInstance("AES","AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
    }
    private fun file(name:String)=AtomicFile(File(dir,name+".sealed"))
    private fun write(name:String,raw:ByteArray){
        require(raw.size<=MAX_SNAPSHOT_BYTES-64)
        val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key(true))
        c.updateAAD((namespace+"/"+name).toByteArray());val ct=c.doFinal(raw)
        val f=file(name);val out=f.startWrite()
        try{out.write(c.iv.size);out.write(c.iv);out.write(ct);f.finishWrite(out)}
        catch(e:Exception){f.failWrite(out);throw e}
        finally{raw.fill(0)}
    }
    private fun read(name:String):ByteArray? {
        val f=file(name)
        if(!f.baseFile.exists()&&!File(f.baseFile.path+".bak").exists())return null
        val sealed=f.openRead().use{SnapshotCodec.read(it)}
        require(sealed.size>29&&sealed[0].toInt()==12)
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,sealed.copyOfRange(1,13)))
        c.updateAAD((namespace+"/"+name).toByteArray())
        return c.doFinal(sealed,13,sealed.size-13)
    }
    @Synchronized fun saveTokens(t:GithubTokens){write("tokens",JSONObject().put("access",t.access).put("refresh",t.refresh)
        .put("expires",t.expiresAt).put("refresh_expires",t.refreshExpiresAt).toString().toByteArray())}
    @Synchronized fun loadTokens():GithubTokens?=read("tokens")?.let{b->
        try{val o=JSONObject(b.toString(Charsets.UTF_8));GithubTokens(o.getString("access"),o.getString("refresh"),o.getLong("expires"),o.getLong("refresh_expires"))}finally{b.fill(0)}
    }
    @Synchronized fun saveCapture(c:GithubCaptured){
        write("capture",JSONObject().put("installations",c.installations).put("login",c.login)
            .put("snapshot",JSONObject(c.bytes.toString(Charsets.UTF_8))).toString().toByteArray())
    }
    @Synchronized fun loadCapture():GithubCaptured?=read("capture")?.let{b->
        try{val o=JSONObject(b.toString(Charsets.UTF_8));val v=SnapshotCodec.validate(o.getJSONObject("snapshot").toString().toByteArray())
            GithubCaptured(v.snapshot,v.canonical,o.getInt("installations"),o.getString("login"))}finally{b.fill(0)}
    }
    @Synchronized fun clear(){
        // Delete key first; even interrupted file removal cannot revive old tokens.
        keyStore.deleteEntry(alias)
        file("tokens").delete();file("capture").delete()
    }
}
