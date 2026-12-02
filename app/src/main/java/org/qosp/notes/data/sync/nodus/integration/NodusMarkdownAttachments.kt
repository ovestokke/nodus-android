package org.qosp.notes.data.sync.nodus.integration

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.NodusImagePreview
import org.qosp.notes.data.sync.nodus.engine.wireString
import org.qosp.notes.data.sync.nodus.storage.NodusResourceType
import org.qosp.notes.data.sync.nodus.storage.NodusNoteText
import java.time.Instant

internal data class NodusSourceRange(val noteId:Long,val source:String,val start:Int,val end:Int)
internal data class NodusMarkdownAttachment(
    val binding:NodusAssetBinding,val epoch:String,val deviceId:String,val observedRevision:String,
    val fileName:String,val description:String,val sha256:String,val size:String,val image:Boolean
) {
    val destination get()="/api/v2/blobs/${binding.blobId}/content"
    val label get()=fileName.ifEmpty{description}.ifEmpty{"Attachment"}
}

/** Picker observations are not authority to insert later: recheck source, scope and the
 * selected REF identity, including when another live ref points to the same blob.
 */
internal class NodusMarkdownAttachments(private val db:AppDatabase,private val bridge:NodusAppBridge,private val assets:NodusLocalAssets) {
    private val dao get()=db.nodusDao
    suspend fun choices(noteId:Long):List<NodusMarkdownAttachment> {
        val id=dao.integration()?.configuredConnectionId ?: return emptyList()
        val connection=dao.connection(id) ?: return emptyList()
        val realm=connection.realmId ?: return emptyList()
        val root=dao.mappingByLocalRow(id,NodusResourceType.NOTE,noteId)?.takeUnless{it.localRowDetached} ?: return emptyList()
        val revision=dao.tracking(id,root.mappingId)?.baseRevision ?: return emptyList()
        val local=db.noteDao.getById(noteId).first() ?: return emptyList()
        val note=dao.snapshot(id,NodusResourceType.NOTE,root.wireId)?.let{NodusJson.decode(V2Note.serializer(),wireString(it.body))} ?: return emptyList()
        if(note.state==NoteState.PURGED)return emptyList()
        return note.attachments.filterNot{it.deleted}.sortedBy{it.position}.mapNotNull {ref->
            val map=dao.mappingByWire(id,NodusResourceType.ATTACHMENT,ref.id,root.wireId)?.takeUnless{it.localRowDetached} ?: return@mapNotNull null
            val blob=dao.blob(id,ref.blobId) ?: return@mapNotNull null
            val metadata=dao.snapshot(id,NodusResourceType.BLOB,ref.blobId)?.let{NodusJson.decode(V2Blob.serializer(),wireString(it.body))} ?: return@mapNotNull null
            if(metadata.state!=BlobState.READY || metadata.sha256!=blob.sha256 || metadata.size!=blob.size || blob.sourceUri==null ||
                local.attachments.none{it.localKey==map.localKey && it.path==blob.sourceUri})return@mapNotNull null
            val binding=NodusAssetBinding(id,NodusOrigin.parse(connection.origin).toString(),realm,noteId,note.id,ref.id,ref.blobId)
            val image=if(ref.kind==AttachmentKind.IMAGE && metadata.mediaType in NodusImagePreview.TYPES && metadata.size.toLong()<=NodusImagePreview.MAX_BYTES) {
                try {assets.resolve(noteId,"/api/v2/blobs/${ref.blobId}/content",true,ref.id);true}
                catch(cancel:CancellationException){throw cancel} catch(_:Exception){false}
            } else false
            NodusMarkdownAttachment(binding,connection.credentialEpoch,connection.deviceId,revision,ref.fileName,ref.description,metadata.sha256,metadata.size,image)
        }
    }
    suspend fun insert(range:NodusSourceRange,choice:NodusMarkdownAttachment,image:Boolean):String {
        require(!image || choice.image){"image_unavailable"}
        val available=assets.resolve(range.noteId,choice.destination,image,choice.binding.attachmentId)
        require(available.binding==choice.binding && available.sha256==choice.sha256 && available.size==choice.size){"attachment_changed"}
        val replacement=insertSource(range,choice,image)
        val replacementBytes=requireNotNull(NodusNoteText.utf8(replacement))
        require(replacementBytes.size<=1048576){"input_invalid"}
        return bridge.mutate(expectedStorage=true, scope=NodusMutationScope.Entities(noteIds=setOf(range.noteId))) {
            db.withTransaction {
                val connection=requireNotNull(dao.connection(choice.binding.connectionId))
                require(dao.integration()?.configuredConnectionId==choice.binding.connectionId && NodusOrigin.parse(connection.origin).toString()==choice.binding.origin &&
                    connection.realmId==choice.binding.realmId && connection.credentialEpoch==choice.epoch && connection.deviceId==choice.deviceId){"scope_changed"}
                val root=requireNotNull(dao.mappingByLocalRow(connection.connectionId,NodusResourceType.NOTE,range.noteId))
                require(!root.localRowDetached && root.wireId==choice.binding.noteId && dao.tracking(connection.connectionId,root.mappingId)?.baseRevision==choice.observedRevision){"version_changed"}
                val local=requireNotNull(db.noteDao.getById(range.noteId).first())
                require(!local.isList && local.content==range.source){"source_changed"}
                val snapshot=requireNotNull(dao.snapshot(connection.connectionId,NodusResourceType.NOTE,root.wireId))
                val note=NodusJson.decode(V2Note.serializer(),wireString(snapshot.body))
                require(note.id==root.wireId && note.state!=NoteState.PURGED){"attachment_changed"}
                val ref=requireNotNull(note.attachments.firstOrNull{it.id==choice.binding.attachmentId && it.blobId==choice.binding.blobId && !it.deleted && (!image || it.kind==AttachmentKind.IMAGE)}){"attachment_changed"}
                val map=requireNotNull(dao.mappingByWire(connection.connectionId,NodusResourceType.ATTACHMENT,ref.id,root.wireId))
                val blob=requireNotNull(dao.blob(connection.connectionId,ref.blobId))
                val metadata=NodusJson.decode(V2Blob.serializer(),wireString(requireNotNull(dao.snapshot(connection.connectionId,NodusResourceType.BLOB,ref.blobId)).body))
                require(metadata.state==BlobState.READY && metadata.sha256==choice.sha256 && metadata.size==choice.size){"attachment_changed"}
                require(!map.localRowDetached && local.attachments.any{it.localKey==map.localKey && it.path==blob.sourceUri}){"attachment_changed"}
                NodusNoteText.requireUtf8(db.noteDao.textEncoding())
                check(db.noteDao.patchEditorText(local.id,null,replacementBytes,Instant.now().epochSecond)==1){"editor_target_missing"}
                replacement
            }
        }
    }
    companion object {
        fun insertSource(range:NodusSourceRange,choice:NodusMarkdownAttachment,image:Boolean):String {
            require(!image || choice.image){"image_unavailable"}
            require(range.start in 0..range.end && range.end<=range.source.length){"selection_changed"}
            fun boundary(index:Int)=index==0 || index==range.source.length || !(range.source[index].isLowSurrogate() && range.source[index-1].isHighSurrogate())
            require(boundary(range.start) && boundary(range.end)){"selection_changed"}
            val selected=range.source.substring(range.start,range.end)
            val label=selected.ifEmpty{if(image)choice.description.ifEmpty{choice.label}else choice.label}
            val escaped=buildString {label.forEach {char->
                when(char) {
                    '\n' -> append("&#10;")
                    '\r' -> append("&#13;")
                    else -> {
                        if(char.code in 33..47 || char.code in 58..64 || char.code in 91..96 || char.code in 123..126)append('\\')
                        append(char)
                    }
                }
            }}
            val markdown="${if(image)"!" else ""}[$escaped](${choice.destination})"
            return range.source.substring(0,range.start)+markdown+range.source.substring(range.end)
        }
    }
}
