package work.maister.gitstudio

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID

/** Debug-only synthetic parser/cache checks; never uses user snapshots. */
class SnapshotQaInstrumentation:Instrumentation(){
    override fun onCreate(arguments:Bundle?){super.onCreate(arguments);start()}
    override fun onStart(){
        val root=File(targetContext.cacheDir,"studio-qa-"+UUID.randomUUID())
        val result=Bundle()
        try{
            fun fixture(name:String)=targetContext.assets.open(name).use{SnapshotCodec.read(it)}
            fun reject(block:()->Unit){var rejected=false;try{block()}catch(_:Exception){rejected=true};check(rejected)}
            val producer=SnapshotCodec.validate(fixture("fedora-generated-v1.json")).snapshot
            check(producer.repositories.single().coverage.releases=="cached"&&producer.repositories.single().backup!!.gitBundle==null)
            val original=fixture("git-studio-portable-v1.json")
            val validated=SnapshotCodec.validate(original)
            val repo=validated.snapshot.repositories.single()
            check(repo.source=="github"&&repo.coverage.releases=="archived"&&repo.releases!!.single().tag=="v0.2.0")
            check(repo.refs!!.size==2&&repo.backup!!.gitBundle!!.refsCount==2L)
            val partial=SnapshotCodec.validate(fixture("studio-partial-v1.json")).snapshot.repositories.single()
            check(partial.coverage.releases=="archived_partial"&&partial.backup!!.gitBundle!!.receiptOnly==true)
            check(partial.releases!!.single().tag==null&&partial.releases.single().assets!!.single().name==null)
            val store=SnapshotStore(targetContext,root)
            check(store.load().snapshot==null)
            val first=store.importSnapshot(ByteArrayInputStream(fixture("studio-multi-v1.json")))
            check(first.history.size==1&&first.snapshot!!.repositories.size==3)
            val firstId=first.active!!.digest
            reject{store.importSnapshot(ByteArrayInputStream(fixture("studio-malformed.json")))}
            check(store.load().active!!.digest==firstId&&store.load().history.size==1)
            val token=JSONObject(String(original)).put("auth_token","synthetic-credential-marker")
            reject{store.importSnapshot(ByteArrayInputStream(token.toString().toByteArray()))}
            val hidden=JSONObject(String(original))
            hidden.getJSONArray("repositories").getJSONObject(0).put("description","ghp_SYNTHETIC_NOT_REAL")
            reject{store.importSnapshot(ByteArrayInputStream(hidden.toString().toByteArray()))}
            reject{store.importSnapshot(ByteArrayInputStream(original+byteArrayOf(7)))}
            val wrongRef=JSONObject(String(original))
            wrongRef.getJSONArray("repositories").getJSONObject(0).getJSONArray("refs").getJSONObject(0).put("object_id","invalid")
            reject{store.importSnapshot(ByteArrayInputStream(wrongRef.toString().toByteArray()))}
            val dup=JSONObject(String(original))
            dup.getJSONArray("repositories").put(dup.getJSONArray("repositories").getJSONObject(0))
            reject{store.importSnapshot(ByteArrayInputStream(dup.toString().toByteArray()))}
            check(store.load().active!!.digest==firstId&&store.load().history.size==1)
            val second=store.importSnapshot(ByteArrayInputStream(fixture("studio-update-v1.json")))
            val secondId=second.active!!.digest
            check(firstId!=secondId&&second.history.size==2)
            check(SnapshotStore(targetContext,root).load().snapshot!!.repositories.first().name=="Sample Studio Updated")
            check(store.select(firstId).snapshot!!.repositories.first().name=="Sample Studio")
            check(store.select(secondId).history.size==2)
            File(root,"snapshots/$secondId.json").writeText("corrupt synthetic cache")
            val fallback=SnapshotStore(targetContext,root).load()
            check(fallback.recovered&&fallback.active!!.digest==firstId&&fallback.history.size==2)
            check(File(root,"snapshots").listFiles()!!.size==2)
            result.putString("stream","PASS: actual Fedora exporter output and receipt fixture, multi-repo/partial receipts, bounded validated import, malformed/credential/invalid ref/duplicate rejection, previous preserved, update/history/offline reopen, corrupt active fallback")
            finish(Activity.RESULT_OK,result)
        }catch(e:Throwable){result.putString("stream","FAIL: "+e.stackTraceToString());finish(Activity.RESULT_CANCELED,result)}
        finally{root.deleteRecursively()}
    }
}
