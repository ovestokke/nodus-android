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

/** Actual Activity/Editor callbacks against current repository contracts, not a Room,
 * engine, lifecycle/alarm, privacy, native UI or confirmed-save acceptance test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk=[28])
class ResidualActivityPersistenceRegressionTest(private val action:Action) {
    enum class Field(val ownsDate:Boolean) { ARCHIVE(true), HIDDEN(true), MARKDOWN(true), SCREEN(false), COMPACT(false) }
    enum class Action(val field:Field,val value:Boolean) {
        ARCHIVE(Field.ARCHIVE,true), HIDE(Field.HIDDEN,true), DISABLE_MARKDOWN(Field.MARKDOWN,false), ENABLE_SCREEN(Field.SCREEN,true), FULL_PREVIEW(Field.COMPACT,false),
        UNARCHIVE(Field.ARCHIVE,false), SHOW(Field.HIDDEN,false), ENABLE_MARKDOWN(Field.MARKDOWN,true), DISABLE_SCREEN(Field.SCREEN,false), MAKE_FULL_PREVIEW(Field.COMPACT,false), MAKE_COMPACT_PREVIEW(Field.COMPACT,true);
        val ownsDate get()=field.ownsDate
    }
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="{0}")
        fun cases():List<Array<Any>> = Action.entries.map{arrayOf<Any>(it)}
    }
    private val initial=Note(id=11,title="\uFEFF\uFEFFN0 title e\u0301 🌲\u0000",content="\uFEFFN0 source\r\n\t\u0000tail  ",
        taskList=listOf(NoteTask(7,"inactive",true,"task-key")),attachments=listOf(Attachment(Attachment.Type.GENERIC,"content://unit/synthetic","retained","original.bin","ref-key")),
        tags=listOf(Tag("tag",31)),reminders=listOf(Reminder("reminder",11,1234)),isArchived=action==Action.UNARCHIVE,isHidden=action==Action.SHOW,isMarkdownEnabled=action!=Action.ENABLE_MARKDOWN,
        isPinned=true,isDeleted=false,isCompactPreview=action!=Action.MAKE_COMPACT_PREVIEW,screenAlwaysOn=action==Action.DISABLE_SCREEN,color=NoteColor.Teal,notebookId=41,creationDate=100,modifiedDate=200)
    private val title="\uFEFF\uFEFFN1 title e\u0301 🌿\u0000  "
    private val content="\uFEFF\uFEFFN1 source e\u0301 🌿\r\n\t\u0000trailing\u0000  "
    private class Write(val id:Long,val owner:Job,val title:String?=null,val content:String?=null,val color:NoteColor?=null,val whole:Note?=null,val field:Field?=null,val value:Boolean?=null) {
        val permit=CompletableDeferred<Unit>();val finished=CompletableDeferred<Unit>()
    }
    private class Fixture(val activity:ActivityViewModel,val editor:EditorViewModel,val store:ViewModelStore,val repository:NoteRepository,
        val published:MutableStateFlow<Note?>,val persisted:AtomicReference<Note>,val other:AtomicReference<Note>,val patches:Channel<Write>,val writes:Channel<Write>,val background:CoroutineScope) {
        suspend fun nextPatch()=withTimeout(5000){patches.receive()}
        suspend fun nextWhole()=withTimeout(5000){writes.receive()}
        suspend fun commit(w:Write,joinOwner:Boolean=true){assertTrue(w.permit.complete(Unit));withTimeout(5000){w.finished.await();if(joinOwner)w.owner.join()}}
        suspend fun clear(){val owners=listOf(activity.viewModelScope,editor.viewModelScope).map{it.coroutineContext[Job]!!};store.clear();background.cancel();withTimeout(5000){owners.forEach{it.join()}}}
    }
    private suspend fun fixture(nodus:Boolean=true):Fixture {
        val persisted=AtomicReference(initial);val published=MutableStateFlow<Note?>(initial)
        val other=AtomicReference(initial.copy(id=22,title="other",content="other source"))
        fun row(id:Long)=when(id){11L->persisted;22L->other;else->error("unexpected target $id")}
        val patches=Channel<Write>(Channel.UNLIMITED);val writes=Channel<Write>(Channel.UNLIMITED)
        val repo=mockk<NoteRepository>()
        every{repo.getById(11)} returns published
        coEvery{repo.patchEditorText(any(),any(),any())} coAnswers {
            val w=Write(firstArg(),currentCoroutineContext()[Job]!!,title=secondArg(),content=thirdArg());patches.send(w);w.permit.await()
            val current=persisted.get();assertEquals(current.id,w.id)
            persisted.set(current.copy(title=w.title ?: current.title,content=w.content ?: current.content,modifiedDate=Instant.now().epochSecond))
            w.finished.complete(Unit);Unit
        }
        coEvery{repo.patchEditorColor(any(),any())} coAnswers {
            val w=Write(firstArg(),currentCoroutineContext()[Job]!!,color=secondArg());patches.send(w);w.permit.await()
            val current=persisted.get();assertEquals(current.id,w.id)
            persisted.set(current.copy(color=requireNotNull(w.color),modifiedDate=Instant.now().epochSecond))
            w.finished.complete(Unit);Unit
        }
        coEvery{repo.updateNotes(*anyVararg(),sync=any(),expectedStorage=any())} coAnswers {
            val note=firstArg<Array<Note>>().single();assertTrue(secondArg<Boolean>());assertEquals(false,thirdArg<Boolean?>())
            val w=Write(note.id,currentCoroutineContext()[Job]!!,whole=note);writes.send(w);w.permit.await()
            persisted.set(note) // Current whole NoteEntity contract; no changed relations are modeled.
            w.finished.complete(Unit);Unit
        }
        suspend fun fieldWrite(field:Field,id:Long,value:Boolean) {
            val w=Write(id,currentCoroutineContext()[Job]!!,field=field,value=value);writes.send(w);w.permit.await()
            val current=row(id).get();val updated=withValue(current,field,value)
            row(id).set(if(field.ownsDate)updated.copy(modifiedDate=Instant.now().epochSecond)else updated)
            w.finished.complete(Unit)
        }
        coEvery{repo.patchActivityArchive(any(),any())} coAnswers{fieldWrite(Field.ARCHIVE,firstArg(),secondArg())}
        coEvery{repo.patchActivityHidden(any(),any())} coAnswers{fieldWrite(Field.HIDDEN,firstArg(),secondArg())}
        coEvery{repo.patchActivityMarkdown(any(),any())} coAnswers{fieldWrite(Field.MARKDOWN,firstArg(),secondArg())}
        coEvery{repo.patchActivityScreenAlwaysOn(any(),any())} coAnswers{fieldWrite(Field.SCREEN,firstArg(),secondArg())}
        coEvery{repo.patchActivityCompactPreview(any(),any())} coAnswers{fieldWrite(Field.COMPACT,firstArg(),secondArg())}
        val books=mockk<NotebookRepository>()
        every{books.getAll()} returns MutableStateFlow(emptyList())
        every{books.getById(41)} returns MutableStateFlow(Notebook("retained notebook",41))
        val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(if(nodus)CloudService.NODUS else CloudService.NEXTCLOUD)}
        val background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val activity=ActivityViewModel(repo,books,prefs,mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true))
        val editor=EditorViewModel(repo,books,prefs);val store=ViewModelStore()
        val factory=object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")override fun <T:ViewModel>create(modelClass:Class<T>):T=when(modelClass){ActivityViewModel::class.java->activity;EditorViewModel::class.java->editor;else->error("unexpected model")} as T
        }
        ViewModelProvider(store,factory)[ActivityViewModel::class.java];ViewModelProvider(store,factory)[EditorViewModel::class.java]
        val f=Fixture(activity,editor,store,repo,published,persisted,other,patches,writes,background)
        try{editor.initialize(11,"","",emptyList(),false,null);withTimeout(5000){editor.data.first{it.note==initial && it.nodusSelected==nodus}};return f}
        catch(error:Throwable){f.clear();throw error}
    }
    private fun invokeActual(model:ActivityViewModel,targets:Array<Note> = arrayOf(initial)):Job=when(action){
        Action.ARCHIVE->model.archiveNotes(*targets)
        Action.HIDE->model.hideNotes(*targets)
        Action.DISABLE_MARKDOWN->model.disableMarkdown(*targets)
        Action.ENABLE_SCREEN->model.enableScreenAlwaysOn(*targets)
        Action.FULL_PREVIEW->model.fullPreviewNotes(*targets)
        Action.UNARCHIVE->model.unarchiveNotes(*targets)
        Action.SHOW->model.showNotes(*targets)
        Action.ENABLE_MARKDOWN->model.enableMarkdown(*targets)
        Action.DISABLE_SCREEN->model.disableScreenAlwaysOn(*targets)
        Action.MAKE_FULL_PREVIEW->model.makeNotesFullPreview(*targets)
        Action.MAKE_COMPACT_PREVIEW->model.makeNotesCompactPreview(*targets)
    }
    private fun withValue(note:Note,field:Field,value:Boolean)=when(field){
        Field.ARCHIVE->note.copy(isArchived=value);Field.HIDDEN->note.copy(isHidden=value);Field.MARKDOWN->note.copy(isMarkdownEnabled=value);Field.SCREEN->note.copy(screenAlwaysOn=value);Field.COMPACT->note.copy(isCompactPreview=value)
    }
    private fun assertEffect(note:Note) {assertEquals(note,withValue(note,action.field,action.value))}
    private fun withoutOwnedFields(actual:Note,baseline:Note)=actual.copy(
        isArchived=if(action.field==Field.ARCHIVE)baseline.isArchived else actual.isArchived,
        isHidden=if(action.field==Field.HIDDEN)baseline.isHidden else actual.isHidden,
        isMarkdownEnabled=if(action.field==Field.MARKDOWN)baseline.isMarkdownEnabled else actual.isMarkdownEnabled,
        screenAlwaysOn=if(action.field==Field.SCREEN)baseline.screenAlwaysOn else actual.screenAlwaysOn,
        isCompactPreview=if(action.field==Field.COMPACT)baseline.isCompactPreview else actual.isCompactPreview,
        modifiedDate=if(action.ownsDate)baseline.modifiedDate else actual.modifiedDate)
    private fun textHex(note:Note)=listOf(note.title,note.content).map{v->v.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}}
    @Test(timeout=20000) fun oldActivityPayloadMustComposeWithNewerRawAndCurrentUnrelatedFields():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val activityJob=invokeActual(f.activity);val old=f.nextWhole()
            assertSame(activityJob,old.owner);assertFalse(activityJob.isCompleted);assertEquals(initial.id,old.id)
            assertNull(old.whole);assertEquals(action.field,old.field);assertEquals(action.value,old.value)
            f.editor.setNoteTitle(title);val titlePatch=f.nextPatch();f.editor.setNoteContent(content)
            assertEquals(title,titlePatch.title);assertNull(titlePatch.content);f.commit(titlePatch)
            val bodyPatch=f.nextPatch();assertNull(bodyPatch.title);assertEquals(content,bodyPatch.content);f.commit(bodyPatch)
            f.editor.setColor(NoteColor.Purple);val colorPatch=f.nextPatch();assertEquals(NoteColor.Purple,colorPatch.color);f.commit(colorPatch)
            assertEquals(textHex(initial.copy(title=title,content=content)),textHex(f.persisted.get()));assertEquals(NoteColor.Purple,f.persisted.get().color)
            // Controlled unrelated columns ONLY. No trash/restore, locality, lifecycle,
            // alarm or privacy API is invoked; 8888 distinguishes device date ownership.
            val before=f.persisted.updateAndGet{it.copy(isDeleted=true,deletionDate=9000,modifiedDate=8888)}
            assertEquals(initial,f.published.value);assertEquals(initial,f.editor.data.value.note)
            f.commit(old);withTimeout(5000){activityJob.join()}
            val actual=f.persisted.get();assertEffect(actual)
            coVerify(exactly=0){f.repository.updateNotes(*anyVararg(),sync=any(),expectedStorage=any())}
            coVerify(exactly=1){f.repository.patchEditorText(11,title,null)};coVerify(exactly=1){f.repository.patchEditorText(11,null,content)}
            coVerify(exactly=1){f.repository.patchEditorColor(11,NoteColor.Purple)}
            val failures=buildList {
                if(textHex(actual)!=textHex(before))add("latest raw title/source overwritten")
                if(withoutOwnedFields(actual,before)!=before)add("current unrelated fields overwritten")
                if(!action.ownsDate && actual.modifiedDate!=before.modifiedDate)add("device-only action regressed current modifiedDate")
            }
            assertTrue("$action must retain latest raw/current unrelated fields: $failures",failures.isEmpty())
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
    @Test(timeout=20000) fun everyAliasFreezesTargetIdsAndFixedValuesAcrossPerRowApplication():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val second=f.other.get();val input=arrayOf(initial,second)
            val job=invokeActual(f.activity,input);val first=f.nextWhole();assertEquals(11L,first.id)
            input[1]=second.copy(id=33)
            f.other.set(withValue(second,action.field,action.value).copy(modifiedDate=8888)) // Already desired: never toggle current value.
            f.commit(first,joinOwner=false)
            val next=f.nextWhole();assertEquals(22L,next.id);assertEquals(action.value,next.value);assertEquals(action.field,next.field)
            f.commit(next);withTimeout(5000){job.join()};assertEffect(f.persisted.get());assertEffect(f.other.get())
            if(!action.ownsDate)assertEquals(8888L,f.other.get().modifiedDate)
            coVerify(exactly=0){f.repository.updateNotes(*anyVararg(),sync=any(),expectedStorage=any())}
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
    @Test(timeout=20000) fun everyAliasRetainsLegacyWholeTransformWithFalseDispatchAssertion():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(false).also{opened=it};val job=invokeActual(f.activity);val write=f.nextWhole()
            assertSame(job,write.owner);assertNotNull(write.whole);assertNull(write.field);assertEffect(requireNotNull(write.whole))
            f.commit(write);withTimeout(5000){job.join()};val actual=f.persisted.get()
            assertEffect(actual);assertEquals(initial,withoutOwnedFields(actual,initial))
            if(action.ownsDate)assertNotEquals(initial.modifiedDate,actual.modifiedDate)else assertEquals(initial.modifiedDate,actual.modifiedDate)
            coVerify(exactly=1){f.repository.updateNotes(*anyVararg(),sync=true,expectedStorage=false)}
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
    @Test(timeout=20000) fun noNewerEditControlKeepsIntendedFixedValueAndDateOwnership():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val job=invokeActual(f.activity);val write=f.nextWhole()
            assertSame(job,write.owner);assertNull(write.whole);assertEquals(action.field,write.field);assertEquals(action.value,write.value);f.commit(write);withTimeout(5000){job.join()}
            val actual=f.persisted.get();assertEffect(actual);assertEquals(initial,withoutOwnedFields(actual,initial))
            assertEquals(textHex(initial),textHex(actual));if(action.ownsDate)assertNotEquals(initial.modifiedDate,actual.modifiedDate)else assertEquals(initial.modifiedDate,actual.modifiedDate)
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
}
