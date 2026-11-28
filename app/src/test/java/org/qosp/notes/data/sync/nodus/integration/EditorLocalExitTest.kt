package org.qosp.notes.data.sync.nodus.integration

import androidx.lifecycle.*
import androidx.room.Room
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.ui.editor.EditorViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/** Real VM/Room and the production shared Back callback seam, not a rendered NavController/device. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class EditorLocalExitTest {
    private class Write(val title:String?,val content:String?,val owner:Job,val kind:String="text") {
        val finished=CompletableDeferred<Throwable?>()
    }
    private class Fixture(val directory:File,val db:AppDatabase,val model:EditorViewModel,val store:ViewModelStore,
        val background:CoroutineScope,val initial:Note,val permit:CompletableDeferred<Unit>,val writes:Channel<Write>,val frozen:List<NodusOutbox>,
        val colorPermit:CompletableDeferred<Unit>,val actionPermit:CompletableDeferred<Unit>,val insertPermit:CompletableDeferred<Unit>,val legacyPermit:CompletableDeferred<Unit>,
        val preferences:PreferenceRepository,val selected:AtomicBoolean,val real:NoteRepositoryImpl) {
        val owner get()=model.viewModelScope.coroutineContext[Job]!!
        suspend fun next()=withTimeout(5000){writes.receive()}
        suspend fun row()=requireNotNull(db.noteDao.getById(initial.id).first())
        suspend fun unchangedFrozen(){
            val actual=db.nodusDao.operations("c");assertEquals(frozen.map{it.copy(body=null)},actual.map{it.copy(body=null)})
            frozen.zip(actual).forEach{(a,b)->assertArrayEquals(a.body,b.body)}
        }
        suspend fun close(){listOf(permit,colorPermit,actionPermit,insertPermit,legacyPermit).forEach{it.complete(Unit)};store.clear();owner.join();background.cancel();background.coroutineContext[Job]!!.join();db.close();println("EDITOR_LOCAL_EXIT_PRIVATE_ROOM path=${directory.path}")}
    }
    private suspend fun fixture(holdFirst:Boolean=true,holdColor:Boolean=false,holdAction:Boolean=false,holdInsert:Boolean=false,holdLegacy:Boolean=false,provider:CloudService=CloudService.NODUS,corruptBirthAttachment:Boolean=false):Fixture {
        val dir=Files.createTempDirectory("nodus-editor-local-exit").toFile();Files.setPosixFilePermissions(dir.toPath(),PosixFilePermissions.fromString("rwx------"))
        val db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build()
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        val selected=AtomicBoolean(true)
        val bridge=NodusAppBridge(db,{selected.get()}){config};db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"));bridge.activate("c")
        val background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val real=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(background),mockk(relaxed=true),bridge)
        val id=real.insertNote(Note(title="original",content="\uFEFForiginal source\r\n",creationDate=100,modifiedDate=200,color=NoteColor.Teal,isArchived=true,isPinned=true,
            taskList=listOf(NoteTask(7,"inactive current task",true))))
        val bytes=NodusByteStore(File(dir,"bytes"),publish={a,b->Files.createLink(b.toPath(),a.toPath());Unit},syncDirectory={})
        val http=FakeNodusTransport();val binary=object:NodusBinaryTransport {
            override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult=error("no network")
            override suspend fun download(configuration:NodusConfiguration,blobId:String):NodusDownload=error("no network")
        }
        NodusCaptureCompiler(db,bridge,NodusAttachments(db,"c",{config},bytes,http,binary)).compile(100)
        val original=db.nodusDao.operations("c").first{it.method=="PUT"};db.nodusDao.markAttempt("c",original.operationId)
        db.nodusDao.recordOutcome(NodusEvidence("c","editor-exit-unknown",original.operationId,"epoch",NodusEvidenceKind.UNKNOWN,null,null,null,"manual:fixture_unknown"))
        val permit=CompletableDeferred<Unit>();if(!holdFirst)permit.complete(Unit)
        fun gate(hold:Boolean)=CompletableDeferred<Unit>().also{if(!hold)it.complete(Unit)}
        val colorPermit=gate(holdColor);val actionPermit=gate(holdAction);val insertPermit=gate(holdInsert);val legacyPermit=gate(holdLegacy)
        val writes=Channel<Write>(Channel.UNLIMITED);val count=AtomicInteger();val actions=AtomicInteger()
        val repo=object:NoteRepository by real {
            private suspend fun action(kind:String,block:suspend()->Unit){
                val w=Write(null,null,currentCoroutineContext()[Job]!!,kind);writes.send(w)
                try{if(actions.incrementAndGet()==1)actionPermit.await();block();w.finished.complete(null)}
                catch(t:Throwable){w.finished.complete(t);throw t}
            }
            override suspend fun patchEditorColor(noteId:Long,color:NoteColor){
                val w=Write(null,null,currentCoroutineContext()[Job]!!,"color");writes.send(w)
                try{colorPermit.await();real.patchEditorColor(noteId,color);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}
            }
            override suspend fun replaceEditorTasks(noteId:Long,tasks:List<NoteTask>)=action("tasks"){real.replaceEditorTasks(noteId,tasks)}
            override suspend fun appendEditorAttachments(noteId:Long,attachments:List<org.qosp.notes.data.model.Attachment>)=action("append"){real.appendEditorAttachments(noteId,attachments)}
            override suspend fun setEditorKind(noteId:Long,isList:Boolean)=action("kind"){real.setEditorKind(noteId,isList)}
            override suspend fun insertNote(note:Note,sync:Boolean):Long {
                val w=Write(note.title,note.content,currentCoroutineContext()[Job]!!,"insert");writes.send(w)
                try{
                    insertPermit.await();val inserted=real.insertNote(note,sync)
                    if(corruptBirthAttachment){
                        // Explicit synthetic post-insert mutation before the returned target is read back.
                        val retained=requireNotNull(db.noteDao.getById(inserted).first())
                        db.noteDao.updateNodusPreservingText(retained.copy(attachments=retained.attachments.map{it.copy(description="changed before readback")}).toEntity())
                    }
                    w.finished.complete(null);return inserted
                }catch(t:Throwable){w.finished.complete(t);throw t}
            }
            override suspend fun updateNotes(vararg notes:Note,sync:Boolean,expectedStorage:Boolean?){
                val w=Write(notes.single().title,notes.single().content,currentCoroutineContext()[Job]!!,"legacy");writes.send(w)
                try{legacyPermit.await();real.updateNotes(*notes,sync=sync,expectedStorage=expectedStorage);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}
            }
            override suspend fun patchEditorText(noteId:Long,title:String?,content:String?){
                val w=Write(title,content,currentCoroutineContext()[Job]!!);writes.send(w)
                try{if(count.incrementAndGet()==1)permit.await();real.patchEditorText(noteId,title,content);w.finished.complete(null)}
                catch(t:Throwable){w.finished.complete(t);throw t}
            }
        }
        val books=NotebookRepository(db.notebookDao,real,bridge)
        val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(provider)}
        selected.set(provider==CloudService.NODUS)
        val model=EditorViewModel(repo,books,prefs);val store=ViewModelStore()
        val factory=object:ViewModelProvider.Factory{@Suppress("UNCHECKED_CAST")override fun<T:ViewModel>create(modelClass:Class<T>):T=model as T}
        assertSame(model,ViewModelProvider(store,factory)[EditorViewModel::class.java])
        model.initialize(id,"","",emptyList(),false,null)
        withTimeout(5000){model.data.first{it.nodusSelected==(provider==CloudService.NODUS) && it.note?.id==id}}
        return Fixture(dir,db,model,store,background,requireNotNull(real.getById(id).first()),permit,writes,db.nodusDao.operations("c"),colorPermit,actionPermit,insertPermit,legacyPermit,prefs,selected,real)
    }
    @Test fun pendingTitleAndBodyMustCommitBeforeBackNavigationClearsActualViewModel():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val title="\uFEFFlatest title  ";val body="\uFEFF\uFEFFlatest e\u0301\r\n\u0000tail  "
            f.model.setNoteTitle(title);val first=f.next();assertEquals(title,first.title)
            f.model.setNoteContent(body)
            val exited=CompletableDeferred<Unit>();val scope=f.owner
            f.model.onBackRequested{f.store.clear();exited.complete(Unit)}
            val early=exited.isCompleted
            f.permit.complete(Unit);withTimeout(5000){exited.await();scope.join()}
            val row=f.row();f.unchangedFrozen()
            assertEquals(f.initial.toEntity(),row.toEntity().copy(title=f.initial.title,content=f.initial.content,modifiedDate=f.initial.modifiedDate))
            println("EDITOR_BACK_PENDING navigated_before_release=$early first_write_failure=${first.finished.await()?.javaClass?.simpleName} retained_title=${row.title} retained_body_utf8=${hex(row.content)} current_input_not_server_receipt=true")
            assertFalse("Normal Back must not navigate/clear the VM while its latest local input is still pending",early)
            assertEquals(title,row.title);assertEquals(body,row.content)
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun localCaptureFailureMustKeepEditorOpenAndPreserveRawInputAndFrozenRequests() {
        var escaped:android.database.sqlite.SQLiteException?=null;var navigated=false;var reachedRollback=false
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            val f=fixture(holdFirst=false)
            try{
                val raw="\uFEFFfailed current input\r\n\u0000e\u0301  "
                dbTrigger(f.db,"CREATE TRIGGER reject_editor_exit_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic exit capture failure'); END")
                f.model.setNoteContent(raw);val write=f.next();assertEquals(raw,write.content)
                val failure=withTimeout(5000){write.finished.await()};withTimeout(5000){write.owner.join()}
                assertTrue(failure is android.database.sqlite.SQLiteException)
                assertEquals(f.initial,f.row());f.unchangedFrozen();reachedRollback=true
                f.model.onBackRequested{navigated=true;f.store.clear();true}
                assertTrue(f.model.localExitError.value)
                println("EDITOR_BACK_LOCAL_FAILURE navigated=$navigated exact_submitted_input_utf8=${hex(raw)} room_rolled_back=true unknown_unchanged=true")
            }finally{dbTrigger(f.db,"DROP TRIGGER IF EXISTS reject_editor_exit_capture");f.close()}
        }}}catch(error:android.database.sqlite.SQLiteException){escaped=error}
        println("EDITOR_LOCAL_FAILURE_POLICY original_uncaught=${escaped?.javaClass?.simpleName}")
        assertTrue(reachedRollback)
        assertFalse("A failed local write/capture must keep the editor open with its raw input",navigated)
    }
    @Test fun laterInputAndDoubleBackNavigateOnlyOnceAfterLatestLocalCommit():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val firstBody="older queued body";val latest="\uFEFFlatest after Back\r\n\u0000tail  "
            f.model.setNoteTitle("latest title");val held=f.next();f.model.setNoteContent(firstBody)
            val exited=CompletableDeferred<Unit>();var navigations=0
            val navigate={navigations++;f.store.clear();exited.complete(Unit);true}
            f.model.onBackRequested(navigateUp=navigate);f.model.onBackRequested(navigateUp=navigate)
            f.model.setNoteContent(latest)
            assertEquals(0,navigations);f.permit.complete(Unit)
            withTimeout(5000){exited.await();held.owner.join()}
            assertEquals(1,navigations);assertEquals(latest,f.row().content);assertEquals("latest title",f.row().title);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun sameExitWaitsIndependentTextColorAndChecklistAttachmentKindLane():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdColor=true,holdAction=true).also{opened=it}
            val source="\uFEFFcurrent source while actions wait\r\n\u0000  "
            val tasks=listOf(NoteTask(9,"\uFEFFcurrent task e\u0301  ",false))
            val ref=org.qosp.notes.data.model.Attachment(org.qosp.notes.data.model.Attachment.Type.GENERIC,"content://synthetic/new-editor-ref","current description","new.bin")
            f.model.setNoteContent(source);val text=f.next();f.model.setColor(NoteColor.Purple);val color=f.next()
            f.model.updateTaskList(tasks);val action=f.next();assertEquals("tasks",action.kind)
            f.model.insertAttachments(ref);f.model.toList()
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{f.store.clear();exited.complete(Unit);true}
            f.permit.complete(Unit);f.colorPermit.complete(Unit)
            withTimeout(5000){text.owner.join();color.owner.join()};assertFalse(exited.isCompleted)
            f.actionPermit.complete(Unit);withTimeout(5000){exited.await()}
            val row=f.row();assertEquals(source,row.content);assertEquals(NoteColor.Purple,row.color);assertTrue(row.isList)
            assertEquals(tasks,row.taskList.map{it.copy(localKey=null)})
            assertEquals(ref.copy(localKey=row.attachments.single().localKey),row.attachments.single());assertNotNull(row.attachments.single().localKey)
            assertTrue(row.isArchived);assertTrue(row.isPinned);assertEquals(f.initial.creationDate,row.creationDate);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun laterProviderFlipCannotBypassRegisteredNodusWorkOrChangeItsFrozenScope():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val raw="\uFEFFkept across provider flip\r\n\u0000  "
            f.model.setNoteContent(raw);val held=f.next();var navigations=0;val failed=CompletableDeferred<Unit>()
            f.model.onBackRequested(onLocalFailure={failed.complete(Unit)}){navigations++;true}
            f.preferences.set(CloudService.NEXTCLOUD);f.selected.set(false);f.permit.complete(Unit)
            withTimeout(5000){held.owner.join();failed.await()};assertEquals(0,navigations)
            assertEquals("nodus_storage_selection_changed",held.finished.await()?.message);assertEquals(f.initial,f.row());f.unchangedFrozen()
            val again=CompletableDeferred<Unit>();f.model.onBackRequested(onLocalFailure={again.complete(Unit)}){navigations++;true};withTimeout(5000){again.await()}
            assertEquals(0,navigations);assertTrue(f.model.localExitError.value)
            f.preferences.set(CloudService.NODUS);f.selected.set(true);withTimeout(5000){f.model.data.first{it.nodusSelected}}
            f.model.flushVisibleInput(f.initial.id,f.initial.title,raw,null)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{navigations++;f.store.clear();exited.complete(Unit);true}
            withTimeout(5000){exited.await()};assertEquals(1,navigations);assertEquals(raw,f.row().content);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun failedBodyIsNotMaskedBySuccessfulTitleAndCanRetryOnlyItsOwnedRawValue():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it};val raw="\uFEFFbody retained after rollback\r\n\u0000  "
            dbTrigger(f.db,"CREATE TRIGGER reject_retry_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
            f.model.setNoteContent(raw);val failedWrite=f.next();withTimeout(5000){failedWrite.owner.join()}
            assertTrue(failedWrite.finished.await() is android.database.sqlite.SQLiteException)
            dbTrigger(f.db,"DROP TRIGGER reject_retry_capture")
            f.model.setNoteTitle("committed newer title");val title=f.next();withTimeout(5000){title.owner.join()}
            var navigated=false;val failure=CompletableDeferred<Unit>()
            f.model.onBackRequested(onLocalFailure={failure.complete(Unit)}){navigated=true;true};withTimeout(5000){failure.await()}
            assertFalse(navigated);assertEquals(f.initial.content,f.row().content)
            f.model.flushVisibleInput(f.initial.id,"committed newer title",raw,null)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{navigated=true;f.store.clear();exited.complete(Unit);true}
            withTimeout(5000){exited.await()};assertTrue(navigated);assertEquals(raw,f.row().content);assertEquals("committed newer title",f.row().title);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun failedNonIdempotentAppendStaysOpenWithoutReplayingOnRepeatedBack():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it}
            val ref=org.qosp.notes.data.model.Attachment(org.qosp.notes.data.model.Attachment.Type.GENERIC,"content://synthetic/failed-ref","kept input","failed.bin")
            dbTrigger(f.db,"CREATE TRIGGER reject_append_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
            f.model.insertAttachments(ref);val write=f.next();withTimeout(5000){write.owner.join()};assertTrue(write.finished.await() is android.database.sqlite.SQLiteException)
            dbTrigger(f.db,"DROP TRIGGER reject_append_capture")
            repeat(2){
                val failure=CompletableDeferred<Unit>();var navigated=false
                f.model.onBackRequested(onLocalFailure={failure.complete(Unit)}){navigated=true;true};withTimeout(5000){failure.await()}
                assertFalse(navigated);assertEquals(f.initial,f.row());assertTrue(f.writes.tryReceive().isFailure);f.unchangedFrozen()
            }
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun newEmptyDraftBackDoesNotInsertDeleteOrCapture():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it};val captures=f.db.nodusDao.captures("c")
            f.model.initialize(0,"","",emptyList(),false,null)
            withTimeout(5000){f.model.data.first{it.note?.id==0L}}
            f.model.setNoteTitle(" \t");f.model.setNoteContent("\r\n  ");f.model.setColor(NoteColor.Teal)
            assertEquals("\r\n  ",f.model.localContentInput(0));assertFalse(f.model.hasNodusExitWork)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{exited.complete(Unit);true};withTimeout(5000){exited.await()}
            assertTrue(f.writes.tryReceive().isFailure);assertEquals(listOf(f.initial),f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first())
            assertEquals(captures,f.db.nodusDao.captures("c"));f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun newEmptyChecklistPlaceholderBackDoesNotPersist():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it};val captures=f.db.nodusDao.captures("c")
            f.model.initialize(0,"","",emptyList(),true,null)
            withTimeout(5000){f.model.data.first{it.note?.id==0L}}
            f.model.updateTaskList(listOf(NoteTask(0," \t",true)))
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{exited.complete(Unit);true};withTimeout(5000){exited.await()}
            assertTrue(f.writes.tryReceive().isFailure);assertEquals(listOf(f.initial),f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first())
            assertEquals(captures,f.db.nodusDao.captures("c"));f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun newDraftFirstSaveFreezesBirthAndDrainsLaterExactInputBeforeBack():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false,holdInsert=true).also{opened=it}
            f.model.initialize(0,"","",emptyList(),false,null)
            withTimeout(5000){f.model.data.first{it.note?.id==0L}}
            val first="\uFEFFtitle only  ";val title="\uFEFFlatest title  ";val raw="\uFEFFbody\r\n\u0000  "
            f.model.setNoteTitle(first);val birth=f.next();assertEquals("insert",birth.kind);assertEquals(first,birth.title);assertEquals("",birth.content)
            f.model.setNoteContent(raw);f.model.setNoteTitle(title)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{exited.complete(Unit);true};assertFalse(exited.isCompleted)
            f.insertPermit.complete(Unit);withTimeout(5000){exited.await()}
            val saved=f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first().single{it.id!=f.initial.id}
            assertEquals(title,saved.title);assertEquals(raw,saved.content)
            assertEquals("text",f.next().kind);assertEquals("text",f.next().kind);assertTrue(f.writes.tryReceive().isFailure);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun newDraftAttachmentAloneCountsAsContent():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false,holdInsert=true).also{opened=it}
            f.model.initialize(0,"","",emptyList(),false,null)
            withTimeout(5000){f.model.data.first{it.note?.id==0L}}
            val ref=org.qosp.notes.data.model.Attachment(org.qosp.notes.data.model.Attachment.Type.GENERIC,"content://synthetic/draft-file","only attachment","draft.bin")
            f.model.insertAttachments(ref);val birth=f.next();assertEquals("insert",birth.kind)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{exited.complete(Unit);true};assertFalse(exited.isCompleted)
            f.insertPermit.complete(Unit);withTimeout(5000){exited.await()}
            val saved=f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first().single{it.id!=f.initial.id}
            assertEquals("",saved.title);assertEquals("",saved.content)
            assertEquals(ref,saved.attachments.single().copy(localKey=null));assertTrue(f.writes.tryReceive().isFailure);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun newChecklistRealTaskTriggersOneExactFirstSave():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false,holdInsert=true).also{opened=it}
            f.model.initialize(0,"","",emptyList(),true,null)
            withTimeout(5000){f.model.data.first{it.note?.id==0L}}
            f.model.updateTaskList(listOf(NoteTask(0,"",false)));assertTrue(f.writes.tryReceive().isFailure)
            val task=NoteTask(0,"\uFEFFreal task\r\n\u0000  ",true);f.model.updateTaskList(listOf(task));assertEquals("insert",f.next().kind)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{exited.complete(Unit);true};f.insertPermit.complete(Unit)
            withTimeout(5000){exited.await()}
            val saved=f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first().single{it.id!=f.initial.id}
            assertTrue(saved.isList);assertEquals(task,saved.taskList.single().copy(localKey=null));assertTrue(f.writes.tryReceive().isFailure);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun newDraftCreationFailureRetainsInputAndDoesNotMintAnotherIdentity():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it}
            f.model.initialize(0,"","",emptyList(),false,null)
            withTimeout(5000){f.model.data.first{it.note?.id==0L}}
            dbTrigger(f.db,"CREATE TRIGGER reject_draft_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
            val raw="\uFEFFfailed draft\r\n  ";f.model.setNoteContent(raw);val birth=f.next()
            withTimeout(5000){birth.owner.join()};assertTrue(birth.finished.await() is android.database.sqlite.SQLiteException)
            dbTrigger(f.db,"DROP TRIGGER reject_draft_capture")
            val newer=raw+"newer";f.model.setNoteContent(newer)
            val failed=CompletableDeferred<Unit>();var navigated=false
            f.model.onBackRequested(onLocalFailure={failed.complete(Unit)}){navigated=true;true};withTimeout(5000){failed.await()}
            assertFalse(navigated);assertEquals(newer,f.model.localContentInput(0));assertTrue(f.writes.tryReceive().isFailure)
            assertEquals(listOf(f.initial),f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first());f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun ordinaryBackWaitsPendingNewNoteCreationWithoutMintingAnotherIdentity():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdInsert=true).also{opened=it};val title="\uFEFFnew local title  ";val body="\uFEFFnew source\r\n\u0000  "
            f.model.initialize(0,title,body,emptyList(),false,null);val insert=f.next();assertEquals("insert",insert.kind)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{f.store.clear();exited.complete(Unit);true};assertFalse(exited.isCompleted)
            f.insertPermit.complete(Unit);withTimeout(5000){exited.await();insert.owner.join()}
            val new=f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first().filter{it.id!=f.initial.id}.single()
            assertEquals(title,new.title);assertEquals(body,new.content);assertTrue(f.writes.tryReceive().isFailure);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun dryBackDoesNotOverwriteUntouchedStaleWidgetsOrAdvanceModifiedDate():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it}
            f.real.patchEditorText(f.initial.id,"newer retained title","\uFEFFnewer retained source\r\n")
            val current=f.row();val captures=f.db.nodusDao.captures("c")
            f.model.flushVisibleInput(f.initial.id,f.initial.title,f.initial.content,f.initial.taskList)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{f.store.clear();exited.complete(Unit);true};withTimeout(5000){exited.await()}
            assertEquals(current,f.row());assertEquals(captures,f.db.nodusDao.captures("c"));assertTrue(f.writes.tryReceive().isFailure);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun legacyBackWaitsForLocalCommitWithoutUsingANodusWriter():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdLegacy=true,provider=CloudService.NEXTCLOUD).also{opened=it}
            f.model.setNoteContent("legacy pending input");val write=f.next();assertEquals("legacy",write.kind)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{exited.complete(Unit);f.store.clear();true}
            assertFalse(exited.isCompleted);assertFalse(f.model.hasNodusExitWork)
            f.legacyPermit.complete(Unit);withTimeout(5000){exited.await()}
            assertEquals("legacy pending input",f.row().content);assertNull(write.finished.await());f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun disabledTitleAndChecklistKeepSubmissionOrderAndFrozenValuesThroughImmediateBack():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdLegacy=true,provider=CloudService.DISABLED).also{opened=it}
            f.model.setNoteTitle("Checklist verifie");assertEquals("legacy",f.next().kind)
            f.model.setNoteTitle("Checklist verified");f.model.setNoteContent("local body")
            val tasks=mutableListOf(NoteTask(7,"Pack lunch",true),NoteTask(8,"Check map",false))
            f.model.updateTaskList(tasks);tasks[0]=tasks[0].copy(content="mutated after submission")
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{exited.complete(Unit);f.store.clear();true}
            assertFalse(exited.isCompleted);f.legacyPermit.complete(Unit);withTimeout(5000){exited.await()}
            val row=f.row();assertEquals("Checklist verified",row.title);assertEquals("local body",row.content)
            assertEquals(listOf("Pack lunch" to true,"Check map" to false),row.taskList.map{it.content to it.isDone})
            assertFalse(f.model.hasNodusExitWork);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun disabledLocalFailureKeepsInputAndBackCanRetryItsOwnedTitle():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdLegacy=true,provider=CloudService.DISABLED).also{opened=it}
            f.db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_legacy_editor BEFORE UPDATE ON notes BEGIN SELECT RAISE(ABORT,'synthetic_legacy_editor'); END")
            val title="Retained failed title";f.model.setNoteTitle(title);f.next()
            val failed=CompletableDeferred<Unit>();var navigated=false
            val back=f.model.onBackRequested(onLocalFailure={failed.complete(Unit)}){navigated=true;true}
            f.legacyPermit.complete(Unit);withTimeout(5000){failed.await();back!!.join()}
            assertFalse(navigated);assertEquals(title,f.model.localTitleInput(f.initial.id));assertEquals(f.initial,f.row())
            f.db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_legacy_editor")
            f.model.flushVisibleInput(f.initial.id,title,null,null)
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested{exited.complete(Unit);f.store.clear();true}
            withTimeout(5000){exited.await()};assertEquals(title,f.row().title);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun composingVisibleTextIsFinishedWithoutChangingExactSource():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it};val widget=android.widget.EditText(RuntimeEnvironment.getApplication())
            widget.setRawInputType(android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE)
            val raw="\uFEFFvisible composing e\u0301\r\n\u0000tail  ";widget.setText(raw)
            val connection=requireNotNull(widget.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
            assertTrue(connection.setComposingRegion(1,raw.length-2))
            assertEquals(1,android.view.inputmethod.BaseInputConnection.getComposingSpanStart(widget.text))
            f.model.setNoteContent(widget.text.toString());val write=f.next();withTimeout(5000){write.owner.join()}
            org.qosp.notes.ui.editor.finishLocalEditorInput(widget)
            assertEquals(-1,android.view.inputmethod.BaseInputConnection.getComposingSpanStart(widget.text))
            assertEquals(raw,widget.text.toString())
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested(prepareLocalInput={f.model.flushVisibleInput(f.initial.id,f.initial.title,widget.text.toString(),null);true}){f.store.clear();exited.complete(Unit);true}
            withTimeout(5000){exited.await()};assertEquals(raw,f.row().content);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun cancellationOfARegisteredWriteIsNotLocalSuccess():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val raw="\uFEFFcancelled input still here\r\n"
            f.model.setNoteContent(raw);val write=f.next();write.owner.cancel();withTimeout(5000){write.owner.join()}
            val failed=CompletableDeferred<Unit>();var navigated=false
            f.model.onBackRequested(onLocalFailure={failed.complete(Unit)}){navigated=true;true};withTimeout(5000){failed.await()}
            assertFalse(navigated);assertEquals(f.initial,f.row());assertTrue(f.model.localExitError.value);assertTrue(write.finished.await() is CancellationException);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun sourcePreparationStartedDuringPendingBackIsJoinedBeforeNavigation():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};f.model.setNoteTitle("latest source owner title");val text=f.next()
            val gate=CompletableDeferred<Unit>();var source:Deferred<String>?=null;var navigated=false;var navigatedWithPendingSource=false;val exited=CompletableDeferred<Unit>()
            f.model.onBackRequested(prepareLocalInput={source?.await();true}){navigated=true;navigatedWithPendingSource=source?.isCompleted==false;f.store.clear();exited.complete(Unit);true}
            val raw="\uFEFFsource-only local completion\r\n\u0000tail  "
            source=f.model.submitLocalSource(f.initial.id,f.initial.content){gate.await();f.real.patchEditorText(f.initial.id,content=raw);raw}
            f.permit.complete(Unit);withTimeout(5000){text.owner.join()};assertFalse(navigated)
            gate.complete(Unit);withTimeout(5000){exited.await()}
            assertTrue(navigated);assertFalse(navigatedWithPendingSource);assertEquals(raw,f.row().content);assertEquals("latest source owner title",f.row().title);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun failedInitializationDoesNotAutomaticallyRetryANewNoteIdentity():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdInsert=false).also{opened=it};val title="\uFEFFuncommitted new title";val raw="\uFEFFuncommitted creation input\r\n\u0000  "
            dbTrigger(f.db,"CREATE TRIGGER reject_creation_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
            f.model.initialize(0,title,raw,emptyList(),false,null);val creation=f.next();assertEquals(title,creation.title);assertEquals(raw,creation.content)
            withTimeout(5000){creation.owner.join()};assertTrue(creation.finished.await() is android.database.sqlite.SQLiteException)
            dbTrigger(f.db,"DROP TRIGGER reject_creation_capture")
            repeat(2){
                val failed=CompletableDeferred<Unit>();var navigated=false
                f.model.onBackRequested(onLocalFailure={failed.complete(Unit)}){navigated=true;true};withTimeout(5000){failed.await()}
                assertFalse(navigated);assertTrue(f.writes.tryReceive().isFailure)
            }
            assertEquals(listOf(f.initial),f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first());f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun kindConversionUsesLatestRegisteredRawBodyAndChecklistDraft():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture().also{opened=it};val raw="\uFEFFpending body through kind conversion\r\n\u0000  "
            val tasks=listOf(NoteTask(9,"current draft task",false))
            f.model.setNoteContent(raw);val held=f.next()
            f.model.updateTaskList(tasks);val task=f.next();withTimeout(5000){task.owner.join()}
            f.model.toList();val list=f.next();withTimeout(5000){list.owner.join();f.model.data.first{it.note?.isList==true}}
            assertEquals(f.initial.content,f.row().content) // Older Room text must not replace the registered editor value.
            assertEquals(raw,f.model.localContentInput(f.initial.id));assertEquals(tasks,f.model.localTaskInput(f.initial.id))
            f.model.toTextNote();val text=f.next();withTimeout(5000){text.owner.join();f.model.data.first{it.note?.isList==false}}
            assertEquals(raw,f.model.localContentInput(f.initial.id))
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested(prepareLocalInput={f.model.flushVisibleInput(f.initial.id,f.initial.title,raw,null);true}){f.store.clear();exited.complete(Unit);true}
            f.permit.complete(Unit);withTimeout(5000){exited.await();held.owner.join()}
            assertEquals(raw,f.row().content);assertEquals(tasks,f.row().taskList.map{it.copy(localKey=null)});f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun sourceCompletionCannotOverwriteNewerAcceptedTextInput():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it};val gate=CompletableDeferred<Unit>()
            val inserted="\uFEFFinserted source";val newer="\uFEFFnewer accepted body\r\n\u0000  "
            val submitted=f.model.submitLocalSource(f.initial.id,f.initial.content){gate.await();f.real.patchEditorText(f.initial.id,content=inserted);inserted}
            f.model.setNoteContent(newer)
            assertFalse(f.model.isCurrentSource(f.initial.id,submitted));assertEquals(newer,f.model.localContentInput(f.initial.id))
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested(prepareLocalInput={submitted.await();true}){f.store.clear();exited.complete(Unit);true}
            assertFalse(exited.isCompleted);gate.complete(Unit);withTimeout(5000){exited.await()}
            assertEquals(newer,f.row().content);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun completedNodusWriteCanExitAfterProviderFlipWithoutCrossModeWrites():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it};val raw="\uFEFFalready locally durable\r\n\u0000  "
            f.model.setNoteContent(raw);val write=f.next();withTimeout(5000){write.owner.join()};assertNull(write.finished.await());assertEquals(raw,f.row().content)
            f.preferences.set(CloudService.NEXTCLOUD);f.selected.set(false);withTimeout(5000){f.model.data.first{!it.nodusSelected}}
            val result=CompletableDeferred<Boolean>();f.model.onBackRequested(onLocalFailure={result.complete(false)}){f.store.clear();result.complete(true);true}
            assertTrue("A provider change cannot trap an input whose own local write already completed",withTimeout(5000){result.await()})
            assertEquals(raw,f.row().content);assertTrue(f.writes.tryReceive().isFailure);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun failedSourceCannotBecomeWeakerTextRetryAndNewExplicitBodyMaySupersedeIt():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it};val proposed="\uFEFFsource CAS proposal";val newer="\uFEFFnew explicit body after failed source\r\n\u0000  "
            dbTrigger(f.db,"CREATE TRIGGER reject_source_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
            val source=f.model.submitLocalSource(f.initial.id,f.initial.content){f.real.patchEditorText(f.initial.id,content=proposed);proposed}
            assertTrue(runCatching{source.await()}.exceptionOrNull() is android.database.sqlite.SQLiteException)
            f.model.flushVisibleInput(f.initial.id,f.initial.title,proposed,null)
            val failed=CompletableDeferred<Unit>();f.model.onBackRequested(onLocalFailure={failed.complete(Unit)}){fail("failed source must not navigate");true};withTimeout(5000){failed.await()}
            val weakerReplay=f.writes.tryReceive().getOrNull()
            assertEquals(f.initial,f.row());f.unchangedFrozen();dbTrigger(f.db,"DROP TRIGGER reject_source_capture")
            f.model.setNoteContent(newer);val explicit=f.next();assertEquals(newer,explicit.content);withTimeout(5000){explicit.owner.join()};assertNull(explicit.finished.await())
            assertFalse(f.model.isCurrentSource(f.initial.id,source))
            val exited=CompletableDeferred<Unit>();f.model.onBackRequested(prepareLocalInput={!f.model.isCurrentSource(f.initial.id,source)}){f.store.clear();exited.complete(Unit);true};withTimeout(5000){exited.await()}
            assertEquals(newer,f.row().content);f.unchangedFrozen()
            assertNull("A failed Source CAS must never be replayed as an unrestricted text field patch",weakerReplay)
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun completedBirthWithSuppliedGraphCanExitAfterProviderFlip():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdInsert=true).also{opened=it}
            val book=f.db.notebookDao.insert(org.qosp.notes.data.model.Notebook("supplied notebook"))
            val refs=listOf(org.qosp.notes.data.model.Attachment(org.qosp.notes.data.model.Attachment.Type.GENERIC,"content://synthetic/share-one","\uFEFFdescription  ","one.bin"),
                org.qosp.notes.data.model.Attachment(org.qosp.notes.data.model.Attachment.Type.IMAGE,"content://synthetic/share-two","second","two.png"))
            val title="\uFEFFshare-created title  ";val raw="\uFEFFshare-created raw source\r\n\u0000  "
            f.model.initialize(0,title,raw,refs,true,book);val creation=f.next();f.insertPermit.complete(Unit);withTimeout(5000){creation.owner.join()}
            assertNull(creation.finished.await())
            val created=f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first().single{it.id!=f.initial.id}
            assertEquals(title,created.title);assertEquals(raw,created.content);assertTrue(created.isList);assertEquals(book,created.notebookId)
            assertEquals(refs,created.attachments.map{it.copy(localKey=null)});assertTrue(created.attachments.all{it.localKey!=null})
            f.preferences.set(CloudService.NEXTCLOUD);f.selected.set(false);withTimeout(5000){f.model.data.first{!it.nodusSelected}}
            val result=CompletableDeferred<Boolean>();f.model.onBackRequested(onLocalFailure={result.complete(false)}){f.store.clear();result.complete(true);true}
            assertTrue(withTimeout(5000){result.await()});assertTrue(f.writes.tryReceive().isFailure);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun newerInputAfterProviderFlipKeepsNodusWriterGuardInsteadOfCrossModeFallback():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdFirst=false).also{opened=it};val committed="\uFEFFcommitted before flip";val newer="\uFEFFnot yet retained after flip\r\n\u0000  "
            f.model.setNoteContent(committed);val old=f.next();withTimeout(5000){old.owner.join()};assertNull(old.finished.await())
            f.preferences.set(CloudService.NEXTCLOUD);f.selected.set(false);withTimeout(5000){f.model.data.first{!it.nodusSelected}}
            f.model.setNoteContent(newer);val current=f.next();assertEquals("text",current.kind);assertEquals(newer,current.content);withTimeout(5000){current.owner.join()}
            assertEquals("nodus_storage_selection_changed",current.finished.await()?.message)
            val title="\uFEFFnew title after provider flip  ";val tasks=listOf(NoteTask(90,"\uFEFFvisible task after flip\u0000  ",false))
            f.model.setNoteTitle(title);val titleWrite=f.next();withTimeout(5000){titleWrite.owner.join()};assertEquals("nodus_storage_selection_changed",titleWrite.finished.await()?.message)
            f.model.updateTaskList(tasks);val taskWrite=f.next();withTimeout(5000){taskWrite.owner.join()};assertEquals("nodus_storage_selection_changed",taskWrite.finished.await()?.message)
            assertFalse(f.model.data.value.nodusSelected)
            val row=f.row()
            // First-load/conversion rendering uses these owned getters even when provider data is false.
            assertEquals(title,f.model.localTitleInput(row.id)?:row.title)
            assertEquals(newer,f.model.localContentInput(row.id)?:row.content)
            assertEquals(tasks,f.model.localTaskInput(row.id)?:row.taskList)
            val result=CompletableDeferred<Boolean>();f.model.onBackRequested(onLocalFailure={result.complete(false)}){result.complete(true);true}
            assertFalse(withTimeout(5000){result.await()});assertEquals(committed,f.row().content);assertEquals(f.initial.title,f.row().title);assertEquals(f.initial.taskList,f.row().taskList);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun birthReadbackRejectsChangedSuppliedAttachmentAfterModeChange():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            val f=fixture(holdInsert=true,corruptBirthAttachment=true).also{opened=it};val raw="\uFEFFbirth input across mode change\r\n\u0000  "
            val ref=org.qosp.notes.data.model.Attachment(org.qosp.notes.data.model.Attachment.Type.GENERIC,"content://synthetic/bound-birth","exact supplied description","birth.bin")
            f.model.initialize(0,"\uFEFFbirth title",raw,listOf(ref),false,null);val creation=f.next()
            f.preferences.set(CloudService.NEXTCLOUD);f.selected.set(false);f.insertPermit.complete(Unit);withTimeout(5000){creation.owner.join()}
            assertNull(creation.finished.await()) // IO child returned; the initialization parent still must validate its local readback.
            val result=CompletableDeferred<Boolean>();f.model.onBackRequested(onLocalFailure={result.complete(false)}){result.complete(true);true}
            assertFalse(withTimeout(5000){result.await()});assertTrue(f.model.localExitError.value)
            val retained=f.db.noteDao.getAll(me.msoul.datastore.defaultOf()).first().single{it.id!=f.initial.id}
            assertEquals("changed before readback",retained.attachments.single().description)
            assertTrue(f.writes.tryReceive().isFailure);f.unchangedFrozen()
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    @Test fun pendingBackIsBoundToExactOriginViewOwnerAndBackStackEntry():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());var opened:Fixture?=null
        try{
            for(recreateView in listOf(true,false)){
                val f=fixture().also{opened=it};val raw="\uFEFFretained before stale navigation\r\n"
                val originView=android.view.View(RuntimeEnvironment.getApplication());val owner=mockk<androidx.lifecycle.LifecycleOwner>()
                val entry=mockk<androidx.navigation.NavBackStackEntry>();val otherEntry=mockk<androidx.navigation.NavBackStackEntry>()
                every{entry.destination.id}returns org.qosp.notes.R.id.fragment_editor;every{otherEntry.destination.id}returns org.qosp.notes.R.id.fragment_editor
                var currentView:android.view.View?=originView;var currentOwner:androidx.lifecycle.LifecycleOwner?=owner;var currentEntry:androidx.navigation.NavBackStackEntry?=entry
                fun valid()=org.qosp.notes.ui.editor.isEditorBackOriginCurrent(originView,owner,entry,currentView,currentOwner,currentEntry)
                assertTrue(valid());f.model.setNoteContent(raw);val write=f.next();var navigations=0;var displayedErrors=0;val ended=CompletableDeferred<Unit>()
                f.model.onBackRequested(prepareLocalInput={valid()},onLocalFailure={if(valid())displayedErrors++;ended.complete(Unit)}){if(valid()){navigations++;true}else false}
                if(recreateView){currentView=android.view.View(RuntimeEnvironment.getApplication());currentOwner=mockk()}
                else currentEntry=otherEntry // Same destination ID is not the same back-stack entry.
                assertFalse(valid());f.permit.complete(Unit);withTimeout(5000){ended.await();write.owner.join()}
                assertEquals(0,navigations);assertEquals(0,displayedErrors);assertEquals(raw,f.row().content);f.unchangedFrozen();f.close();opened=null
            }
        }finally{opened?.close();Dispatchers.resetMain()}
    }
    private fun hex(value:String)=value.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}
    private fun dbTrigger(db:AppDatabase,sql:String)=db.openHelper.writableDatabase.execSQL(sql)
}
