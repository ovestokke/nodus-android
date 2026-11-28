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
import java.time.Instant
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Actual VM callbacks and real IO, controlled CURRENT repository contracts. No engine,
 * SQL, encoding transform or refreshed publication: this isolates stale payload loss.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class EditorMetadataPersistenceRegressionTest {
    private val initial=Note(id=11,title="\uFEFF\uFEFFN0 title e\u0301 🌲\u0000",content="\uFEFFN0 source\r\n\t\u0000tail\u0000  ",
        taskList=listOf(NoteTask(7,"inactive",true,"retained-task-key")),
        attachments=listOf(Attachment(Attachment.Type.GENERIC,"content://unit/synthetic","retained description","original.bin","retained-ref-key")),
        tags=listOf(Tag("retained tag",31)),reminders=listOf(Reminder("retained reminder",11,1234)),
        isArchived=true,isPinned=true,isHidden=true,isMarkdownEnabled=true,isLocalOnly=false,isCompactPreview=true,
        screenAlwaysOn=true,creationDate=100,modifiedDate=200,color=NoteColor.Purple,notebookId=41)
    private val other get()=initial.copy(id=22,title="other title",content="other source")
    private enum class Outcome { COMMITTED, FAILED, CANCELLED }
    private class Write(val id:Long,val owner:Job,val title:String?=null,val content:String?=null,val whole:Note?=null,
        val color:NoteColor?=null,val enteredBeforePredecessorFinished:Boolean=false) {
        val permit=CompletableDeferred<Exception?>()
        val finished=CompletableDeferred<Outcome>()
    }
    private suspend fun apply(write:Write,block:()->Unit) {
        try{write.permit.await()?.let{throw it};block();write.finished.complete(Outcome.COMMITTED)}
        catch(cancel:CancellationException){write.finished.complete(Outcome.CANCELLED);throw cancel}
        catch(error:Exception){write.finished.complete(Outcome.FAILED);throw error}
    }
    private class Fixture(val model:EditorViewModel,val store:ViewModelStore,val repository:NoteRepository,
        val published:MutableStateFlow<Note?>,val persisted:AtomicReference<Note>,val otherPersisted:AtomicReference<Note>,
        val patches:Channel<Write>,val colors:Channel<Write>) {
        suspend fun patch()=withTimeout(5000){patches.receive()}
        suspend fun metadata()=withTimeout(5000){colors.receive()}.also{assertFalse("color entered before predecessor JOB completed",it.enteredBeforePredecessorFinished)}
        suspend fun commit(write:Write) {
            assertTrue(write.permit.complete(null))
            assertEquals(Outcome.COMMITTED,withTimeout(5000){write.finished.await()})
            withTimeout(5000){write.owner.join()}
        }
        suspend fun clear() {
            val owner=model.viewModelScope.coroutineContext[Job]!!
            store.clear();withTimeout(5000){owner.join()}
        }
    }
    private suspend fun fixture():Fixture {
        val published=MutableStateFlow<Note?>(initial)
        val persisted=AtomicReference(initial);val otherPersisted=AtomicReference(other)
        val publishedOther=MutableStateFlow<Note?>(other)
        val patches=Channel<Write>(Channel.UNLIMITED);val colors=Channel<Write>(Channel.UNLIMITED)
        val wholeWrites=Channel<Write>(Channel.UNLIMITED);val previousColor=AtomicReference<Job?>()
        val repository=mockk<NoteRepository>()
        every{repository.getById(11)} returns published
        every{repository.getById(22)} returns publishedOther
        fun row(id:Long)=when(id){11L->persisted;22L->otherPersisted;else->error("unexpected target")}
        coEvery{repository.patchEditorText(any(),any(),any())} coAnswers {
            val write=Write(firstArg(),currentCoroutineContext()[Job]!!,secondArg(),thirdArg())
            patches.send(write)
            apply(write){val current=row(write.id).get();row(write.id).set(current.copy(title=write.title ?: current.title,content=write.content ?: current.content,modifiedDate=Instant.now().epochSecond))}
            // Match field-patch semantics; intentionally keep VM publication at N0.
            Unit
        }
        coEvery{repository.updateNotes(*anyVararg(),sync=any())} coAnswers {
            val note=firstArg<Array<Note>>().single();assertTrue(secondArg<Boolean>())
            val write=Write(note.id,currentCoroutineContext()[Job]!!,whole=note)
            wholeWrites.send(write)
            apply(write){row(note.id).set(note)} // Retain the whole-Note contract; Nodus color must not call it.
            Unit
        }
        coEvery{repository.patchEditorColor(any(),any())} coAnswers {
            val owner=currentCoroutineContext()[Job]!!;val previous=previousColor.getAndSet(owner)
            val write=Write(firstArg(),owner,color=secondArg(),enteredBeforePredecessorFinished=previous?.isCompleted==false)
            colors.send(write)
            apply(write){val current=row(write.id).get();row(write.id).set(current.copy(color=requireNotNull(write.color),modifiedDate=Instant.now().epochSecond))}
            Unit
        }
        val notebooks=mockk<NotebookRepository>()
        every{notebooks.getById(41)} returns MutableStateFlow(Notebook("retained notebook",41))
        val preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
        val model=EditorViewModel(repository,notebooks,preferences);val store=ViewModelStore()
        val factory=object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(modelClass:Class<T>):T=model as T
        }
        assertSame(model,ViewModelProvider(store,factory)[EditorViewModel::class.java])
        val fixture=Fixture(model,store,repository,published,persisted,otherPersisted,patches,colors)
        try {
            model.initialize(11,"","",emptyList(),false,null)
            withTimeout(5000){model.data.first{it.note==initial && it.nodusSelected}}
            return fixture
        }catch(error:Throwable){fixture.clear();throw error}
    }
    private fun textHex(note:Note)=listOf(note.title,note.content).map{value->value.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}}
    private fun assertColorAndUnrelated(actual:Note) {
        assertEquals(NoteColor.Teal,actual.color)
        assertEquals(initial.copy(color=NoteColor.Teal).toEntity(),actual.toEntity().copy(title=initial.title,content=initial.content,modifiedDate=initial.modifiedDate))
        assertEquals(initial.tags,actual.tags);assertEquals(initial.reminders,actual.reminders)
    }
    private suspend fun textPatchThenOlderColorCommit(title:String?=null,content:String?=null) {
        val f=fixture()
        try {
            f.model.setColor(NoteColor.Teal)
            val metadata=f.metadata()
            assertEquals(11L,metadata.id);assertEquals(NoteColor.Teal,metadata.color);assertNull(metadata.whole)
            assertFalse(metadata.owner.isCompleted)
            if(title!=null)f.model.setNoteTitle(title) else f.model.setNoteContent(requireNotNull(content))
            val patch=f.patch();assertEquals(title,patch.title);assertEquals(content,patch.content)
            f.commit(patch)
            val expected=initial.copy(title=title ?: initial.title,content=content ?: initial.content,color=NoteColor.Teal)
            assertEquals(textHex(expected),textHex(f.persisted.get())) // N1 is genuinely committed first.
            assertEquals(initial,f.model.data.value.note);assertEquals(initial,f.published.value)
            f.commit(metadata)
            val actual=f.persisted.get();assertColorAndUnrelated(actual)
            assertEquals("latest title AND source must survive the older color snapshot",textHex(expected),textHex(actual))
            coVerify(exactly=1){f.repository.patchEditorText(11,title,content)}
            coVerify(exactly=1){f.repository.patchEditorColor(11,NoteColor.Teal)}
            coVerify(exactly=0){f.repository.updateNotes(*anyVararg(),sync=any())}
        }finally{f.clear()}
    }
    @Test(timeout=15000) fun colorSnapshotMustPreserveLatestTitlePatch():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try{textPatchThenOlderColorCommit(title="\uFEFF\uFEFFN1 title e\u0301 🌿\r\n\t\u0000  ")}
        finally{Dispatchers.resetMain()}
    }
    @Test(timeout=15000) fun colorSnapshotMustPreserveLatestBodyPatch():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try{textPatchThenOlderColorCommit(content="\uFEFF\uFEFFN1 source e\u0301 🌿\r\n\t\u0000trailing\u0000  ")}
        finally{Dispatchers.resetMain()}
    }
    @Test(timeout=15000) fun repeatedColorsCommitInSubmissionOrderWithStalePublication():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it}
            f.model.setColor(NoteColor.Teal);val first=f.metadata()
            f.model.setColor(NoteColor.Red)
            f.commit(first);val latest=f.metadata()
            assertEquals(NoteColor.Teal,first.color);assertEquals(NoteColor.Red,latest.color)
            f.commit(latest)
            assertEquals(initial.copy(color=NoteColor.Red),f.persisted.get().copy(modifiedDate=initial.modifiedDate))
            assertEquals(initial,f.model.data.value.note)
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
    @Test(timeout=15000) fun queuedColorKeepsSubmissionTargetAfterNoteSwitch():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it}
            f.model.setColor(NoteColor.Teal);val first=f.metadata()
            f.model.setColor(NoteColor.Red)
            f.model.initialize(22,"","",emptyList(),false,null)
            withTimeout(5000){f.model.data.first{it.note==other}}
            f.commit(first);val queued=f.metadata();assertEquals(11L,queued.id)
            f.commit(queued)
            assertEquals(initial.copy(color=NoteColor.Red),f.persisted.get().copy(modifiedDate=initial.modifiedDate))
            assertEquals(other,f.otherPersisted.get());assertEquals(other,f.model.data.value.note)
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
    @Test(timeout=15000) fun failedColorPredecessorDoesNotCancelLaterChoice() {
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            withContext(Dispatchers.Default){var opened:Fixture?=null
                try{
                    val f=fixture().also{opened=it}
                    f.model.setColor(NoteColor.Teal);val first=f.metadata()
                    f.model.setColor(NoteColor.Red)
                    first.permit.complete(IOException("synthetic_color_write_failed"))
                    assertEquals(Outcome.FAILED,withTimeout(5000){first.finished.await()});withTimeout(5000){first.owner.join()}
                    assertEquals(initial,f.persisted.get());assertTrue(f.model.localExitError.value)
                    val later=f.metadata();assertEquals(NoteColor.Red,later.color);f.commit(later)
                    assertEquals(initial.copy(color=NoteColor.Red),f.persisted.get().copy(modifiedDate=initial.modifiedDate))
                }finally{opened?.clear();Dispatchers.resetMain()}
            }
        }
    }
    @Test(timeout=15000) fun metadataOnlyColorRetainsRawSourceAndEveryUnrelatedField():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it}
            f.model.setColor(NoteColor.Teal);val metadata=f.metadata();f.commit(metadata)
            val actual=f.persisted.get();assertColorAndUnrelated(actual)
            assertEquals(textHex(initial),textHex(actual));assertEquals(initial,f.model.data.value.note)
            assertTrue(f.patches.tryReceive().isFailure)
            coVerify(exactly=0){f.repository.patchEditorText(any(),any(),any())}
            coVerify(exactly=1){f.repository.patchEditorColor(11,NoteColor.Teal)}
            coVerify(exactly=0){f.repository.updateNotes(*anyVararg(),sync=any())}
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
}
