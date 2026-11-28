package org.qosp.notes.ui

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
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.data.model.*
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.data.repo.NotebookRepository
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.ui.editor.EditorViewModel
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/** Actual Activity + Editor callbacks, current repository contracts with N0 publication.
 * No bridge/engine, alarms, lifecycle action, native UI or server acceptance claim.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk=[28])
class ActivityActionPersistenceRegressionTest(private val action:Action) {
    enum class Action { PIN, MOVE, COMPACT_PREVIEW }
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="{0}")
        fun cases():List<Array<Any>> = Action.entries.map{arrayOf<Any>(it)}
    }
    private val initial=Note(id=11,title="\uFEFF\uFEFFN0 title e\u0301 🌲\u0000",content="\uFEFFN0 source\r\n\t\u0000tail  ",
        taskList=listOf(NoteTask(7,"inactive",true,"task-key")),attachments=listOf(Attachment(Attachment.Type.GENERIC,"content://unit/synthetic","retained","original.bin","ref-key")),
        tags=listOf(Tag("tag",31)),reminders=listOf(Reminder("reminder",11,1234)),isArchived=true,isHidden=true,isMarkdownEnabled=true,
        isPinned=false,isDeleted=false,isCompactPreview=false,screenAlwaysOn=true,color=NoteColor.Teal,notebookId=41,creationDate=100,modifiedDate=200)
    private val title="\uFEFF\uFEFFN1 title e\u0301 🌿\u0000  "
    private val content="\uFEFF\uFEFFN1 source e\u0301 🌿\r\n\t\u0000trailing\u0000  "
    private class Write(val id:Long,val owner:Job,val title:String?=null,val content:String?=null,val whole:Note?=null,val pinned:Boolean?=null,val notebookPatch:Boolean=false,val notebookId:Long?=null,val compact:Boolean?=null) {
        val permit=CompletableDeferred<Unit>();val finished=CompletableDeferred<Unit>()
    }
    private class Fixture(val activity:ActivityViewModel,val editor:EditorViewModel,val store:ViewModelStore,val repository:NoteRepository,
        val published:MutableStateFlow<Note?>,val persisted:AtomicReference<Note>,val other:AtomicReference<Note>,val patches:Channel<Write>,val writes:Channel<Write>,val background:CoroutineScope) {
        suspend fun nextPatch()=withTimeout(5000){patches.receive()}
        suspend fun nextWhole()=withTimeout(5000){writes.receive()}
        suspend fun commit(w:Write,joinOwner:Boolean=true){assertTrue(w.permit.complete(Unit));withTimeout(5000){w.finished.await();if(joinOwner)w.owner.join()}}
        suspend fun clear(){val owners=listOf(activity.viewModelScope,editor.viewModelScope).map{it.coroutineContext[Job]!!};store.clear();background.cancel();withTimeout(5000){owners.forEach{it.join()}}}
    }
    private suspend fun fixture():Fixture {
        val persisted=AtomicReference(initial);val published=MutableStateFlow<Note?>(initial)
        val other=AtomicReference(initial.copy(id=22,title="other",content="other source",isPinned=true))
        fun row(id:Long)=when(id){11L->persisted;22L->other;else->error("unexpected target $id")}
        val patches=Channel<Write>(Channel.UNLIMITED);val writes=Channel<Write>(Channel.UNLIMITED)
        val repo=mockk<NoteRepository>()
        every{repo.getById(11)} returns published
        coEvery{repo.patchEditorText(any(),any(),any())} coAnswers {
            val w=Write(firstArg(),currentCoroutineContext()[Job]!!,secondArg(),thirdArg());patches.send(w);w.permit.await()
            val current=persisted.get();assertEquals(current.id,w.id)
            persisted.set(current.copy(title=w.title ?: current.title,content=w.content ?: current.content,modifiedDate=Instant.now().epochSecond))
            w.finished.complete(Unit);Unit
        }
        coEvery{repo.updateNotes(*anyVararg(),sync=any(),expectedStorage=any())} coAnswers {
            val note=firstArg<Array<Note>>().single();assertTrue(secondArg<Boolean>())
            val w=Write(note.id,currentCoroutineContext()[Job]!!,whole=note);writes.send(w);w.permit.await()
            persisted.set(note);w.finished.complete(Unit);Unit
        }
        coEvery{repo.patchActivityPin(any(),any())} coAnswers {
            val w=Write(firstArg(),currentCoroutineContext()[Job]!!,pinned=secondArg());writes.send(w);w.permit.await()
            val current=row(w.id).get();row(w.id).set(current.copy(isPinned=requireNotNull(w.pinned),modifiedDate=Instant.now().epochSecond))
            w.finished.complete(Unit);Unit
        }
        coEvery{repo.patchActivityNotebook(any(),any())} coAnswers {
            val w=Write(firstArg(),currentCoroutineContext()[Job]!!,notebookPatch=true,notebookId=secondArg());writes.send(w);w.permit.await()
            val current=row(w.id).get();row(w.id).set(current.copy(notebookId=w.notebookId,modifiedDate=Instant.now().epochSecond))
            w.finished.complete(Unit);Unit
        }
        coEvery{repo.patchActivityCompactPreview(any(),any())} coAnswers {
            val w=Write(firstArg(),currentCoroutineContext()[Job]!!,compact=secondArg());writes.send(w);w.permit.await()
            val current=row(w.id).get();row(w.id).set(current.copy(isCompactPreview=requireNotNull(w.compact)))
            w.finished.complete(Unit);Unit
        }
        val books=mockk<NotebookRepository>()
        every{books.getAll()} returns MutableStateFlow(emptyList())
        every{books.getById(41)} returns MutableStateFlow(Notebook("retained notebook",41))
        val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
        val background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val activity=ActivityViewModel(repo,books,prefs,mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true))
        val editor=EditorViewModel(repo,books,prefs);val store=ViewModelStore()
        val factory=object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")override fun <T:ViewModel>create(modelClass:Class<T>):T=when(modelClass){ActivityViewModel::class.java->activity;EditorViewModel::class.java->editor;else->error("unexpected model")} as T
        }
        ViewModelProvider(store,factory)[ActivityViewModel::class.java];ViewModelProvider(store,factory)[EditorViewModel::class.java]
        val f=Fixture(activity,editor,store,repo,published,persisted,other,patches,writes,background)
        try{editor.initialize(11,"","",emptyList(),false,null);withTimeout(5000){editor.data.first{it.note==initial && it.nodusSelected}};return f}
        catch(error:Throwable){f.clear();throw error}
    }
    private fun invokeActual(model:ActivityViewModel,targets:Array<Note> = arrayOf(initial)):Job=when(action){
        Action.PIN->model.pinNotes(*targets)
        Action.MOVE->model.moveNotes(52,*targets)
        Action.COMPACT_PREVIEW->model.compactPreviewNotes(*targets)
    }
    private fun assertEffect(note:Note) {
        when(action){Action.PIN->assertEquals(!initial.isPinned,note.isPinned);Action.MOVE->assertEquals(52L,note.notebookId);Action.COMPACT_PREVIEW->assertTrue(note.isCompactPreview)}
    }
    private fun textHex(note:Note)=listOf(note.title,note.content).map{v->v.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}}
    @Test(timeout=20000) fun bulkTargetsAndObservedValuesStayFrozenAcrossPerRowApplication():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val second=f.other.get();val input=arrayOf(initial,second)
            val job=invokeActual(f.activity,input);val first=f.nextWhole();assertEquals(11L,first.id)
            input[1]=second.copy(id=33,isPinned=false)
            f.commit(first,joinOwner=false)
            val next=f.nextWhole();assertEquals(22L,next.id)
            if(action==Action.PIN)assertEquals(!second.isPinned,next.pinned)
            f.commit(next);withTimeout(5000){job.join()}
            assertEffect(f.persisted.get())
            when(action){Action.PIN->assertFalse(f.other.get().isPinned);Action.MOVE->assertEquals(52L,f.other.get().notebookId);Action.COMPACT_PREVIEW->assertTrue(f.other.get().isCompactPreview)}
            assertEquals(initial,f.editor.data.value.note)
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
    @Test(timeout=20000) fun oldActivityPayloadMustRetainNewTextAndCurrentUnrelatedState():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val activityJob=invokeActual(f.activity);val old=f.nextWhole()
            assertNull(old.whole);assertEquals(initial.id,old.id)
            assertSame(activityJob,old.owner);assertFalse(activityJob.isCompleted)
            when(action){Action.PIN->assertEquals(!initial.isPinned,old.pinned);Action.MOVE->{assertTrue(old.notebookPatch);assertEquals(52L,old.notebookId)};Action.COMPACT_PREVIEW->assertEquals(true,old.compact)}
            f.editor.setNoteTitle(title);val titlePatch=f.nextPatch();f.editor.setNoteContent(content)
            assertEquals(title,titlePatch.title);assertNull(titlePatch.content);f.commit(titlePatch)
            val bodyPatch=f.nextPatch();assertNull(bodyPatch.title);assertEquals(content,bodyPatch.content);f.commit(bodyPatch)
            assertEquals(textHex(initial.copy(title=title,content=content)),textHex(f.persisted.get()))
            // Controlled fixture-only current-column changes. No delete/restore or alarm
            // API is invoked. Pin is already true, so a fresh-row toggle would be wrong:
            // the submitted intent is !OBSERVED(false), i.e. set true.
            val before=f.persisted.updateAndGet{it.copy(color=NoteColor.Purple,isDeleted=true,deletionDate=9000,isPinned=if(action==Action.PIN)true else it.isPinned)}
            assertTrue(before.isDeleted);assertEquals(NoteColor.Purple,before.color);assertNotEquals(initial.modifiedDate,before.modifiedDate)
            assertEquals(initial,f.published.value);assertEquals(initial,f.editor.data.value.note)
            f.commit(old);withTimeout(5000){activityJob.join()}
            val actual=f.persisted.get();assertEffect(actual)
            coVerify(exactly=0){f.repository.updateNotes(*anyVararg(),sync=any(),expectedStorage=any())}
            coVerify(exactly=1){f.repository.patchEditorText(11,title,null)};coVerify(exactly=1){f.repository.patchEditorText(11,null,content)}
            val unrelated=actual.copy(title=before.title,content=before.content,
                isPinned=if(action==Action.PIN)before.isPinned else actual.isPinned,
                notebookId=if(action==Action.MOVE)before.notebookId else actual.notebookId,
                isCompactPreview=if(action==Action.COMPACT_PREVIEW)before.isCompactPreview else actual.isCompactPreview,
                modifiedDate=if(action==Action.COMPACT_PREVIEW)actual.modifiedDate else before.modifiedDate)
            val failures=buildList {
                if(textHex(actual)!=textHex(before))add("latest title/source overwritten")
                if(unrelated!=before)add("current unrelated state overwritten")
                if(action==Action.COMPACT_PREVIEW && actual.modifiedDate!=before.modifiedDate)add("device-only action regressed current modifiedDate")
            }
            assertTrue("$action must retain latest raw fields/current unrelated state: $failures",failures.isEmpty())
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
}
