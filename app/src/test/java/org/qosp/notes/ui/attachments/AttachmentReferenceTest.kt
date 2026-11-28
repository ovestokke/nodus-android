package org.qosp.notes.ui.attachments

import androidx.lifecycle.viewModelScope
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.ui.attachments.dialog.AttachmentDialogViewModel
import org.qosp.notes.ui.editor.EditorViewModel
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AttachmentReferenceTest {
    @Test fun sharedBytePathsDoNotIdentifyReferences() {
        val one=Attachment(path="file:///same.bin",description="one",localKey="one")
        val two=one.copy(description="two",localKey="two")
        assertFalse(one.sameReferenceAs(two))
        assertTrue(one.sameReferenceAs(one.copy(description="renamed")))
    }

    @Test fun descriptionEditChangesOnlyTheSelectedReference():Unit=runBlocking {
        val one=Attachment(path="file:///same.bin",description="one",localKey="one")
        val two=one.copy(description="two",localKey="two")
        val note=Note(id=11,attachments=listOf(one,two))
        val repository=mockk<NoteRepository>()
        every {repository.getById(11)} returns MutableStateFlow(note)
        val updated=CompletableDeferred<Note>()
        coEvery {repository.updateNotes(*anyVararg(),sync=any(),expectedStorage=false)} coAnswers {updated.complete(firstArg<Array<Note>>().single());Unit}
        val preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NEXTCLOUD)}
        val model=AttachmentDialogViewModel(repository,preferences)
        try {
            assertEquals(two,model.getAttachment(11,two).first())
            model.updateAttachmentDescription(11,two,"only second")
            val result=withTimeout(5000){updated.await()}
            assertEquals(one,result.attachments[0])
            assertEquals(two.copy(description="only second"),result.attachments[1])
        } finally {model.viewModelScope.cancel()}
    }

    @Test fun detachChangesOnlyTheSelectedReferenceAndLeavesSourceUntouched():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val one=Attachment(path="file:///same.bin",description="one",localKey="one")
        val two=one.copy(description="two",localKey="two")
        val note=Note(id=11,content="![source](/api/v2/blobs/shared/content)",attachments=listOf(one,two))
        val repository=mockk<NoteRepository>()
        every {repository.getById(11)} returns MutableStateFlow(note)
        val updated=CompletableDeferred<Note>()
        coEvery {repository.updateNotes(*anyVararg(),sync=any(),expectedStorage=false)} coAnswers {updated.complete(firstArg<Array<Note>>().single());Unit}
        val preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true))
        val model=EditorViewModel(repository,mockk(relaxed=true),preferences)
        try {
            model.initialize(11,"","",emptyList(),false,null)
            withTimeout(5000){model.data.first {it.note!=null}}
            model.deleteAttachment(two)
            val result=withTimeout(5000){updated.await()}
            assertEquals(listOf(one),result.attachments)
            assertEquals(note.content,result.content)
        } finally {model.viewModelScope.cancel();Dispatchers.resetMain()}
    }
}
