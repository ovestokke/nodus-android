package org.qosp.notes.data.sync.nodus.integration

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.*
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.NodusDraft
import org.qosp.notes.data.sync.nodus.engine.decodeDraft
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.ui.ActivityViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class ResidualActivityFieldsRoomTest {
    private lateinit var db:AppDatabase
    private lateinit var directory:File
    private lateinit var bridge:NodusAppBridge
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var scope:CoroutineScope
    @Volatile private var selected=true
    private val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
    private val raw="\uFEFF\uFEFFe\u0301 🌲\r\n\t\u0000tail\u0000  "
    private enum class Field(val ownsDate:Boolean) { ARCHIVE(true), HIDDEN(true), MARKDOWN(true), SCREEN(false), COMPACT(false) }
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-residual-activity-room").toFile()
        Files.setPosixFilePermissions(directory.toPath(),PosixFilePermissions.fromString("rwx------"))
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"notes.db").path).allowMainThreadQueries().build()
        scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        bridge=NodusAppBridge(db,{selected}){config};notes=repository(db,bridge)
        db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"));bridge.activate("c")
    }
    @After fun close():Unit=runBlocking {scope.cancel();withTimeout(5000){scope.coroutineContext[Job]!!.join()};db.close();println("RESIDUAL_ACTIVITY_PRIVATE_ROOM_FIXTURE path=${directory.path}")}
    private fun repository(database:AppDatabase,appBridge:NodusAppBridge?)=NoteRepositoryImpl(database.noteDao,database.idMappingDao,database.reminderDao,
        mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),appBridge)
    private suspend fun create():Long {
        val book=db.notebookDao.insert(Notebook("retained FK"))
        val id=notes.insertNote(Note(title=raw,content=raw,notebookId=book,color=NoteColor.Teal,modifiedDate=200,
            taskList=listOf(NoteTask(7,"inactive",true)),attachments=listOf(Attachment(Attachment.Type.GENERIC,"content://unit/retained","retained","file.bin"))))
        notes.patchEditorText(id,raw+"N1 title",raw+"N1 source");notes.patchEditorColor(id,NoteColor.Purple)
        db.noteDao.updateNodusPreservingText(row(id).copy(isDeleted=true,deletionDate=9000,modifiedDate=8888).toEntity()) // Controlled columns, NOT lifecycle API acceptance.
        return id
    }
    private suspend fun row(id:Long)=requireNotNull(db.noteDao.getById(id).first())
    private suspend fun patch(repo:NoteRepository,id:Long,field:Field,value:Boolean) {
        when(field){Field.ARCHIVE->repo.patchActivityArchive(id,value);Field.HIDDEN->repo.patchActivityHidden(id,value);Field.MARKDOWN->repo.patchActivityMarkdown(id,value);Field.SCREEN->repo.patchActivityScreenAlwaysOn(id,value);Field.COMPACT->repo.patchActivityCompactPreview(id,value)}
    }
    private fun expected(note:Note,field:Field,value:Boolean)=when(field){Field.ARCHIVE->note.copy(isArchived=value);Field.HIDDEN->note.copy(isHidden=value);Field.MARKDOWN->note.copy(isMarkdownEnabled=value);Field.SCREEN->note.copy(screenAlwaysOn=value);Field.COMPACT->note.copy(isCompactPreview=value)}
    private suspend fun failure(block:suspend()->Unit)=requireNotNull(runCatching{block()}.exceptionOrNull())
    private suspend fun freeze(id:Long):NodusOutbox {
        val root=db.nodusDao.existingRootFixture(id,"old-map-$id","old-wire-$id","old-key-$id")
        val mapping=root.mappingId;val intent="old-intent-$id";val request="old-request-$id"
        val body=NodusJson.encode(V2EditNote.serializer(),V2EditNote("device",request,"1",title=WireField.Present(raw),text=WireField.Present(raw))).toByteArray()
        val draft=NodusDraft("PATCH","/api/v2/notes/${root.wireId}",body,"device",request,"epoch",null)
        db.nodusDao.recordLocalChange("c",mapping,0,intent,NodusJson.encode(NodusDraft.serializer(),draft).toByteArray())
        assertArrayEquals(body,decodeDraft(requireNotNull(db.nodusDao.intent("c",intent))).body)
        val operation=NodusOutbox("c","old-operation-$id",intent,mapping,1,"v2","PATCH","/api/v2/notes/${root.wireId}","application/json",body,null,null,null,"device",request,"epoch",NodusOutboxState.PREPARED)
        db.nodusDao.prepare(operation);return operation // Synthetic validated PREPARED, never sent/accepted.
    }
    private suspend fun retained(operation:NodusOutbox) {
        val actual=requireNotNull(db.nodusDao.outbox("c",operation.operationId))
        assertEquals(operation.copy(body=null),actual.copy(body=null));assertArrayEquals(operation.body,actual.body)
    }
    @Test fun bothValuesOfSharedFieldsOwnOnlyTheirColumnAndDateWithActualCapture():Unit=runBlocking {
        val id=create();val frozen=freeze(id)
        for(field in Field.entries.filter{it.ownsDate})for(value in listOf(true,false)){
            db.noteDao.updateLastModified(id,8888);val before=row(id);val generation=db.nodusDao.integration()!!.generation;val captures=db.nodusDao.captures("c")
            patch(notes,id,field,value);val after=row(id)
            assertEquals(expected(before,field,value).copy(modifiedDate=after.modifiedDate),after);assertNotEquals(8888L,after.modifiedDate)
            assertEquals(generation+1,db.nodusDao.integration()!!.generation);assertEquals(captures.size+1,db.nodusDao.captures("c").size);retained(frozen)
        }
    }
    @Test fun bothValuesOfBothDeviceFieldsPreserveDateAndHaveZeroActualCaptureOrGeneration():Unit=runBlocking {
        val id=create();val frozen=freeze(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_device_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        try{for(field in Field.entries.filterNot{it.ownsDate})for(value in listOf(true,false)){
            val before=row(id);patch(notes,id,field,value);assertEquals(expected(before,field,value),row(id));assertEquals(8888L,row(id).modifiedDate)
            assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());retained(frozen)
        }}finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_device_capture")}
    }
    @Test fun sharedFieldsRollBackTheirColumnDateAndCaptureWithFrozenOperationIntact():Unit=runBlocking {
        val id=create();val frozen=freeze(id);val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_shared_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        try{for(field in Field.entries.filter{it.ownsDate})for(value in listOf(true,false)){
            failure{patch(notes,id,field,value)};assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());retained(frozen)
        }}finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_shared_capture")}
    }
    @Test fun missingInvalidProviderAndBridgeLessEntriesCannotWriteOrRevive():Unit=runBlocking {
        val id=create();val frozen=freeze(id);val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        for(field in Field.entries){
            assertTrue(failure{patch(notes,0,field,true)} is IllegalArgumentException)
            assertEquals("editor_target_missing",failure{patch(notes,999,field,true)}.message);assertNull(db.noteDao.getById(999).first())
            selected=false;assertEquals("nodus_storage_selection_changed",failure{patch(notes,id,field,true)}.message);selected=true
            assertEquals("nodus_storage_unavailable",failure{patch(repository(db,null),id,field,true)}.message)
            assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());retained(frozen)
        }
    }
    @Test fun unsafeTriggerRejectsBeforeOwnedColumnCaptureOrAuditWrite():Unit=runBlocking {
        val id=create();val frozen=freeze(id);val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TABLE residual_audit (value TEXT)")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER unsafe_residual AFTER UPDATE ON notes BEGIN INSERT INTO residual_audit VALUES(NEW.content); END")
        try{for(field in Field.entries){
            assertEquals("nodus_note_trigger_unsupported",failure{patch(notes,id,field,true)}.message)
            assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());retained(frozen)
            db.openHelper.readableDatabase.query("SELECT count(*) FROM residual_audit").use{assertTrue(it.moveToFirst());assertEquals(0,it.getInt(0))}
        }}finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER unsafe_residual")}
    }
    @Test fun unsupportedUtf16RejectsEveryFamilyBeforeWriting():Unit=runBlocking {
        val path=File(directory,"residual-utf16.db")
        android.database.sqlite.SQLiteDatabase.openDatabase(path.path,null,android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY or android.database.sqlite.SQLiteDatabase.NO_LOCALIZED_COLLATORS).use{it.execSQL("PRAGMA encoding='UTF-16le'");it.execSQL("CREATE TABLE encoding_probe (id INTEGER)")}
        val other=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,path.path).allowMainThreadQueries().build()
        try{
            val id=other.noteDao.insert(Note(title="anchor",content="anchor").toEntity());val before=other.noteDao.getById(id).first();val repo=repository(other,NodusAppBridge(other,{true}){null})
            for(field in Field.entries){assertEquals("editor_database_encoding_unsupported",failure{patch(repo,id,field,true)}.message);assertEquals(before,other.noteDao.getById(id).first())}
            assertNull(other.nodusDao.integration());assertTrue(other.nodusDao.captures("c").isEmpty())
        }finally{other.close()}
    }
    @Test fun selectedPausedAndPrivateRowsRetainExactSourceForAllFamilies():Unit=runBlocking {
        val id=notes.insertNote(Note(title=raw,content=raw,isLocalOnly=true));bridge.deactivate();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        for(field in Field.entries)for(value in listOf(true,false)){val before=row(id);patch(notes,id,field,value);val after=row(id);assertEquals(expected(before,field,value).copy(modifiedDate=if(field.ownsDate)after.modifiedDate else before.modifiedDate),after)}
        assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
    }
    private fun activity(repo:NoteRepository,prefs:PreferenceRepository)=ActivityViewModel(repo,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun actualBulkCommitsFirstRowBeforeLaterMissingRowFailure() {
        var escaped:IllegalStateException?=null
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            val id=create();val frozen=freeze(id);val before=row(id);val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
            val model=activity(notes,prefs);val result=CompletableDeferred<Throwable?>()
            try{
                val job=model.archiveNotes(before,before.copy(id=999));job.invokeOnCompletion{result.complete(it)};withTimeout(5000){job.join()}
                assertEquals("editor_target_missing",result.await()?.message);val after=row(id)
                assertEquals(before.copy(isArchived=true,modifiedDate=after.modifiedDate),after);assertNull(db.noteDao.getById(999).first());retained(frozen)
            }finally{model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();Dispatchers.resetMain()}
        }}}catch(error:IllegalStateException){escaped=error}
        assertEquals("editor_target_missing",escaped?.message)
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun dispatchGap(from:Boolean) {
        var escaped:IllegalStateException?=null
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            val id=create();val frozen=freeze(id);val before=row(id);val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
            val prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(if(from)CloudService.NODUS else CloudService.NEXTCLOUD)}
            val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            val wrapper=object:NoteRepository by notes {
                override suspend fun patchActivityArchive(noteId:Long,archived:Boolean){entered.complete(Unit);release.await();notes.patchActivityArchive(noteId,archived)}
                override suspend fun updateNotes(vararg notes:Note,sync:Boolean,expectedStorage:Boolean?){assertEquals(false,expectedStorage);entered.complete(Unit);release.await();this@ResidualActivityFieldsRoomTest.notes.updateNotes(*notes,sync=sync,expectedStorage=expectedStorage)}
            }
            selected=from;val model=activity(wrapper,prefs);val result=CompletableDeferred<Throwable?>()
            try{
                val job=model.archiveNotes(before);job.invokeOnCompletion{result.complete(it)}
                withTimeout(5000){entered.await()};selected=!from;prefs.set(if(selected)CloudService.NODUS else CloudService.NEXTCLOUD)
                release.complete(Unit);withTimeout(5000){job.join()};assertEquals("nodus_storage_selection_changed",result.await()?.message)
                assertEquals(before,row(id));assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration());retained(frozen)
            }finally{release.complete(Unit);model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();Dispatchers.resetMain()}
        }}}catch(error:IllegalStateException){escaped=error}
        assertEquals("nodus_storage_selection_changed",escaped?.message)
    }
    @Test fun actualCommonDispatchRejectsBothProviderGaps(){dispatchGap(false);dispatchGap(true)}
}
