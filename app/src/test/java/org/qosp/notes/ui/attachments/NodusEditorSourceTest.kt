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
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.preferences.*
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.ui.editor.EditorViewModel
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NodusEditorSourceTest {
    private val source="# Exact æøå\n\n- [ ] Markdown task\n\n![alt](/api/v2/blobs/blob/content)  \n"
    private suspend fun switch(note:Note,provider:CloudService=CloudService.NODUS):Note {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val repository=mockk<NoteRepository>()
        every {repository.getById(11)} returns MutableStateFlow(note)
        val updated=CompletableDeferred<Note>()
        coEvery {repository.updateNotes(*anyVararg(),sync=any(),expectedStorage=false)} coAnswers {updated.complete(firstArg<Array<Note>>().single());Unit}
        coEvery {repository.setEditorKind(11,any())} coAnswers {updated.complete(note.copy(isList=secondArg()));Unit}
        val preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also {it.set(provider)}
        val model=EditorViewModel(repository,mockk(relaxed=true),preferences)
        return try {
            model.initialize(11,"","",emptyList(),false,null)
            withTimeout(5000){model.data.first{it.note!=null && it.nodusSelected==(provider==CloudService.NODUS)}}
            if(note.isList)model.toTextNote() else model.toList()
            val result=withTimeout(5000){updated.await()}
            if(provider==CloudService.NODUS){
                coVerify(exactly=1){repository.setEditorKind(11,!note.isList)}
                coVerify(exactly=0){repository.updateNotes(*anyVararg(),sync=any())}
            }
            result
        } finally {model.viewModelScope.cancel();Dispatchers.resetMain()}
    }
    @Test fun nodusKindSwitchRetainsExactSourceAndTheInactiveChecklist():Unit=runBlocking {
        val note=Note(id=11,content=source,taskList=listOf(NoteTask(7,"retained task",true,"stable-task")))
        val list=switch(note)
        assertTrue(list.isList);assertEquals(source,list.content);assertEquals(note.taskList,list.taskList)
        val text=switch(note.copy(isList=true))
        assertFalse(text.isList);assertEquals(source,text.content);assertEquals(note.taskList,text.taskList)
    }
    @Test fun markdownTaskSyntaxIsNotImplicitlyImportedAsCanonicalItems():Unit=runBlocking {
        val list=switch(Note(id=11,content=source))
        assertTrue(list.taskList.isEmpty());assertEquals(source,list.content)
    }
    @Test fun legacyProviderConversionBehaviorIsNotChanged():Unit=runBlocking {
        val note=Note(id=11,content=source,taskList=listOf(NoteTask(7,"task",true)),isList=true)
        val text=switch(note,CloudService.NEXTCLOUD)
        assertEquals(note.taskListToString(),text.content);assertTrue(text.taskList.isEmpty())
    }
}
