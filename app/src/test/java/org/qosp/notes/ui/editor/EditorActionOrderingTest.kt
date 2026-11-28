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
import kotlinx.coroutines.test.*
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
import java.util.concurrent.atomic.AtomicReference

/** Actual VM submission/Job boundaries only; this fixture makes no SQL/persistence claim. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class EditorActionOrderingTest {
    private val ref=Attachment(Attachment.Type.GENERIC,"content://unit/old","old","old.bin","old-ref")
    private val addition=ref.copy(path="content://unit/new",fileName="new.bin",localKey="new-ref")
    private val initial=Note(id=11,title="raw title",content="raw source\r\n",attachments=listOf(ref),notebookId=41)
    private val other=initial.copy(id=22,title="other",content="other source")
    private enum class Outcome { COMMITTED, FAILED, CANCELLED }
    private class Attempt(val kind:String,val id:Long,val owner:Job,val attachments:List<Attachment>,val tasks:List<NoteTask>,val isList:Boolean?,val early:Boolean) {
        val permit=CompletableDeferred<Exception?>();val finished=CompletableDeferred<Outcome>()
    }
    private class Fixture(val model:EditorViewModel,val store:ViewModelStore,val attempts:Channel<Attempt>) {
        suspend fun next()=withTimeout(5000){attempts.receive()}.also{assertFalse("action entered before predecessor JOB finished",it.early)}
        suspend fun commit(a:Attempt){assertTrue(a.permit.complete(null));assertEquals(Outcome.COMMITTED,withTimeout(5000){a.finished.await()});withTimeout(5000){a.owner.join()}}
        suspend fun clear(){val owner=model.viewModelScope.coroutineContext[Job]!!;store.clear();withTimeout(5000){owner.join()}}
    }
    private suspend fun fixture():Fixture {
        val calls=Channel<Attempt>(Channel.UNLIMITED);val previous=AtomicReference<Job?>()
        suspend fun record(kind:String,id:Long,attachments:List<Attachment> = emptyList(),tasks:List<NoteTask> = emptyList(),isList:Boolean?=null) {
            val owner=currentCoroutineContext()[Job]!!;val older=previous.getAndSet(owner)
            val a=Attempt(kind,id,owner,attachments.toList(),tasks.toList(),isList,older?.isCompleted==false)
            calls.send(a)
            try{a.permit.await()?.let{throw it};a.finished.complete(Outcome.COMMITTED)}
            catch(cancel:CancellationException){a.finished.complete(Outcome.CANCELLED);throw cancel}
            catch(error:Exception){a.finished.complete(Outcome.FAILED);throw error}
        }
        val repo=mockk<NoteRepository>()
        every{repo.getById(11)} returns MutableStateFlow(initial);every{repo.getById(22)} returns MutableStateFlow(other)
        coEvery{repo.removeEditorAttachment(any(),any())} coAnswers{record("remove",firstArg(),attachments=listOf(secondArg()))}
        coEvery{repo.appendEditorAttachments(any(),any())} coAnswers{record("append",firstArg(),attachments=secondArg())}
        coEvery{repo.replaceEditorTasks(any(),any())} coAnswers{record("tasks",firstArg(),tasks=secondArg())}
        coEvery{repo.setEditorKind(any(),any())} coAnswers{record("kind",firstArg(),isList=secondArg())}
        val books=mockk<NotebookRepository>();every{books.getById(41)} returns MutableStateFlow(Notebook("book",41))
        val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
        val model=EditorViewModel(repo,books,prefs);val store=ViewModelStore()
        val factory=object:ViewModelProvider.Factory {@Suppress("UNCHECKED_CAST")override fun <T:ViewModel>create(modelClass:Class<T>):T=model as T}
        ViewModelProvider(store,factory)[EditorViewModel::class.java]
        val f=Fixture(model,store,calls)
        try{model.initialize(11,"","",emptyList(),false,null);withTimeout(5000){model.data.first{it.note==initial && it.nodusSelected}};return f}
        catch(error:Throwable){f.clear();throw error}
    }
    @Test(timeout=15000) fun fiveActionsShareOneSubmissionOrderAndFreezeMutableInputs():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};f.model.deleteAttachment(ref);val first=f.next()
            val refs=arrayOf(addition);f.model.insertAttachments(*refs);refs[0]=ref.copy(description="must not replace submitted addition")
            val task=NoteTask(7,"submitted",false,"task-key");val tasks=mutableListOf(task)
            f.model.updateTaskList(tasks);tasks[0]=task.copy(content="later mutable caller input")
            f.model.toList();f.model.toTextNote()
            assertEquals("remove",first.kind);assertEquals(listOf(ref),first.attachments);f.commit(first)
            val append=f.next();assertEquals("append",append.kind);assertEquals(listOf(addition),append.attachments);f.commit(append)
            val replace=f.next();assertEquals("tasks",replace.kind);assertEquals(listOf(task),replace.tasks);f.commit(replace)
            val checklist=f.next();assertEquals("kind",checklist.kind);assertEquals(true,checklist.isList);f.commit(checklist)
            val text=f.next();assertEquals("kind",text.kind);assertEquals(false,text.isList);f.commit(text)
            assertEquals(initial,f.model.data.value.note)
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
    @Test(timeout=15000) fun queuedActionKeepsSubmissionTargetAfterNoteSwitch():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};f.model.deleteAttachment(ref);val first=f.next()
            f.model.insertAttachments(addition);f.model.initialize(22,"","",emptyList(),false,null)
            withTimeout(5000){f.model.data.first{it.note==other}};f.commit(first)
            val queued=f.next();assertEquals(11L,queued.id);assertEquals(listOf(addition),queued.attachments);f.commit(queued)
            assertEquals(other,f.model.data.value.note)
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
    @Test(timeout=15000) fun failedActionPredecessorDoesNotCancelLaterSubmission() {
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            withContext(Dispatchers.Default){var opened:Fixture?=null
                try{
                    val f=fixture().also{opened=it};f.model.deleteAttachment(ref);val first=f.next();f.model.insertAttachments(addition)
                    first.permit.complete(IOException("synthetic_editor_action_failed"))
                    assertEquals(Outcome.FAILED,withTimeout(5000){first.finished.await()});withTimeout(5000){first.owner.join()}
                    assertTrue(f.model.localExitError.value)
                    val next=f.next();assertEquals("append",next.kind);assertEquals(listOf(addition),next.attachments);f.commit(next)
                }finally{opened?.clear();Dispatchers.resetMain()}
            }
        }
    }
}
