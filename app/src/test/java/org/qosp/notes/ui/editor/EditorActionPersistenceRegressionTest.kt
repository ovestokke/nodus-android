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
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/** One table, five ACTUAL VM actions. Only current repository contracts are doubled;
 * no replacement action transform, SQL, engine, outbox or native acceptance is invented.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk=[28])
class EditorActionPersistenceRegressionTest(private val action:Action) {
    enum class Action { DELETE_ATTACHMENT, INSERT_ATTACHMENTS, UPDATE_TASK_LIST, TO_LIST, TO_TEXT_NOTE }
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="{0}")
        fun cases():List<Array<Any>> = Action.entries.map{arrayOf<Any>(it)}
    }
    // Two different stable references deliberately share a path: deleting ref-a must
    // not remove ref-b. New references/items also have explicit stable input identities.
    private val refA=Attachment(Attachment.Type.GENERIC,"content://unit/shared","first alias","a.bin","ref-a")
    private val refB=Attachment(Attachment.Type.GENERIC,"content://unit/shared","retained alias","b.bin","ref-b")
    private val refC=Attachment(Attachment.Type.GENERIC,"content://unit/new","new reference","c.bin","ref-c")
    private val tasks=listOf(NoteTask(7,"first task",false,"task-a"),NoteTask(8,"retained task",true,"task-b"))
    private val updatedTasks=listOf(NoteTask(7,"first task edited",true,"task-a"),tasks[1],NoteTask(9,"new task",false,"task-c"))
    private val initial=Note(id=11,title="\uFEFF\uFEFFN0 title e\u0301 🌲\u0000",content="\uFEFF# N0 source\r\n\t\u0000tail\u0000  ",
        isList=action==Action.UPDATE_TASK_LIST || action==Action.TO_TEXT_NOTE,taskList=tasks,attachments=listOf(refA,refB),
        tags=listOf(Tag("retained tag",31)),reminders=listOf(Reminder("retained reminder",11,1234)),
        isArchived=true,isPinned=true,isHidden=true,isMarkdownEnabled=true,isLocalOnly=false,isCompactPreview=true,
        screenAlwaysOn=true,creationDate=100,modifiedDate=200,color=NoteColor.Teal,notebookId=41)
    private val title="\uFEFF\uFEFFN1 title e\u0301 🌿\u0000  "
    private val content="\uFEFF\uFEFF# N1 source e\u0301 🌿\r\n\t\u0000trailing\u0000  "
    private class Write(val id:Long,val owner:Job,val title:String?=null,val content:String?=null,val whole:Note?=null,val action:Action?=null) {
        val permit=CompletableDeferred<Unit>();val finished=CompletableDeferred<Unit>()
    }
    private class Fixture(val model:EditorViewModel,val store:ViewModelStore,val repository:NoteRepository,
        val published:MutableStateFlow<Note?>,val persisted:AtomicReference<Note>,val patches:Channel<Write>,val actions:Channel<Write>) {
        suspend fun nextPatch()=withTimeout(5000){patches.receive()}
        suspend fun nextAction()=withTimeout(5000){actions.receive()}
        suspend fun commit(write:Write) {
            assertTrue(write.permit.complete(Unit));withTimeout(5000){write.finished.await();write.owner.join()}
        }
        suspend fun clear(){val owner=model.viewModelScope.coroutineContext[Job]!!;store.clear();withTimeout(5000){owner.join()}}
    }
    private suspend fun fixture():Fixture {
        val published=MutableStateFlow<Note?>(initial);val persisted=AtomicReference(initial)
        val patches=Channel<Write>(Channel.UNLIMITED);val actions=Channel<Write>(Channel.UNLIMITED)
        val repository=mockk<NoteRepository>()
        every{repository.getById(11)} returns published
        coEvery{repository.patchEditorText(any(),any(),any())} coAnswers {
            val write=Write(firstArg(),currentCoroutineContext()[Job]!!,secondArg(),thirdArg())
            patches.send(write);write.permit.await()
            val current=persisted.get();assertEquals(current.id,write.id)
            persisted.set(current.copy(title=write.title ?: current.title,content=write.content ?: current.content,modifiedDate=Instant.now().epochSecond))
            write.finished.complete(Unit);Unit
        }
        coEvery{repository.updateNotes(*anyVararg(),sync=any())} coAnswers {
            val note=firstArg<Array<Note>>().single();assertTrue(secondArg<Boolean>())
            val write=Write(note.id,currentCoroutineContext()[Job]!!,whole=note)
            actions.send(write);write.permit.await()
            persisted.set(note) // Current whole-note contract: supplied payload, no fresh merge.
            write.finished.complete(Unit);Unit
        }
        coEvery{repository.removeEditorAttachment(any(),any())} coAnswers {
            val id=firstArg<Long>();val observed=secondArg<Attachment>();assertEquals(refA,observed)
            val write=Write(id,currentCoroutineContext()[Job]!!,action=Action.DELETE_ATTACHMENT)
            actions.send(write);write.permit.await()
            val current=persisted.get();assertEquals(current.id,id)
            val index=current.attachments.indexOfFirst{it.sameReferenceAs(observed)}
            persisted.set(current.copy(attachments=current.attachments.filterIndexed{position,_->position!=index},modifiedDate=Instant.now().epochSecond))
            write.finished.complete(Unit);Unit
        }
        coEvery{repository.appendEditorAttachments(any(),any())} coAnswers {
            val id=firstArg<Long>();val additions=secondArg<List<Attachment>>().toList();assertEquals(listOf(refC),additions)
            val write=Write(id,currentCoroutineContext()[Job]!!,action=Action.INSERT_ATTACHMENTS)
            actions.send(write);write.permit.await()
            val current=persisted.get();assertEquals(current.id,id)
            persisted.set(current.copy(attachments=current.attachments+additions,modifiedDate=Instant.now().epochSecond))
            write.finished.complete(Unit);Unit
        }
        coEvery{repository.replaceEditorTasks(any(),any())} coAnswers {
            val id=firstArg<Long>();val replacement=secondArg<List<NoteTask>>().toList();assertEquals(updatedTasks,replacement)
            val write=Write(id,currentCoroutineContext()[Job]!!,action=Action.UPDATE_TASK_LIST)
            actions.send(write);write.permit.await()
            val current=persisted.get();assertEquals(current.id,id)
            persisted.set(current.copy(taskList=replacement,modifiedDate=Instant.now().epochSecond))
            write.finished.complete(Unit);Unit
        }
        coEvery{repository.setEditorKind(any(),any())} coAnswers {
            val id=firstArg<Long>();val isList=secondArg<Boolean>()
            val write=Write(id,currentCoroutineContext()[Job]!!,action=if(isList)Action.TO_LIST else Action.TO_TEXT_NOTE)
            actions.send(write);write.permit.await()
            val current=persisted.get();assertEquals(current.id,id)
            persisted.set(current.copy(isList=isList,modifiedDate=Instant.now().epochSecond))
            write.finished.complete(Unit);Unit
        }
        val notebooks=mockk<NotebookRepository>()
        every{notebooks.getById(41)} returns MutableStateFlow(Notebook("retained notebook",41))
        val preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
        val model=EditorViewModel(repository,notebooks,preferences);val store=ViewModelStore()
        val factory=object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(modelClass:Class<T>):T=model as T
        }
        assertSame(model,ViewModelProvider(store,factory)[EditorViewModel::class.java])
        val f=Fixture(model,store,repository,published,persisted,patches,actions)
        try{model.initialize(11,"","",emptyList(),false,null);withTimeout(5000){model.data.first{it.note==initial && it.nodusSelected}};return f}
        catch(error:Throwable){f.clear();throw error}
    }
    private fun invokeActual(model:EditorViewModel) {
        when(action){
            Action.DELETE_ATTACHMENT->model.deleteAttachment(refA)
            Action.INSERT_ATTACHMENTS->model.insertAttachments(refC)
            Action.UPDATE_TASK_LIST->model.updateTaskList(updatedTasks)
            Action.TO_LIST->model.toList()
            Action.TO_TEXT_NOTE->model.toTextNote()
        }
    }
    private fun assertIntendedActionAndUnrelated(note:Note) {
        // Static expected effects, not an implementation substituted for the actual VM.
        assertEquals(when(action){Action.DELETE_ATTACHMENT->listOf(refB);Action.INSERT_ATTACHMENTS->listOf(refA,refB,refC);else->initial.attachments},note.attachments)
        assertEquals(if(action==Action.UPDATE_TASK_LIST)updatedTasks else tasks,note.taskList)
        assertEquals(when(action){Action.TO_LIST->true;Action.TO_TEXT_NOTE->false;else->initial.isList},note.isList)
        assertEquals(initial,note.copy(title=initial.title,content=initial.content,attachments=initial.attachments,taskList=initial.taskList,isList=initial.isList,modifiedDate=initial.modifiedDate))
    }
    private fun textHex(note:Note)=listOf(note.title,note.content).map{value->value.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}}
    @Test(timeout=20000) fun olderActionMustRetainBothNewerRawFieldsAndItsIntendedEffect():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it}
            invokeActual(f.model);val oldAction=f.nextAction()
            assertNull(oldAction.whole);assertEquals(action,oldAction.action)
            assertFalse(oldAction.owner.isCompleted)
            assertEquals(initial,f.model.data.value.note) // Kind actions carry no stale representation payload.
            f.model.setNoteTitle(title);val titlePatch=f.nextPatch()
            f.model.setNoteContent(content)
            assertEquals(title,titlePatch.title);assertNull(titlePatch.content);f.commit(titlePatch)
            val bodyPatch=f.nextPatch();assertNull(bodyPatch.title);assertEquals(content,bodyPatch.content);f.commit(bodyPatch)
            val expected=initial.copy(title=title,content=content)
            assertEquals(textHex(expected),textHex(f.persisted.get())) // Both genuine N1 commits + owner joins precede action persistence.
            assertEquals(initial,f.model.data.value.note);assertEquals(initial,f.published.value)
            f.commit(oldAction)
            val actual=f.persisted.get();assertIntendedActionAndUnrelated(actual)
            coVerify(exactly=0){f.repository.updateNotes(*anyVararg(),sync=any())}
            coVerify(exactly=if(action==Action.DELETE_ATTACHMENT)1 else 0){f.repository.removeEditorAttachment(11,refA)}
            coVerify(exactly=if(action==Action.INSERT_ATTACHMENTS)1 else 0){f.repository.appendEditorAttachments(11,listOf(refC))}
            coVerify(exactly=if(action==Action.UPDATE_TASK_LIST)1 else 0){f.repository.replaceEditorTasks(11,updatedTasks)}
            coVerify(exactly=if(action==Action.TO_LIST)1 else 0){f.repository.setEditorKind(11,true)}
            coVerify(exactly=if(action==Action.TO_TEXT_NOTE)1 else 0){f.repository.setEditorKind(11,false)}
            coVerify(exactly=1){f.repository.patchEditorText(11,title,null)}
            coVerify(exactly=1){f.repository.patchEditorText(11,null,content)}
            coVerify(exactly=0){f.repository.patchEditorColor(any(),any())}
            assertEquals("$action must retain BOTH newer title/source, including inactive raw text",textHex(expected),textHex(actual))
        }finally{opened?.clear();Dispatchers.resetMain()}
    }
}
