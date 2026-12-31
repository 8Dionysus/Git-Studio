package work.maister.gitstudio

import android.content.Context
import android.util.AtomicFile
import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class HistoryEntry(val digest:String,val sourceDigest:String,val importedAt:Long,val exportedAt:Long,val repositories:Int)
internal data class Stored(val snapshot:Snapshot?,val active:HistoryEntry?,val history:List<HistoryEntry>,val recovered:Boolean=false)

/** Immutable validated cache blobs; atomic active pointer. Invalid imports never mutate existing state. */
internal class SnapshotStore(context:Context,customRoot:File?=null){
    companion object{private val stateLock=Any()}
    private val root=customRoot?:File(context.noBackupFilesDir,"git-studio-v1")
    private val blobs=File(root,"snapshots")
    private val pointer=AtomicFile(File(root,"history.json"))
    private val sha=Regex("[a-f0-9]{64}")
    private data class Index(val active:String?,val history:List<HistoryEntry>)
    private fun prepare(){check(blobs.isDirectory||blobs.mkdirs()){"Snapshot cache unavailable"}}
    private fun syncDir(dir:File){
        val fd=Os.open(dir.absolutePath,OsConstants.O_RDONLY,0)
        try{Os.fsync(fd)}finally{Os.close(fd)}
    }
    private fun blob(digest:String):File{
        require(sha.matches(digest))
        return File(blobs,"$digest.json")
    }
    private fun readIndex():Index {
        if(!pointer.baseFile.exists()&&!File(pointer.baseFile.path+".bak").exists())return Index(null,emptyList())
        val json=pointer.openRead().use{JSONObject(String(SnapshotCodec.read(it),Charsets.UTF_8))}
        val rows=json.getJSONArray("history")
        require(rows.length()<=100)
        val entries=(0 until rows.length()).map{n->
            val r=rows.getJSONObject(n)
            val d=r.getString("digest");val source=r.getString("source_digest")
            require(sha.matches(d)&&sha.matches(source))
            HistoryEntry(d,source,r.getLong("imported_at"),r.getLong("exported_at"),r.getInt("repositories"))
        }
        require(entries.map{it.digest}.toSet().size==entries.size)
        val active=if(json.isNull("active"))null else json.getString("active")
        require(active==null||entries.any{it.digest==active})
        return Index(active,entries)
    }
    private fun writeIndex(index:Index){
        val rows=JSONArray()
        index.history.forEach{e->rows.put(JSONObject().put("digest",e.digest).put("source_digest",e.sourceDigest)
            .put("imported_at",e.importedAt).put("exported_at",e.exportedAt).put("repositories",e.repositories))}
        val bytes=JSONObject().put("active",index.active?:JSONObject.NULL).put("history",rows).toString().toByteArray(Charsets.UTF_8)
        val out=pointer.startWrite()
        try{out.write(bytes);out.fd.sync();pointer.finishWrite(out)}catch(e:Exception){pointer.failWrite(out);throw e}
        syncDir(root)
        require(readIndex()==index){"Snapshot history publication failed"}
    }
    private fun readBlob(entry:HistoryEntry):Snapshot{
        val bytes=blob(entry.digest).inputStream().use(SnapshotCodec::read)
        require(SnapshotCodec.digest(bytes)==entry.digest){"Stored snapshot checksum mismatch"}
        return SnapshotCodec.validate(bytes).snapshot
    }
    fun load():Stored=synchronized(stateLock){
        val index=readIndex()
        if(index.history.isEmpty())return@synchronized Stored(null,null,emptyList())
        val chosen=index.history.find{it.digest==index.active}
        if(chosen!=null)runCatching{readBlob(chosen)}.getOrNull()?.let{return@synchronized Stored(it,chosen,index.history)}
        for(candidate in index.history){
            if(candidate==chosen)continue
            runCatching{readBlob(candidate)}.getOrNull()?.let{return@synchronized Stored(it,candidate,index.history,true)}
        }
        return@synchronized Stored(null,null,index.history,true)
    }
    fun importSnapshot(input:InputStream):Stored=synchronized(stateLock){
        val validated=SnapshotCodec.validate(SnapshotCodec.read(input))
        val id=SnapshotCodec.digest(validated.canonical)
        val index=readIndex()
        val previous=index.history.find{it.digest==id}
        require(previous!=null||index.history.size<100){"Snapshot history limit reached"}
        prepare()
        val dest=blob(id)
        if(dest.exists()){
            // Never overwrite a previous immutable blob.
            require(dest.inputStream().use{SnapshotCodec.digest(SnapshotCodec.read(it))}==id){"Existing snapshot checksum mismatch"}
        }else{
            val part=File.createTempFile(".snapshot-", ".json",blobs)
            try{
                FileOutputStream(part).use{it.write(validated.canonical);it.fd.sync()}
                require(part.inputStream().use{SnapshotCodec.digest(SnapshotCodec.read(it))}==id)
                require(!dest.exists())
                Files.move(part.toPath(),dest.toPath(),StandardCopyOption.ATOMIC_MOVE)
                syncDir(blobs)
            }finally{part.delete()}
        }
        val record=previous?:HistoryEntry(id,validated.sourceDigest,System.currentTimeMillis()/1000,validated.snapshot.exportedAt,validated.snapshot.repositories.size)
        val history=listOf(record)+index.history.filter{it.digest!=id}
        writeIndex(Index(id,history))
        return@synchronized Stored(validated.snapshot,record,history)
    }
    fun select(digest:String):Stored=synchronized(stateLock){
        val index=readIndex()
        val chosen=index.history.firstOrNull{it.digest==digest}?:error("Snapshot not found")
        val data=readBlob(chosen)
        writeIndex(Index(chosen.digest,index.history))
        return@synchronized Stored(data,chosen,index.history)
    }
}
