@file:UseSerializers(StrictStringSerializer::class, StrictBooleanSerializer::class, StrictIntSerializer::class, DraftLongSerializer::class)

package org.qosp.notes.data.sync.nodus.integration

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.qosp.notes.data.sync.nodus.*
import kotlinx.serialization.encodeToString
import org.qosp.notes.data.sync.nodus.engine.newNodusId
import java.io.File

internal object DraftLongSerializer:KSerializer<Long> {
    override val descriptor=PrimitiveSerialDescriptor("DraftLong",PrimitiveKind.LONG)
    override fun serialize(encoder:Encoder,value:Long)=encoder.encodeLong(value)
    override fun deserialize(decoder:Decoder):Long {
        val value=(decoder as JsonDecoder).decodeJsonElement() as? JsonPrimitive ?: error("invalid_draft_integer")
        require(!value.isString && value.content.matches(Regex("0|[1-9][0-9]*")))
        return requireNotNull(value.longOrNull)
    }
}

@Serializable
internal data class NodusDraftScope(
    val connectionId:String,val origin:String,val realmId:String,val credentialEpoch:String,val deviceId:String,
    val localNoteId:Long,val noteId:String,val rootMappingId:String
)
@Serializable
internal data class NodusDraftReference(
    val id:String,val blobId:String,val localKey:String,val mappingId:String,val kind:String,val fileName:String,val description:String
)
@Serializable
internal data class NodusFrozenAttachmentEdit(
    val operationId:String,val requestId:String,val method:String,val path:String,val body:String,val inputVersion:Long
)
@Serializable
internal data class NodusAttachmentDraft(
    val id:String=newNodusId(),val schema:Int=1,val scope:NodusDraftScope,val observedRevision:String,
    val kind:String,val references:List<NodusDraftReference>,val attachmentId:String?=null,
    val inputVersion:Long=0,val fileName:String="",val description:String="",val order:List<String> = emptyList(),
    val frozen:NodusFrozenAttachmentEdit?=null,val confirmed:Boolean=false
) {
    init {
        require(schema==1 && kind in setOf("metadata","order") && scope.localNoteId>0 && inputVersion>=0)
        require(Regex("[0-9a-f-]{36}").matches(id));requireDecimal(observedRevision)
        NodusOrigin.parse(scope.origin);require(scope.realmId.isNotBlank())
        val ids=listOf(scope.connectionId,scope.credentialEpoch,scope.deviceId,scope.noteId,scope.rootMappingId)+references.flatMap{listOf(it.id,it.blobId,it.mappingId)}
        require(ids.all{Regex("[A-Za-z0-9_-]{1,128}").matches(it)})
        require(references.size<=1000 && references.map{it.id}.distinct().size==references.size && references.map{it.localKey}.distinct().size==references.size)
        require(references.all{it.localKey.isNotBlank() && AttachmentKind.entries.any{kind->kind.name==it.kind}})
        if(kind=="metadata")require(attachmentId!=null && references.any{it.id==attachmentId} && order.isEmpty())
        else require(attachmentId==null && order.size==references.size && order.toSet()==references.map{it.id}.toSet())
        require(!confirmed || frozen!=null && frozen.inputVersion==inputVersion)
    }
    override fun toString()="NodusAttachmentDraft([REDACTED])"
}
internal data class NodusDraftSummary(val id:String,val draft:NodusAttachmentDraft?)
internal class NodusDraftPersistenceFailure:java.io.IOException("draft_not_saved")

/** Private recoverable input, not a second server protocol. No credentials or bytes are stored.
 * Prepared requests and their original observed revision survive later input and app restarts.
 */
internal class NodusAttachmentDrafts(directory:File,private val syncDirectory:(File)->Unit={dir->
    val fd=Os.open(dir.path,OsConstants.O_RDONLY,0)
    try {Os.fsync(fd)} finally {Os.close(fd)}
}) {
    constructor(context:Context):this(File(context.filesDir,"nodus-attachment-drafts"))
    private val directory=directory.canonicalFile
    private fun ensureDirectory() {
        if(!directory.isDirectory){require(directory.mkdirs());syncDirectory(requireNotNull(directory.parentFile))}
        Os.chmod(directory.path,448) // 0700. Run on write's IO context, not during DI construction.
    }
    private val lock get()=locks.getOrPut(directory.path){Mutex()}
    private fun file(noteId:Long,id:String):AtomicFile {
        require(noteId>0 && Regex("[0-9a-f-]{36}").matches(id))
        val base=File(directory,"$noteId-$id.json")
        listOf(base,File(base.path+".bak"),File(base.path+".new")).forEach {require(it.canonicalFile==it)}
        return AtomicFile(base)
    }
    private fun read(noteId:Long,id:String):NodusAttachmentDraft {
        val raw=file(noteId,id).openRead().use {input->
            val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
            while(true){val count=input.read(buffer);if(count<0)break;require(output.size()+count<=MAX_BYTES);output.write(buffer,0,count)}
            val bytes=output.toByteArray()
            bytes.toString(Charsets.UTF_8).also {require(it.toByteArray().contentEquals(bytes))}
        }
        return NodusJson.decode(NodusAttachmentDraft.serializer(),raw).also {require(it.id==id && it.scope.localNoteId==noteId)}
    }
    private fun write(draft:NodusAttachmentDraft) {
        val body=localJson.encodeToString(draft).toByteArray()
        require(body.size<=MAX_BYTES){"draft_too_large"}
        val atomic=file(draft.scope.localNoteId,draft.id)
        var output:java.io.FileOutputStream?=null
        try {
            ensureDirectory()
            output=atomic.startWrite()
            output.write(body);output.fd.sync()
            atomic.finishWrite(output);output=null
            Os.chmod(atomic.baseFile.path,384) // 0600; never make the previous durable draft unreadable.
            syncDirectory(directory)
        } catch(_:Exception){output?.let {runCatching{atomic.failWrite(it)}};throw NodusDraftPersistenceFailure()}
    }
    suspend fun create(draft:NodusAttachmentDraft):NodusAttachmentDraft=withContext(Dispatchers.IO){lock.withLock{
        require(!file(draft.scope.localNoteId,draft.id).baseFile.exists());write(draft);draft
    }}
    suspend fun get(noteId:Long,id:String):NodusAttachmentDraft=withContext(Dispatchers.IO){lock.withLock{read(noteId,id)}}
    suspend fun list(noteId:Long):List<NodusDraftSummary> = withContext(Dispatchers.IO){lock.withLock{
        require(noteId>0)
        directory.listFiles().orEmpty().filter {it.name.matches(Regex("$noteId-[0-9a-f-]{36}\\.json(\\.bak|\\.new)?"))}.sortedByDescending {it.lastModified()}
            .map {it.name.removePrefix("$noteId-").substringBefore(".json")}.distinct().map {id->
                NodusDraftSummary(id,runCatching {read(noteId,id)}.getOrNull())
            }
    }}
    suspend fun export(noteId:Long,id:String):ByteArray=withContext(Dispatchers.IO){lock.withLock{
        val base=file(noteId,id).baseFile
        val source=listOf(base,File(base.path+".bak"),File(base.path+".new")).firstOrNull{it.isFile} ?: error("draft_unavailable")
        source.inputStream().use {input->
            val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
            while(true){val count=input.read(buffer);if(count<0)break;require(output.size()+count<=MAX_BYTES);output.write(buffer,0,count)}
            output.toByteArray()
        }
    }}
    suspend fun stage(draft:NodusAttachmentDraft,fileName:String,description:String,order:List<String> = draft.order):NodusAttachmentDraft = change(draft.scope.localNoteId,draft.id){old->
        require(old.inputVersion==draft.inputVersion){"draft_changed"}
        if(old.kind=="metadata")require(order==old.order)
        if(old.kind=="order") require(order.size==old.references.size && order.toSet()==old.references.map{it.id}.toSet()){"attachment_set_changed"}
        old.copy(inputVersion=old.inputVersion+1,fileName=fileName,description=description,order=order,confirmed=false)
    }
    suspend fun freeze(draft:NodusAttachmentDraft,prepare:(NodusAttachmentDraft)->NodusFrozenAttachmentEdit):NodusAttachmentDraft = change(draft.scope.localNoteId,draft.id){old->
        require(old.inputVersion==draft.inputVersion){"draft_changed"}
        if(old.frozen!=null)old else old.copy(frozen=prepare(old))
    }
    suspend fun confirm(draft:NodusAttachmentDraft):NodusAttachmentDraft = change(draft.scope.localNoteId,draft.id){old->
        if(old.frozen==draft.frozen && old.inputVersion==old.frozen?.inputVersion)old.copy(confirmed=true) else old
    }
    private suspend fun change(noteId:Long,id:String,transform:(NodusAttachmentDraft)->NodusAttachmentDraft):NodusAttachmentDraft = withContext(Dispatchers.IO){lock.withLock{
        val old=read(noteId,id);val next=transform(old)
        require(next.id==old.id && next.scope==old.scope && next.observedRevision==old.observedRevision && next.references==old.references && next.attachmentId==old.attachmentId && next.kind==old.kind)
        require(old.frozen==null || next.frozen==old.frozen)
        if(next!=old)write(next)
        next
    }}
    private companion object {const val MAX_BYTES=4*1024*1024;val locks=java.util.concurrent.ConcurrentHashMap<String,Mutex>()}
}
