package org.qosp.notes.data.export

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.OutputStream
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.UUID

@Serializable
internal enum class SourceProvenance { EDITOR, ROOM }
internal data class SourceExportInput(val noteId:Long,val title:String,val source:String,val provenance:SourceProvenance) {
    override fun toString()="SourceExportInput([REDACTED])"
    companion object {
        fun select(noteId:Long,storedTitle:String,storedSource:String,editor:Pair<String,String>?):SourceExportInput =
            if(editor==null)SourceExportInput(noteId,storedTitle,storedSource,SourceProvenance.ROOM)
            else SourceExportInput(noteId,editor.first,editor.second,SourceProvenance.EDITOR)
    }
}
@Serializable
internal data class SourceExportSnapshot(
    val schema:Int,val id:String,val noteId:Long,val title:String,val source:String,val provenance:SourceProvenance,
    val size:Int,val sha256:String
) {
    override fun toString()="SourceExportSnapshot([REDACTED])"
    val suggestedName get()=SourceExports.basename(title)
}

/** Immutable local export requests. No note repository, sync client, credentials or provider
 * destination is stored here. Original text/title are never sanitized or normalized.
 */
internal class SourceExports(directory:File,private val syncDirectory:(File)->Unit={dir->
    val fd=Os.open(dir.path,OsConstants.O_RDONLY,0)
    try {Os.fsync(fd)} finally {Os.close(fd)}
}) {
    constructor(context:Context):this(File(context.filesDir,"source-export-snapshots"))
    private val requestedDirectory=directory
    private val directory by lazy{requestedDirectory.canonicalFile} // Resolve only within the IO operations below.
    private val json=Json {encodeDefaults=true;ignoreUnknownKeys=false}
    private fun file(id:String):AtomicFile {
        require(ID.matches(id))
        val base=File(directory,"$id.json")
        listOf(base,File(base.path+".bak"),File(base.path+".new")).forEach{require(it.canonicalFile==it)}
        return AtomicFile(base)
    }
    suspend fun capture(input:SourceExportInput):SourceExportSnapshot=withContext(Dispatchers.IO) {
        require(input.noteId>0)
        val bytes=utf8(input.source)
        val snapshot=SourceExportSnapshot(schema=1,id=UUID.randomUUID().toString(),noteId=input.noteId,title=input.title,source=input.source,
            provenance=input.provenance,size=bytes.size,sha256=digest(bytes))
        val encoded=utf8(json.encodeToString(snapshot))
        require(encoded.size<=MAX_RECORD){"source_snapshot_too_large"}
        if(!directory.isDirectory){require(directory.mkdirs());syncDirectory(requireNotNull(directory.parentFile))}
        Os.chmod(directory.path,448)
        val atomic=file(snapshot.id)
        require(listOf("",".bak",".new").none{File(atomic.baseFile.path+it).exists()})
        var stream:java.io.FileOutputStream?=null
        try {
            stream=atomic.startWrite();stream.write(encoded);stream.fd.sync()
            atomic.finishWrite(stream);stream=null
            Os.chmod(atomic.baseFile.path,256) // 0400: a request is immutable, including after successful export.
            syncDirectory(directory)
        } catch(error:Exception){stream?.let{runCatching{atomic.failWrite(it)}};throw error}
        snapshot
    }
    suspend fun get(id:String):SourceExportSnapshot=withContext(Dispatchers.IO) {
        val atomic=file(id)
        // Immutable published records have no pending/backup sibling. Never let an
        // AtomicFile read silently replace/delete recovery evidence.
        require(listOf(".bak",".new").none{File(atomic.baseFile.path+it).exists()})
        val encoded=atomic.baseFile.inputStream().use {input->
            val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
            while(true){val count=input.read(buffer);if(count<0)break;require(output.size()+count<=MAX_RECORD);output.write(buffer,0,count)}
            output.toByteArray()
        }
        val text=encoded.toString(Charsets.UTF_8)
        require(text.toByteArray(Charsets.UTF_8).contentEquals(encoded))
        val snapshot=json.decodeFromString<SourceExportSnapshot>(text)
        require(snapshot.schema==1 && snapshot.id==id && snapshot.noteId>0 && snapshot.size>=0 && snapshot.sha256.matches(Regex("[0-9a-f]{64}")))
        val bytes=utf8(snapshot.source)
        require(bytes.size==snapshot.size && digest(bytes)==snapshot.sha256)
        snapshot
    }
    /** Validate the retained source BEFORE opening a destination. One write/close only;
     * no provider delete, cleanup truncate, implicit save or automatic retry is performed.
     */
    suspend fun write(id:String,open:()->OutputStream):SourceExportSnapshot {
        val snapshot=get(id)
        return withContext(Dispatchers.IO) {
            val bytes=utf8(snapshot.source)
            open().use {it.write(bytes)}
            snapshot
        }
    }
    companion object {
        private val ID=Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private const val MAX_RECORD=8*1024*1024
        fun utf8(source:String):ByteArray {
            val buffer=Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(source))
            return ByteArray(buffer.remaining()).also{buffer.get(it)} // No added BOM or newline; literal U+FEFF remains literal source.
        }
        private fun digest(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}
        fun basename(title:String):String {
            val safe=buildString {
                var index=0;var count=0
                while(index<title.length && count<120) {
                    val point=title.codePointAt(index)
                    if(point=='/'.code || point=='\\'.code || Character.isISOControl(point) || point in 0xD800..0xDFFF)append('_') else appendCodePoint(point)
                    index+=Character.charCount(point);count++
                }
            }.trim().trimEnd('.').takeUnless{it.isBlank() || it=="." || it==".."} ?: "note"
            return if(safe.endsWith(".md",true))safe else "$safe.md"
        }
    }
}

internal enum class SourceExportOutcome { EXPORTED, CANCELLED, UNAVAILABLE, WRITE_FAILED }
internal data class SourceExportResult(val outcome:SourceExportOutcome,val requestId:String?)

/** Activity-result binding holds only a request ID. No callback accepts a current note
 * or editor buffer, so switching notes cannot silently rebind the requested export.
 */
internal class SourceExportSession(private val exports:SourceExports) {
    var pendingId:String?=null
        private set
    fun bind(id:String){check(pendingId==null);pendingId=id}
    fun restore(id:String?){check(pendingId==null);pendingId=id}
    suspend fun complete(open:(()->OutputStream)?):SourceExportResult {
        val id=pendingId;pendingId=null
        if(open==null)return SourceExportResult(SourceExportOutcome.CANCELLED,id)
        if(id==null)return SourceExportResult(SourceExportOutcome.UNAVAILABLE,null)
        try {exports.get(id)} catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
        catch(_:Exception){return SourceExportResult(SourceExportOutcome.UNAVAILABLE,id)}
        return try {exports.write(id,open);SourceExportResult(SourceExportOutcome.EXPORTED,id)}
        catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
        catch(_:Exception){SourceExportResult(SourceExportOutcome.WRITE_FAILED,id)}
    }
}
