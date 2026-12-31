package work.maister.gitstudio

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val SCHEMA="git-studio.portable/1"
internal const val MAX_SNAPSHOT_BYTES=16*1024*1024
internal data class Profile(val login:String?,val publicRepos:Long?,val followers:Long?,val following:Long?)
internal data class Asset(val name:String?,val size:Long?,val downloads:Long?)
internal data class Release(val tag:String?,val name:String?,val published:String?,val draft:Boolean?,val prerelease:Boolean?,val assets:List<Asset>?)
internal data class Ref(val name:String,val objectId:String,val target:String?)
internal data class GitBundle(val stateDigest:String,val bundleHash:String,val createdAt:Long?,val refsCount:Long?,val bundleBytes:Long?,val remoteIdentityVerified:Boolean?,val receiptOnly:Boolean?)
internal data class GithubMetadata(val stateDigest:String,val metadataHash:String,val captureFinishedAt:Long?,val complete:Boolean?,val endpointCount:Long?,val metadataBytes:Long?,val limitations:List<String>,val releaseMetadataComplete:Boolean?)
internal data class Backup(val gitBundle:GitBundle?,val githubMetadata:GithubMetadata?,val coverage:List<String>)
internal data class Coverage(val repository:String?=null,val releases:String?=null,val refs:String?=null,val githubMetadata:String?=null,val gitBundle:String?=null)
internal data class Repo(
    val key:String,val identity:String?,val name:String,val slug:String?,val source:String?,val description:String?,val branch:String?,
    val updated:String?,val language:String?,val isPrivate:Boolean?,val stars:Long?,val archived:Boolean?,
    val releases:List<Release>?,val refs:List<Ref>?,val backup:Backup?,val coverage:Coverage
)
internal data class Snapshot(val exportedAt:Long,val profile:Profile?,val repositories:List<Repo>,val coverage:List<String>)
internal data class Validated(val snapshot:Snapshot,val canonical:ByteArray,val sourceDigest:String)

internal object SnapshotCodec {
    private val sha64=Regex("[a-fA-F0-9]{64}")
    private val oid=Regex("(?:[a-fA-F0-9]{40}|[a-fA-F0-9]{64})")
    private val slug=Regex("[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}")
    private val timeMax=253_402_300_799L // year 9999
    fun digest(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    fun read(input:InputStream):ByteArray {
        val out=ByteArrayOutputStream()
        val buf=ByteArray(64*1024)
        var total=0
        while(true){
            val n=input.read(buf)
            if(n<0)break
            if(n==0){
                val b=input.read();if(b<0)break
                total++;require(total<=MAX_SNAPSHOT_BYTES){"Snapshot exceeds size limit"};out.write(b);continue
            }
            total+=n;require(total<=MAX_SNAPSHOT_BYTES){"Snapshot exceeds size limit"}
            out.write(buf,0,n)
        }
        return out.toByteArray()
    }
    private fun fields(o:JSONObject,vararg allowed:String){
        val supported=allowed.toSet()
        require(o.keys().asSequence().all{it in supported}){"Unsupported snapshot field"}
    }
    private fun safeText(value:String):Boolean{
        val lower=value.lowercase(java.util.Locale.ROOT)
        return listOf("ghp_","github_pat_","gho_","ghu_","ghs_","ghr_","bearer ","private key-----").none{it in lower}
    }
    private fun optional(o:JSONObject,k:String):Any?=if(!o.has(k)||o.isNull(k))null else o.get(k)
    private fun text(o:JSONObject,k:String,max:Int=512,required:Boolean=false):String?{
        val v=optional(o,k)
        if(v==null){require(!required){"Missing snapshot field"};return null}
        require(v is String && v.length<=max && v.none{it.isISOControl()&&it!='\n'&&it!='\r'&&it!='\t'}){"Invalid snapshot text"}
        require(safeText(v)){"Credential-like text in portable snapshot"}
        if(required)require(v.isNotBlank()){"Empty snapshot field"}
        return v
    }
    private fun number(o:JSONObject,k:String,max:Long=Long.MAX_VALUE,required:Boolean=false):Long?{
        val v=optional(o,k)
        if(v==null){require(!required){"Missing snapshot number"};return null}
        require(v is Number && v !is Float && v !is Double){"Invalid snapshot number"}
        return v.toLong().also{require(it in 0..max){"Snapshot number out of range"}}
    }
    private fun bool(o:JSONObject,k:String):Boolean?{
        val v=optional(o,k)?:return null
        require(v is Boolean){"Invalid snapshot flag"}
        return v
    }
    private fun obj(o:JSONObject,k:String):JSONObject?{
        val v=optional(o,k)?:return null
        require(v is JSONObject){"Invalid snapshot object"}
        return v
    }
    private fun array(o:JSONObject,k:String,max:Int):JSONArray?{
        val v=optional(o,k)?:return null
        require(v is JSONArray && v.length()<=max){"Invalid snapshot list"}
        return v
    }
    private fun <T> list(o:JSONObject,k:String,max:Int,parse:(JSONObject)->T):List<T>?=array(o,k,max)?.let{a->
        (0 until a.length()).map{idx->val v=a.get(idx);require(v is JSONObject){"Invalid snapshot item"};parse(v)}
    }
    private fun strings(o:JSONObject,k:String,max:Int=128):List<String> =array(o,k,max)?.let{a->
        (0 until a.length()).map{idx->val v=a.get(idx);require(v is String&&v.length<=1024&&v.none{it.isISOControl()&&it!='\n'&&it!='\t'}&&safeText(v));v}
    }.orEmpty()
    private fun hash(o:JSONObject,k:String):String=text(o,k,64,true)!!.also{require(sha64.matches(it)){"Invalid digest"}}
    private fun asset(o:JSONObject):Asset{
        fields(o,"name","size","downloads")
        return Asset(text(o,"name",1024),number(o,"size"),number(o,"downloads"))
    }
    private fun release(o:JSONObject):Release{
        fields(o,"tag","name","published","draft","prerelease","assets")
        return Release(text(o,"tag",1024),text(o,"name",1024),text(o,"published",128),bool(o,"draft"),bool(o,"prerelease"),list(o,"assets",2000,::asset))
    }
    private fun ref(o:JSONObject):Ref{
        fields(o,"name","object_id","symbolic_target")
        val name=text(o,"name",1024,true)!!.also{require(it.startsWith("refs/")||it=="HEAD"){"Invalid reference"}}
        val target=text(o,"symbolic_target",1024)?.also{require(it.startsWith("refs/")){"Invalid symbolic reference"}}
        return Ref(name,text(o,"object_id",64,true)!!.also{require(oid.matches(it)){"Invalid object id"}},target)
    }
    private fun bundle(o:JSONObject):GitBundle{
        fields(o,"state_digest","bundle_hash","created_at","refs_count","bundle_bytes","remote_identity_verified","receipt_only")
        return GitBundle(hash(o,"state_digest"),hash(o,"bundle_hash"),number(o,"created_at",timeMax),number(o,"refs_count"),number(o,"bundle_bytes"),bool(o,"remote_identity_verified"),bool(o,"receipt_only"))
    }
    private fun metadata(o:JSONObject):GithubMetadata{
        fields(o,"state_digest","metadata_hash","capture_finished_at","complete","endpoint_count","metadata_bytes","limitations","release_metadata_complete")
        return GithubMetadata(hash(o,"state_digest"),hash(o,"metadata_hash"),number(o,"capture_finished_at",timeMax),
            bool(o,"complete"),number(o,"endpoint_count"),number(o,"metadata_bytes"),strings(o,"limitations"),bool(o,"release_metadata_complete"))
    }
    private fun backup(o:JSONObject):Backup{
        fields(o,"git_bundle","github_metadata","coverage")
        return Backup(obj(o,"git_bundle")?.let(::bundle),obj(o,"github_metadata")?.let(::metadata),strings(o,"coverage"))
    }
    private fun profile(o:JSONObject):Profile{
        fields(o,"login","public_repos","followers","following")
        return Profile(text(o,"login",200),number(o,"public_repos"),number(o,"followers"),number(o,"following"))
    }
    private fun coverage(o:JSONObject?):Coverage{
        if(o==null)return Coverage()
        fields(o,"repository","releases","refs","github_metadata","git_bundle")
        fun status(key:String,vararg values:String)=text(o,key,64)?.takeIf{it in values}
        return Coverage(status("repository","available","unknown"),status("releases","cached","archived","archived_partial","unknown"),
            status("refs","available","partial","unknown"),status("github_metadata","available","unknown"),status("git_bundle","available","receipt","unknown"))
    }
    private fun repository(o:JSONObject,index:Int):Repo{
        fields(o,"id","name","slug","source","description","branch","updated","language","private","stars","archived","releases","refs","backup","coverage")
        val remote=text(o,"slug",201)?.also{require(slug.matches(it)&&it.split('/').none{s->s=="."||s==".."}){"Invalid repository slug"}}
        val name=text(o,"name",1024)?.takeIf{it.isNotBlank()}?:remote?.substringAfterLast('/')?:"—"
        val identity=text(o,"id",512)?.also{
            require(when{
                it.startsWith("github:")->remote!=null&&it.removePrefix("github:")==remote.lowercase(java.util.Locale.ROOT)
                it.startsWith("local:")->sha64.matches(it.removePrefix("local:"))
                else->false
            }){"Invalid or nonportable repository identity"}
        }
        val source=text(o,"source",32)?.also{require(it in listOf("local","github","both","unknown")){"Invalid repository source"}}
        val refs=list(o,"refs",10000,::ref)
        require(refs==null||refs.map{it.name}.toSet().size==refs.size){"Duplicate reference"}
        val releases=list(o,"releases",2000,::release)
        val backup=obj(o,"backup")?.let(::backup)
        val coverage=coverage(obj(o,"coverage"))
        require(coverage.releases !in listOf("cached","archived","archived_partial")||releases!=null){"Missing covered releases"}
        require(coverage.refs !in listOf("available","partial")||refs!=null){"Missing covered references"}
        require(coverage.gitBundle !in listOf("available","receipt")||backup?.gitBundle!=null){"Missing bundle receipt"}
        require(coverage.githubMetadata!="available"||backup?.githubMetadata!=null){"Missing metadata receipt"}
        return Repo(identity?:"repo-$index",identity,name,remote,source,text(o,"description",8192),text(o,"branch",1024),text(o,"updated",128),
            text(o,"language",128),bool(o,"private"),number(o,"stars"),bool(o,"archived"),releases,refs,backup,coverage)
    }
    fun validate(bytes:ByteArray):Validated{
        require(bytes.size in 1..MAX_SNAPSHOT_BYTES){"Empty or oversized snapshot"}
        val raw=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        val tok=JSONTokener(raw)
        val root=tok.nextValue()
        require(root is JSONObject && tok.nextClean()=='\u0000'){"Invalid snapshot JSON"}
        fields(root,"schema","exported_at","profile","repositories","coverage")
        require(text(root,"schema",80,true)==SCHEMA){"Unsupported snapshot schema"}
        val exported=number(root,"exported_at",timeMax,true)!!
        val repos=array(root,"repositories",5000)?:error("Missing repositories")
        val rows=(0 until repos.length()).map{index->val item=repos.get(index);require(item is JSONObject);repository(item,index)}
        val ids=rows.mapNotNull{it.identity}
        require(ids.size==ids.toSet().size){"Duplicate repository identity"}
        // Store only the validated parsed document, not raw hidden duplicate-key values.
        // Strict allowed fields reject credential-bearing or unknown schema extensions.
        val canonical=root.toString().toByteArray(Charsets.UTF_8)
        require(canonical.size<=MAX_SNAPSHOT_BYTES)
        return Validated(Snapshot(exported,obj(root,"profile")?.let(::profile),rows,strings(root,"coverage")),canonical,digest(bytes))
    }
}
internal fun stamp(seconds:Long?):String = seconds?.let{
    runCatching{DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(it))}.getOrNull()
} ?: "—"
internal fun stampIso(value:String?):String?=value?.let{raw->runCatching{
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(OffsetDateTime.parse(raw).atZoneSameInstant(ZoneId.systemDefault()))
}.getOrElse{raw}}
internal fun timeSort(value:String?):Long=value?.let{runCatching{OffsetDateTime.parse(it).toEpochSecond()}.getOrNull()}?:Long.MIN_VALUE
internal fun sizeText(n:Long?):String=when{
    n==null->"—"
    n>=(1L shl 30)->"%.1f GiB".format(n/(1L shl 30).toDouble())
    n>=(1L shl 20)->"%.1f MiB".format(n/(1L shl 20).toDouble())
    n>=1024->"%.1f KiB".format(n/1024.0)
    else->"$n B"
}
