package org.qosp.notes.data.sync.nodus.integration

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.NodusResourceType
import java.io.InputStream

internal data class NodusAssetBinding(
    val connectionId: String, val origin: String, val realmId: String,
    val localNoteId: Long, val noteId: String, val attachmentId: String, val blobId: String
)

internal class NodusLocalAsset(
    val binding: NodusAssetBinding, val destination: String, val inlineImage: Boolean,
    val fileId: String, val size: String, val sha256: String, val mediaType: String,
    val fileName: String, val description: String
) {
    override fun toString() = "NodusLocalAsset([REDACTED])"
}

internal class NodusOpenedAsset(val asset: NodusLocalAsset, val stream: InputStream) : java.io.Closeable {
    override fun close() = stream.close()
    override fun toString() = "NodusOpenedAsset([REDACTED])"
}

internal class NodusAssetUnavailable : Exception("asset_unavailable")

/** Offline reader only: never reads credentials, follows a URL, fetches bytes, or rewrites source.
 * A URL is useful only within a projected note's current live attachment membership.
 */
internal class NodusLocalAssets(private val db: AppDatabase, private val bytes: NodusByteStore) {
    private val dao get() = db.nodusDao

    suspend fun resolve(localNoteId: Long, destination: String, inlineImage: Boolean, attachmentId: String? = null): NodusLocalAsset =
        withContext(Dispatchers.IO) {
            openInternal(localNoteId, destination, inlineImage, attachmentId).use { it.asset }
        }

    @androidx.annotation.WorkerThread
    suspend fun open(localNoteId: Long, destination: String, inlineImage: Boolean, attachmentId: String? = null): NodusOpenedAsset =
        openInternal(localNoteId, destination, inlineImage, attachmentId)

    @androidx.annotation.WorkerThread
    suspend fun open(asset: NodusLocalAsset): InputStream {
        // A picker, recycled view, detach or connection switch may outlive the first lookup.
        val opened = openInternal(asset.binding.localNoteId, asset.destination, asset.inlineImage, asset.binding.attachmentId)
        val current = opened.asset
        if (current.binding != asset.binding || current.sha256 != asset.sha256 || current.size != asset.size || current.fileId != asset.fileId) {
            opened.close()
            throw NodusAssetUnavailable()
        }
        return opened.stream
    }

    private suspend fun openInternal(localNoteId: Long, destination: String, inlineImage: Boolean, attachmentId: String?): NodusOpenedAsset {
        val blobId = blobId(destination) ?: throw NodusAssetUnavailable()
        val connectionId = dao.integration()?.configuredConnectionId ?: throw NodusAssetUnavailable()
        val connection = dao.connection(connectionId) ?: throw NodusAssetUnavailable()
        val realm = connection.realmId?.takeIf { it.isNotBlank() } ?: throw NodusAssetUnavailable()
        val origin = NodusOrigin.parse(connection.origin).toString()
        val root = dao.mappingByLocalRow(connectionId, NodusResourceType.NOTE, localNoteId)
            ?.takeUnless { it.localRowDetached } ?: throw NodusAssetUnavailable()
        val local = db.noteDao.getById(localNoteId).first() ?: throw NodusAssetUnavailable()
        val snapshot = dao.snapshot(connectionId, NodusResourceType.NOTE, root.wireId) ?: throw NodusAssetUnavailable()
        val note = NodusJson.decode(V2Note.serializer(), wireString(snapshot.body))
        if (note.id != root.wireId || note.state == NoteState.PURGED) throw NodusAssetUnavailable()
        val blob = dao.blob(connectionId, blobId) ?: throw NodusAssetUnavailable()
        val metadata = dao.snapshot(connectionId, NodusResourceType.BLOB, blobId)?.let {
            NodusJson.decode(V2Blob.serializer(), wireString(it.body))
        } ?: throw NodusAssetUnavailable()
        if (metadata.id != blobId || metadata.state != BlobState.READY || metadata.size != blob.size || metadata.sha256 != blob.sha256)
            throw NodusAssetUnavailable()
        val source = blob.sourceUri ?: throw NodusAssetUnavailable()
        val reference = note.attachments.sortedBy { it.position }.firstOrNull { ref ->
            !ref.deleted && ref.blobId == blobId && (attachmentId == null || ref.id == attachmentId) && (!inlineImage || ref.kind == AttachmentKind.IMAGE) &&
                dao.mappingByWire(connectionId, NodusResourceType.ATTACHMENT, ref.id, note.id)?.let { map ->
                    !map.localRowDetached && local.attachments.any {
                        it.localKey == map.localKey && it.path == source && (!inlineImage || it.type == org.qosp.notes.data.model.Attachment.Type.IMAGE)
                    }
                } == true
        } ?: throw NodusAssetUnavailable()
        if (inlineImage && (metadata.size.toLong() > NodusImagePreview.MAX_BYTES || metadata.mediaType !in NodusImagePreview.TYPES))
            throw NodusAssetUnavailable()
        val id = bytes.idFromUri(source)
        val verified = bytes.openVerifiedWithProof(id, metadata.size, metadata.sha256)
        try {
            if (inlineImage) {
                if (NodusImagePreview.mediaType(verified.stream) != metadata.mediaType) throw NodusAssetUnavailable()
                verified.stream.channel.position(0)
            }
            if (!bytes.isCurrent(verified.proof) || dao.integration()?.configuredConnectionId != connectionId || dao.connection(connectionId) != connection)
                throw NodusAssetUnavailable()
            val asset = NodusLocalAsset(
                NodusAssetBinding(connectionId, origin, realm, localNoteId, note.id, reference.id, blobId),
                destination, inlineImage, id, metadata.size, metadata.sha256, metadata.mediaType, reference.fileName, reference.description
            )
            return NodusOpenedAsset(asset, verified.stream)
        } catch (error: Throwable) {
            verified.stream.close()
            throw error
        }
    }

    companion object {
        fun blobId(destination: String): String? = Regex("^/api/v2/blobs/([A-Za-z0-9_-]{1,128})/content$")
            .matchEntire(destination)?.groupValues?.get(1)
    }
}
