package org.qosp.notes.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.data.model.*
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.data.repo.NotebookRepository
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** Actual VM callbacks and production IO, with a controlled repository boundary.
 * Original failing-before whole-Note test source/logs are retained separately.
 * This fake applies the new patch contract; real SQL/bridge behavior is tested separately.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class EditorPersistenceRegressionTest {
    private val initial=Note(id=11,title="A",content="a\r\n ",taskList=listOf(NoteTask(7,"inactive",true,"task-key")),
        attachments=listOf(Attachment(Attachment.Type.GENERIC,"content://unit/synthetic","retained description","original.bin","ref-key")),
        isArchived=true,isPinned=true,isHidden=true,isMarkdownEnabled=true,isLocalOnly=false,isCompactPreview=true,
        screenAlwaysOn=true,creationDate=100,modifiedDate=200,color=NoteColor.Purple,notebookId=41)
    private val other get()=initial.copy(id=22,title="Second",content="second content")
    private enum class Result { COMMITTED, CANCELLED, FAILED }
    private class Attempt(val noteId:Long,val title:String?,val content:String?,val owner:Job,val enteredBeforePredecessorFinished:Boolean) {
        val permit=CompletableDeferred<Exception?>()
        val finished=CompletableDeferred<Result>()
    }
    private class Fixture(val model:EditorViewModel,val store:ViewModelStore,val repository:NoteRepository,
        val published:Map<Long,MutableStateFlow<Note?>>,val persisted:ConcurrentHashMap<Long,Note>,
        val attempts:Channel<Attempt>,val wholeWrites:Channel<Note>) {
        suspend fun next()=withTimeout(5000){attempts.receive()}.also{assertFalse("later event entered patch before predecessor job finished",it.enteredBeforePredecessorFinished)}
        suspend fun commit(attempt:Attempt) {
            assertTrue(attempt.permit.complete(null))
            assertEquals(Result.COMMITTED,withTimeout(5000){attempt.finished.await()})
            withTimeout(5000){attempt.owner.join()}
        }
        suspend fun clear() {
            val scope=model.viewModelScope.coroutineContext[Job]!!
            store.clear()
            withTimeout(5000){scope.join()}
        }
    }
    private suspend fun fixture(provider:CloudService=CloudService.NODUS):Fixture {
        val published=mapOf(11L to MutableStateFlow<Note?>(initial),22L to MutableStateFlow<Note?>(other))
        val persisted=ConcurrentHashMap<Long,Note>().apply{put(11,initial);put(22,other)}
        val attempts=Channel<Attempt>(Channel.UNLIMITED)
        val wholeWrites=Channel<Note>(Channel.UNLIMITED)
        val previousOwner=AtomicReference<Job?>()
        val repository=mockk<NoteRepository>()
        every{repository.getById(any())} answers{published.getValue(firstArg())}
        coEvery{repository.patchEditorText(any(),any(),any())} coAnswers {
            val owner=currentCoroutineContext()[Job]!!
            val previous=previousOwner.getAndSet(owner)
            val attempt=Attempt(firstArg(),secondArg(),thirdArg(),owner,previous?.isCompleted==false)
            attempts.send(attempt)
            try {
                attempt.permit.await()?.let{throw it}
                val current=persisted.getValue(attempt.noteId)
                persisted[attempt.noteId]=current.copy(title=attempt.title ?: current.title,content=attempt.content ?: current.content)
                // Deliberately do NOT publish: VM data remains stale through both commits.
                attempt.finished.complete(Result.COMMITTED)
            } catch(cancel:CancellationException) {attempt.finished.complete(Result.CANCELLED);throw cancel}
            catch(error:Exception) {attempt.finished.complete(Result.FAILED);throw error}
            Unit
        }
        coEvery{repository.updateNotes(*anyVararg(),sync=any(),expectedStorage=false)} coAnswers {
            val note=firstArg<Array<Note>>().single();assertEquals(true,secondArg<Boolean>())
            persisted[note.id]=note;wholeWrites.send(note);Unit
        }
        val notebooks=mockk<NotebookRepository>()
        every{notebooks.getById(41)} returns MutableStateFlow(Notebook("retained notebook",41))
        val preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(provider)}
        val model=EditorViewModel(repository,notebooks,preferences)
        val store=ViewModelStore()
        val factory=object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(modelClass:Class<T>):T=model as T
        }
        assertSame(model,ViewModelProvider(store,factory)[EditorViewModel::class.java])
        val result=Fixture(model,store,repository,published,persisted,attempts,wholeWrites)
        try {
            model.initialize(11,"","",emptyList(),false,null)
            withTimeout(5000){model.data.first{it.note==initial && it.nodusSelected==(provider==CloudService.NODUS)}}
            return result
        } catch(error:Throwable){result.clear();throw error}
    }
    private fun assertUnrelatedFieldsRetained(actual:Note) {
        assertEquals(initial.toEntity(),actual.toEntity().copy(title=initial.title,content=initial.content,modifiedDate=initial.modifiedDate))
        assertEquals(initial.tags,actual.tags);assertEquals(initial.reminders,actual.reminders)
    }

    @Test(timeout=15000) fun titleAndBodyCallbacksRetainBothFieldsDespiteDelayedPublication():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try {
            val f=fixture().also{opened=it};val title=" B  \t";val body="b 🌲\r\n\t  "
            f.model.setNoteTitle(title);val titleWrite=f.next()
            assertEquals(title,titleWrite.title);assertNull(titleWrite.content)
            assertEquals(EditorViewModel.LocalSaveState.SAVING, f.model.localSaveState.value)
            f.model.setNoteContent(body) // Submitted while predecessor is blocked; no worker-order assumption.
            f.commit(titleWrite)
            val bodyWrite=f.next();assertNull(bodyWrite.title);assertEquals(body,bodyWrite.content)
            assertEquals(initial,f.model.data.value.note) // No refreshed Room snapshot to merge from.
            f.commit(bodyWrite)
            assertEquals(
                EditorViewModel.LocalSaveState.SAVED,
                withTimeout(5000) { f.model.localSaveState.first { it != EditorViewModel.LocalSaveState.SAVING } }
            )
            val final=f.persisted.getValue(11);assertUnrelatedFieldsRetained(final)
            assertEquals("latest title must survive the body callback",title,final.title)
            assertEquals("latest raw body must survive",body,final.content)
            coVerify(exactly=0){f.repository.updateNotes(*anyVararg(),sync=any())}
        } finally {opened?.clear();Dispatchers.resetMain()}
    }

    @Test(timeout=15000) fun newerBodyCallbackCannotBeOverwrittenByAnOlderCommit():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try {
            val f=fixture().also{opened=it};val older="older raw\r\n  ";val newer="newer e\u0301\t\r\n "
            f.model.setNoteContent(older);val olderWrite=f.next()
            f.model.setNoteContent(newer)
            f.commit(olderWrite)
            val newerWrite=f.next() // Later API entry requires prior JOB completion, not just a permit.
            assertEquals(older,olderWrite.content);assertEquals(newer,newerWrite.content)
            assertEquals(initial,f.model.data.value.note)
            f.commit(newerWrite)
            val final=f.persisted.getValue(11);assertUnrelatedFieldsRetained(final)
            assertEquals("latest body callback must win regardless of IO completion order",newer,final.content)
        } finally {opened?.clear();Dispatchers.resetMain()}
    }

    @Test(timeout=15000) fun clearingActualViewModelBeforeCommitCancelsThePendingLocalWrite():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try {
            val f=fixture().also{opened=it};val input="still only pending\r\n  "
            assertEquals(Unit,f.model.setNoteContent(input));val pending=f.next();assertEquals(input,pending.content)
            f.model.setNoteContent("also queued")
            f.clear()
            assertEquals(Result.CANCELLED,withTimeout(5000){pending.finished.await()})
            assertEquals(initial,f.persisted.getValue(11));assertEquals(initial,f.published.getValue(11).value)
            assertTrue(f.attempts.tryReceive().isFailure);assertUnrelatedFieldsRetained(f.persisted.getValue(11))
        } finally {opened?.clear();Dispatchers.resetMain()}
    }

    private fun failureCharacterization(withSuccessor:Boolean) {
        runTest {
                Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
                withContext(Dispatchers.Default) { // Real IO barriers need real, not virtual, deadlines.
                    var opened:Fixture?=null
                    try {
                        val f=fixture().also{opened=it};val input="not committed\r\n\t "
                        assertEquals(Unit,f.model.setNoteContent(input));val pending=f.next()
                        assertEquals(input,pending.content)
                        val next="new input after failed write\r\n  "
                        if(withSuccessor)f.model.setNoteContent(next)
                        pending.permit.complete(IOException("synthetic_local_write_failed"))
                        assertEquals(Result.FAILED,withTimeout(5000){pending.finished.await()})
                        withTimeout(5000){pending.owner.join()}
                        assertEquals(initial,f.persisted.getValue(11))
                        assertTrue(f.model.localExitError.value) // Nodus now reports the local failure without crashing the editor.
                        if(withSuccessor) {
                            val successor=f.next();assertEquals(next,successor.content)
                            f.commit(successor);assertEquals(next,f.persisted.getValue(11).content)
                            assertEquals(
                                EditorViewModel.LocalSaveState.SAVED,
                                withTimeout(5000) { f.model.localSaveState.first { it != EditorViewModel.LocalSaveState.SAVING } }
                            )
                        } else {
                            assertEquals(
                                EditorViewModel.LocalSaveState.FAILED,
                                withTimeout(5000) { f.model.localSaveState.first { it != EditorViewModel.LocalSaveState.SAVING } }
                            )
                        }
                        assertEquals(initial,f.published.getValue(11).value)
                        assertUnrelatedFieldsRetained(f.persisted.getValue(11))
                    } finally {opened?.clear();Dispatchers.resetMain()}
                }
        }
    }
    @Test(timeout=15000) fun localWriteFailureIsReportedWithoutACommitOrRemoteSaveResult()=failureCharacterization(false)
    @Test(timeout=15000) fun failedPredecessorDoesNotTerminateLaterSubmissions()=failureCharacterization(true)

    @Test(timeout=15000) fun queuedInputKeepsSubmissionTargetAfterSelectionSwitch():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try {
            val f=fixture().also{opened=it}
            f.model.setNoteTitle("first target title");val first=f.next()
            f.model.setNoteContent("raw queued for first\r\n ")
            f.model.initialize(22,"","",emptyList(),false,null)
            withTimeout(5000){f.model.data.first{it.note?.id==22L}}
            f.commit(first);val queued=f.next();assertEquals(11L,queued.noteId)
            f.commit(queued)
            assertEquals("raw queued for first\r\n ",f.persisted.getValue(11).content)
            assertEquals(other,f.persisted.getValue(22));assertUnrelatedFieldsRetained(f.persisted.getValue(11))
        } finally {opened?.clear();Dispatchers.resetMain()}
    }
    @Test(timeout=15000) fun legacyPathsKeepWholeNoteApiWhileNodusTasksUseTheirActionApi():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try {
            for(provider in listOf(CloudService.NEXTCLOUD,CloudService.NODUS)) {
                val f=fixture(provider).also{opened=it}
                if(provider==CloudService.NEXTCLOUD) {
                    f.model.setNoteTitle("legacy title");assertEquals("legacy title",withTimeout(5000){f.wholeWrites.receive()}.title)
                    f.model.setNoteContent("legacy body");assertEquals("legacy body",withTimeout(5000){f.wholeWrites.receive()}.content)
                    f.model.setColor(NoteColor.Teal);assertEquals(NoteColor.Teal,withTimeout(5000){f.wholeWrites.receive()}.color)
                } else {
                    val tasks=listOf(NoteTask(8,"Nodus task action",false,"task-other"))
                    val submitted=Channel<List<NoteTask>>(Channel.UNLIMITED)
                    coEvery{f.repository.replaceEditorTasks(11,any())} coAnswers{submitted.send(secondArg());Unit}
                    f.model.updateTaskList(tasks);assertEquals(tasks,withTimeout(5000){submitted.receive()})
                    coVerify(exactly=1){f.repository.replaceEditorTasks(11,tasks)}
                    coVerify(exactly=0){f.repository.updateNotes(*anyVararg(),sync=any())}
                }
                coVerify(exactly=0){f.repository.patchEditorText(any(),any(),any())}
                coVerify(exactly=0){f.repository.patchEditorColor(any(),any())}
                f.clear();opened=null
            }
        } finally {opened?.clear();Dispatchers.resetMain()}
    }
}
