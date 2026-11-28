package org.qosp.notes.ui.attachments

import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.qosp.notes.components.backup.BackupManager
import org.qosp.notes.data.Backup
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.repo.NoteRepository

class AttachmentMetadataRestoreTest {
    @Test fun infoOnlyRestoreDoesNotMistakeCanonicalFilenameForAnArchiveStoragePath():Unit=runBlocking {
        val attachment=Attachment(Attachment.Type.IMAGE,"content://original/retained","description","../original.png","local-key")
        val saved=slot<Note>()
        val notes=mockk<NoteRepository>()
        coEvery {notes.insertNote(capture(saved),any())} returns 22
        val manager=BackupManager(1,notes,mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true))
        manager.restoreNotesFromBackup(Backup(1,setOf(Note(id=11,attachments=listOf(attachment)))))
        assertEquals(attachment,saved.captured.attachments.single())
    }
}
