package work.maister.gitstudio
import android.app.Instrumentation
import android.app.Activity
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Only synthetic responses; no network or actual user credentials. */
class GithubQaInstrumentation:Instrumentation(){
    override fun onCreate(arguments:Bundle?){super.onCreate(arguments);start()}
    override fun onStart(){
        val out=Bundle()
        val ns="qa-"+UUID.randomUUID()
        val dir=File(targetContext.cacheDir,ns)
        val vault=GithubVault(targetContext,ns,dir)
        try{
            var now=1_000L
            val access="ghu_"+"SYNTHETIC".repeat(5)
            val refresh="ghr_"+"SYNTHETIC".repeat(5)
            val nextAccess="ghu_"+"ROTATED".repeat(6)
            val nextRefresh="ghr_"+"ROTATED".repeat(6)
            fun token(a:String,r:String)=JSONObject().put("access_token",a).put("refresh_token",r)
                .put("expires_in",28800).put("refresh_token_expires_in",15897600).put("token_type","bearer")
            var polls=0;var writePermission=false;var failPage=false;var deny=false
            val calls=mutableListOf<String>()
            fun repo(n:Int,private:Boolean)=JSONObject().put("full_name","fixture/repo-$n").put("name","repo-$n")
                .put("private",private).put("stargazers_count",n).put("archived",false)
                .put("language","Kotlin").put("description",if(n==2)"ghp_FAKE_SECRET_MARKER" else "Synthetic")
            val tr=object:GithubTransport{
                override fun post(path:String,fields:Map<String,String>):JSONObject{
                    check(fields["client_id"]=="Iv1.syntheticfixture")
                    check("client_secret" !in fields&&"repo" !in fields.values)
                    return when(path){
                        "/login/device/code"->{
                            check(fields["scope"]=="offline_access")
                            JSONObject().put("device_code","DEVICE".repeat(7)).put("user_code","ABCD-EFGH")
                                .put("expires_in",900).put("interval",5).put("verification_uri",DEVICE_URI)
                        }
                        else->if(fields["grant_type"]=="refresh_token"){
                            check(fields["refresh_token"]==refresh)
                            token(nextAccess,nextRefresh)
                        }else if(deny)JSONObject().put("error","access_denied") else when(++polls){
                            1->throw java.net.SocketTimeoutException()
                            2->throw HttpFailure(503,35)
                            3->JSONObject().put("error","authorization_pending")
                            4->JSONObject().put("error","slow_down").put("interval",10)
                            else->token(access,refresh)
                        }
                    }
                }
                override fun get(path:String,token:String?):Any{
                    calls.add(path)
                    val page=path.substringAfterLast("page=","1").toInt()
                    return when{
                        path=="/user"->{check(token==access||token==nextAccess);JSONObject().put("login","fixture").put("public_repos",101).put("followers",2).put("following",3)}
                        path.startsWith("/users/fixture/repos?")->{check(token==null);if(page==1)JSONArray((1..100).map{repo(it,false)})else JSONArray(listOf(repo(101,false)))}
                        path.startsWith("/user/installations?")->{check(token!=null);JSONObject().put("total_count",1)
                            .put("installations",JSONArray(listOf(JSONObject().put("id",1).put("permissions",JSONObject().put("metadata",if(writePermission)"write" else "read")))))}
                        path.startsWith("/user/installations/1/repositories?")->{check(token!=null);if(failPage)throw HttpFailure(503)
                            JSONObject().put("total_count",2).put("repositories",JSONArray(listOf(repo(1,false),repo(102,true))))}
                        else->error("Unexpected endpoint")
                    }
                }
            }
            val api=GithubApi("Iv1.syntheticfixture",tr){now}
            val d=api.begin();check(d.user=="ABCD-EFGH"&&d.interval==5L)
            check((api.poll(d) as PollResult.Retry).interval==10L&&d.nextDelay()==10L)
            check((api.poll(d) as PollResult.Retry).interval==35L&&d.nextDelay()==35L)
            check(api.poll(d)==PollResult.Pending&&d.nextDelay()==5L)
            // Same device code survives temporary failures. API-level denial
            // remains terminal and is tested separately below.

            val slower=api.poll(d) as PollResult.Slower;check(slower.interval==10L);d.interval=slower.interval
            val t=(api.poll(d) as PollResult.Granted).tokens
            check(t.access==access&&t.refresh==refresh)
            val c=api.fetch(t);check(c.installations==1&&c.login=="fixture"&&c.snapshot.repositories.size==102)
            check(c.snapshot.repositories.count{it.isPrivate==true}==1)
            check(c.snapshot.repositories.first{it.name=="repo-2"}.description==null)
            check(calls.any{it.endsWith("page=2")})
            vault.saveTokens(t);vault.saveCapture(c);check(vault.loadTokens()!!.access==access&&vault.loadCapture()!!.snapshot.repositories.size==102)
            check(dir.listFiles()!!.all{!String(it.readBytes(),Charsets.ISO_8859_1).contains("SYNTHETIC")})
            val t2=api.refresh(t);vault.saveTokens(t2);check(vault.loadTokens()!!.access==nextAccess&&vault.loadTokens()!!.refresh==nextRefresh)
            writePermission=true
            try{api.fetch(t2);error("Accepted write")}catch(e:GithubFailure){check(e.kind=="unsafe_permissions")}
            writePermission=false;failPage=true
            try{api.fetch(t2);error("Accepted failed page")}catch(e:HttpFailure){check(e.status==503)}
            check(vault.loadCapture()!!.snapshot.repositories.size==102)
            val sealed=File(dir,"capture.sealed");val bytes=sealed.readBytes();bytes[bytes.lastIndex]=(bytes.last().toInt() xor 1).toByte();sealed.writeBytes(bytes)
            val tampered=runCatching{vault.loadCapture()};check(tampered.isFailure)
            deny=true
            try{api.poll(d);error("Retried terminal denial")}catch(e:GithubFailure){check(e.kind=="access_denied")}
            deny=false
            now=d.expiresAt+1
            try{api.poll(d);error("Accepted expired code")}catch(e:GithubFailure){check(e.kind=="expired_token")}
            vault.clear();check(vault.loadTokens()==null&&vault.loadCapture()==null)
            out.putString("stream","PASS GitHub device flow mock transient timeout/503 Retry-After, pending/slow-down/expiry, expiring token rotation, pagination/public and selected private merge, unsafe write rejection, failed-page cache preservation, encrypted Android Keystore storage, corruption detection and logout\n")
            finish(Activity.RESULT_OK,out)
        }catch(e:Throwable){
            // Test type only; do not print response or credential content.
            out.putString("stream","FAIL "+e.javaClass.simpleName+"\n");finish(Activity.RESULT_CANCELED,out)
        }finally{vault.clear();dir.deleteRecursively()}
    }
}
