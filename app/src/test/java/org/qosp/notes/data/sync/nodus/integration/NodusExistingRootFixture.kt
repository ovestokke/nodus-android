package org.qosp.notes.data.sync.nodus.integration

import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.storage.*

/** Synthetic existing-server-note fixture, not a canonical receipt or transport claim. */
internal suspend fun NodusDao.existingRootFixture(noteId:Long,mappingId:String,wireId:String,localKey:String):NodusMapping {
    val root=mappingByLocalRow("c",NodusResourceType.NOTE,noteId) ?: NodusMapping("c",mappingId,NodusResourceType.NOTE,"",wireId,localKey,noteId).also { addMappings("c",listOf(it)) }
    if(root.localKey.startsWith("enrollment:")) {
        // Reuse the actual reserved identity; this fixture models an already-enrolled PATCH.
        val base=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(id=root.wireId,revision="1",notebookId=null,tagIds=emptyList(),items=emptyList(),attachments=emptyList(),reminders=emptyList(),primaryReminderId=null)
        val previous=tracking("c",root.mappingId) ?: NodusTracking("c",root.mappingId,0,null,null)
        recordProjectionBase(previous.copy(baseRevision="1",baseBody=NodusJson.encode(V2Note.serializer(),base).toByteArray(Charsets.UTF_8)))
    }
    return root
}
