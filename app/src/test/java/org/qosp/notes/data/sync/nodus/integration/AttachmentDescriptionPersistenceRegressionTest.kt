package org.qosp.notes.data.sync.nodus.integration

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.*
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.NodusConfiguration
import org.qosp.notes.data.sync.nodus.NodusOrigin
import org.qosp.notes.data.sync.nodus.storage.NodusConnection
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.ui.attachments.dialog.AttachmentDialogViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentLinkedQueue

/** Original whole-write race remains retained. Hold the actual VM's typed action at
 * the repository boundary, then delegate into real Room/bridge, never a fake transform.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class AttachmentDescriptionPersistenceRegressionTest {
    private lateinit var db:AppDatabase
    private lateinit var directory:File
    private lateinit var scope:CoroutineScope
    private lateinit var bridge:NodusAppBridge
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var held:HeldRepository
    private lateinit var preferences:PreferenceRepository
    @Volatile private var selected=true
    private lateinit var model:AttachmentDialogViewModel
    private lateinit var store:ViewModelStore
    private lateinit var initial:Note
    private lateinit var alias:Attachment
    private lateinit var target:Attachment
    private lateinit var other:Attachment
    private var active:Write?=null
    private val raw="\uFEFF\uFEFFN0 e\u0301 🌲\r\n\t\u0000tail\u0000  "
    private val title="\uFEFF\uFEFFN1 title e\u0301 🌿\u0000  "
    private val source="\uFEFF\uFEFFN1 source e\u0301 🌿\r\n\t\u0000trailing\u0000  "
    private val description="selected reference only e\u0301 🌱  "
    private class Write(val noteId:Long,val target:Attachment,val description:String,val owner:Job) {
        val permit=CompletableDeferred<Unit>();val finished=CompletableDeferred<Unit>()
    }
    private class Whole(val note:Note,val sync:Boolean,val expectedStorage:Boolean?,val owner:Job) {
        val permit=CompletableDeferred<Unit>();val finished=CompletableDeferred<Unit>()
    }
    private class HeldRepository(private val actual:NoteRepository):NoteRepository by actual {
        val fetched=ConcurrentLinkedQueue<Note>()
        val calls=Channel<Write>(Channel.UNLIMITED)
        val wholeCalls=Channel<Whole>(Channel.UNLIMITED)
        override suspend fun updateNotes(vararg notes:Note,sync:Boolean,expectedStorage:Boolean?) {
            val write=Whole(notes.single(),sync,expectedStorage,currentCoroutineContext()[Job]!!)
            wholeCalls.send(write)
            try{write.permit.await();actual.updateNotes(write.note,sync=sync,expectedStorage=expectedStorage);write.finished.complete(Unit)}
            catch(error:Throwable){write.finished.completeExceptionally(error);throw error}
        }
        override fun getById(noteId:Long):Flow<Note?> = actual.getById(noteId).onEach{if(it!=null)fetched.add(it)}
        override suspend fun patchPrivateAttachmentDescription(noteId:Long,target:Attachment,description:String) {
            val write=Write(noteId,target,description,currentCoroutineContext()[Job]!!)
            calls.send(write)
            try{
                write.permit.await()
                actual.patchPrivateAttachmentDescription(write.noteId,write.target,write.description)
                write.finished.complete(Unit)
            }catch(error:Throwable){write.finished.completeExceptionally(error);throw error}
        }
    }
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        directory=Files.createTempDirectory("nodus-attachment-description-room").toFile()
        Files.setPosixFilePermissions(directory.toPath(),PosixFilePermissions.fromString("rwx------"))
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"notes.db").path).allowMainThreadQueries().build()
        scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        bridge=NodusAppBridge(db,{selected}){config}
        val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),bridge)
        db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"))
        bridge.activate("c")
        val id=notes.insertNote(Note(title=raw,content=raw,color=NoteColor.Teal,creationDate=100,modifiedDate=200,
            isLocalOnly=true,isArchived=true,isPinned=true,isCompactPreview=true,screenAlwaysOn=true,
            taskList=listOf(NoteTask(7,"inactive",true,"task-key")),attachments=listOf(
                Attachment(Attachment.Type.GENERIC,"content://unit/shared","original alias","alias.bin"),
                Attachment(Attachment.Type.GENERIC,"content://unit/shared","original selected","selected.bin"),
                Attachment(Attachment.Type.GENERIC,"content://unit/other","retained other","other.bin"))))
        initial=requireNotNull(db.noteDao.getById(id).first())
        alias=initial.attachments[0];target=initial.attachments[1];other=initial.attachments[2]
        assertTrue(bridge.selectedForStorage());assertTrue(initial.isLocalOnly)
        assertEquals(alias.path,target.path);assertNotEquals(alias.localKey,target.localKey)
        assertTrue(initial.attachments.all{it.localKey!=null});assertFalse(alias.sameReferenceAs(target))
        preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
        held=HeldRepository(notes);model=AttachmentDialogViewModel(held,preferences);store=ViewModelStore()
        val factory=object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(modelClass:Class<T>):T=model as T
        }
        assertSame(model,ViewModelProvider(store,factory)[AttachmentDialogViewModel::class.java])
    }
    @After fun close():Unit=runBlocking {
        active?.permit?.complete(Unit)
        if(this@AttachmentDescriptionPersistenceRegressionTest::store.isInitialized){
            val owner=model.viewModelScope.coroutineContext[Job]!!;store.clear();withTimeout(5000){owner.join()}
        }
        if(this@AttachmentDescriptionPersistenceRegressionTest::scope.isInitialized){scope.cancel();withTimeout(5000){scope.coroutineContext[Job]!!.join()}}
        if(this@AttachmentDescriptionPersistenceRegressionTest::db.isInitialized)db.close()
        if(this@AttachmentDescriptionPersistenceRegressionTest::directory.isInitialized)println("ATTACHMENT_DESCRIPTION_PRIVATE_ROOM_FIXTURE path=${directory.path}") // Retained, no cleanup.
        Dispatchers.resetMain()
    }
    private suspend fun row()=requireNotNull(db.noteDao.getById(initial.id).first())
    private fun hex(note:Note)=listOf(note.title,note.content).map{v->v.toByteArray(Charsets.UTF_8).joinToString(""){"%02X".format(it.toInt() and 255)}}
    private suspend fun holdActualDescription(input:String=description):Write {
        model.updateAttachmentDescription(initial.id,target,input)
        val write=withTimeout(5000){held.calls.receive()}.also{active=it}
        assertTrue(held.fetched.isEmpty());assertEquals(initial,row());assertFalse(write.owner.isCompleted)
        assertEquals(initial.id,write.noteId);assertEquals(target,write.target);assertEquals(input,write.description)
        return write
    }
    private suspend fun complete(write:Write){assertTrue(write.permit.complete(Unit));withTimeout(5000){write.finished.await();write.owner.join()};assertTrue(held.fetched.isEmpty());assertTrue(held.wholeCalls.tryReceive().isFailure)}
    private fun assertSelectedDescriptionOnly(note:Note) {
        assertEquals(1,note.attachments.count{it.localKey==target.localKey})
        assertEquals(description,note.attachments.single{it.localKey==target.localKey}.description)
        assertEquals(target.copy(description=description),note.attachments.single{it.localKey==target.localKey})
        assertEquals(1,note.attachments.count{it.localKey==alias.localKey})
        assertNotEquals(description,note.attachments.single{it.localKey==alias.localKey}.description)
        assertTrue(note.isLocalOnly)
    }
    @Test fun oldDescriptionMustComposeWithNewRawFieldsAndFreshReferenceMetadataOrderAndAddition():Unit=runBlocking {
        val write=holdActualDescription()
        notes.patchEditorText(initial.id,title=title);notes.patchEditorText(initial.id,content=source);notes.patchEditorColor(initial.id,NoteColor.Purple)
        val freshAlias=alias.copy(description="fresh alias metadata",fileName="fresh alias name.bin")
        notes.updateNotes(row().copy(attachments=listOf(other,freshAlias,target))) // Fresh, immediate real writer; never the held N0 payload.
        notes.appendEditorAttachments(initial.id,listOf(Attachment(Attachment.Type.GENERIC,"content://unit/added","new reference","added.bin")))
        val before=row();assertEquals(listOf(title,source),listOf(before.title,before.content));assertEquals(NoteColor.Purple,before.color)
        val added=before.attachments.last();assertNotNull(added.localKey);assertTrue(initial.attachments.none{it.localKey==added.localKey})
        assertEquals(listOf(other,freshAlias,target,added),before.attachments)
        complete(write)
        val after=row();assertSelectedDescriptionOnly(after) // Intended stable-ref effect and no shared-path retarget still succeed.
        val expected=before.copy(attachments=listOf(other,freshAlias,target.copy(description=description),added),modifiedDate=after.modifiedDate)
        println("ATTACHMENT_DESCRIPTION_FOLLOWUP typed_action_boundary=true local_only=true expected_title_source_utf8=${hex(expected)} actual_title_source_utf8=${hex(after)} expected_color=${expected.color} actual_color=${after.color} expected_ref_keys=${expected.attachments.map{it.localKey}} actual_ref_keys=${after.attachments.map{it.localKey}} expected_alias=${freshAlias.description} actual_alias=${after.attachments.single{it.localKey==alias.localKey}.description} intended_selected_description_applied=true")
        val failures=buildList {
            if(hex(expected)!=hex(after))add("new raw title/source overwritten")
            if(expected.color!=after.color)add("new color overwritten")
            if(expected.attachments!=after.attachments)add("fresh alias metadata/order/references overwritten")
            if(expected!=after)add("current fields or intended description not composed (description owns modifiedDate)")
        }
        assertTrue("Local-only Nodus description must retain newer fields and stable references: $failures",failures.isEmpty())
    }
    @Test fun typedVmDescriptionRetainsFreshSelectedMetadataRatherThanObservedObjectFields():Unit=runBlocking {
        val write=holdActualDescription()
        val fresh=target.copy(type=Attachment.Type.AUDIO,fileName="fresh selected name.bin",description="fresh selected metadata")
        notes.updateNotes(row().copy(attachments=listOf(alias,fresh,other)))
        val before=row();complete(write);val after=row()
        assertEquals(before.copy(attachments=listOf(alias,fresh.copy(description=description),other),modifiedDate=after.modifiedDate),after)
    }
    @Test fun vmPreservesEmptyAndRawDescriptionWithoutTrimmingOrNormalization():Unit=runBlocking {
        for(input in listOf("","\uFEFF\uFEFFe\u0301 🌱\r\n\t\u0000tail\u0000  ")){
            initial=row();val before=initial;val write=holdActualDescription(input);complete(write);val after=row()
            assertEquals(before.copy(attachments=listOf(alias,target.copy(description=input),other),modifiedDate=after.modifiedDate),after)
        }
    }
    @Test fun exactObjectFallbackUpdatesAllEqualMatchesWithoutSharedPathRetarget():Unit=runBlocking {
        val keyless=target.copy(localKey=null);val different=keyless.copy(description="not equal alias",fileName="alias.bin")
        db.noteDao.updateNodusPreservingText(row().copy(attachments=listOf(different,keyless,keyless.copy())).toEntity()) // Owned pre-normalization fixture.
        val before=row();notes.patchPrivateAttachmentDescription(initial.id,keyless,description);val after=row()
        assertEquals(listOf(different,keyless.copy(description=description),keyless.copy(description=description)),after.attachments.map{it.copy(localKey=null)})
        assertEquals(3,after.attachments.mapNotNull{it.localKey}.toSet().size) // Existing bridge normalizes missing keys after the map.
        assertEquals(before.copy(attachments=after.attachments,modifiedDate=after.modifiedDate),after)
    }
    @Test fun absentStableReferenceKeepsExistingNoOpDateBehaviorAndDoesNotRetargetSamePath():Unit=runBlocking {
        val before=row();notes.patchPrivateAttachmentDescription(initial.id,target.copy(localKey="absent-ref-key"),description);val after=row()
        assertEquals(before.copy(modifiedDate=after.modifiedDate),after);assertNotEquals(before.modifiedDate,after.modifiedDate)
        assertEquals(listOf(alias,target,other),after.attachments)
    }
    @Test fun selectedPausedPrivateDescriptionKeepsRawFieldsAndDoesNotInventCapture():Unit=runBlocking {
        bridge.deactivate();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        val before=row();notes.patchPrivateAttachmentDescription(initial.id,target,description);val after=row()
        assertEquals(before.copy(attachments=listOf(alias,target.copy(description=description),other),modifiedDate=after.modifiedDate),after)
        assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
    }
    private suspend fun failure(block:suspend()->Unit)=requireNotNull(runCatching{block()}.exceptionOrNull())
    private fun repository(database:AppDatabase,appBridge:NodusAppBridge?)=NoteRepositoryImpl(database.noteDao,database.idMappingDao,database.reminderDao,
        mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),appBridge)
    @Test fun invalidMissingAndBridgeLessPrivateDescriptionNeverWritesOrRevives():Unit=runBlocking {
        val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        assertTrue(failure{notes.patchPrivateAttachmentDescription(0,target,description)} is IllegalArgumentException)
        assertEquals("editor_target_missing",failure{notes.patchPrivateAttachmentDescription(999,target,description)}.message)
        assertNull(db.noteDao.getById(999).first())
        assertEquals("nodus_storage_unavailable",failure{repository(db,null).patchPrivateAttachmentDescription(initial.id,target,description)}.message)
        assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
    }
    @Test fun unsafeNoteTriggerRejectsBeforeAttachmentOrAuditWrite():Unit=runBlocking {
        val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TABLE description_audit (value TEXT)")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER unsafe_description AFTER UPDATE ON notes BEGIN INSERT INTO description_audit VALUES(NEW.attachments); END")
        try{
            assertEquals("nodus_note_trigger_unsupported",failure{notes.patchPrivateAttachmentDescription(initial.id,target,description)}.message)
            assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
            db.openHelper.readableDatabase.query("SELECT count(*) FROM description_audit").use{assertTrue(it.moveToFirst());assertEquals(0,it.getInt(0))}
        }finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER unsafe_description")}
    }
    @Test fun utf16PrivateDescriptionRejectsBeforeAnyWrite():Unit=runBlocking {
        val path=File(directory,"description-utf16.db")
        android.database.sqlite.SQLiteDatabase.openDatabase(path.path,null,android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY or android.database.sqlite.SQLiteDatabase.NO_LOCALIZED_COLLATORS).use{it.execSQL("PRAGMA encoding='UTF-16le'");it.execSQL("CREATE TABLE encoding_probe (id INTEGER)")}
        val otherDb=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,path.path).allowMainThreadQueries().build()
        try{
            val ref=target.copy(localKey="utf16-ref");val id=otherDb.noteDao.insert(Note(title="anchor",content="anchor",isLocalOnly=true,attachments=listOf(ref)).toEntity())
            val before=otherDb.noteDao.getById(id).first();val repo=repository(otherDb,NodusAppBridge(otherDb,{true}){null})
            assertEquals("editor_database_encoding_unsupported",failure{repo.patchPrivateAttachmentDescription(id,ref,description)}.message)
            assertEquals(before,otherDb.noteDao.getById(id).first());assertNull(otherDb.nodusDao.integration());assertTrue(otherDb.nodusDao.captures("c").isEmpty())
        }finally{otherDb.close()}
    }
    @Test fun privateDescriptionAndCurrentReferencesRollBackWithActualCaptureFailure():Unit=runBlocking {
        val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_description_capture BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        try{
            failure{notes.patchPrivateAttachmentDescription(initial.id,target,description)}
            assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
        }finally{db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_description_capture")}
    }
    @Test fun stableLegacyVmStillFetchesAndWritesWholeNoteWithFalseAssertion():Unit=runBlocking {
        notes.patchEditorText(initial.id,"legacy title","legacy source");selected=false;preferences.set(CloudService.NEXTCLOUD)
        val before=row();model.updateAttachmentDescription(initial.id,target,description)
        val write=withTimeout(5000){held.wholeCalls.receive()}
        assertEquals(listOf(before),held.fetched.toList());assertEquals(false,write.expectedStorage);assertTrue(write.sync)
        write.permit.complete(Unit);withTimeout(5000){write.finished.await();write.owner.join()}
        assertEquals(before.copy(attachments=listOf(alias,target.copy(description=description),other),modifiedDate=write.note.modifiedDate),row())
        assertTrue(held.calls.tryReceive().isFailure)
    }
    private fun rejectedVmAction(initialNodus:Boolean,makeShared:Boolean=false) {
        var escaped:IllegalStateException?=null
        val expected=if(makeShared)"nodus_attachment_description_scope_changed" else "nodus_storage_selection_changed"
        try{runTest{
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            withContext(Dispatchers.Default){
                if(!initialNodus)notes.patchEditorText(initial.id,"legacy title","legacy source")
                selected=initialNodus;preferences.set(if(initialNodus)CloudService.NODUS else CloudService.NEXTCLOUD)
                model.updateAttachmentDescription(initial.id,target,description)
                val action=if(initialNodus)withTimeout(5000){held.calls.receive()}else null
                val whole=if(!initialNodus)withTimeout(5000){held.wholeCalls.receive()}else null
                try{
                    selected=true
                    notes.patchEditorText(initial.id,title=title,content=source);notes.patchEditorColor(initial.id,NoteColor.Purple)
                    if(makeShared)db.noteDao.updateNodusPreservingText(row().copy(isLocalOnly=false).toEntity()) // Scope fixture only, NOT privacy/lifecycle acceptance.
                    else{selected=!initialNodus;preferences.set(if(selected)CloudService.NODUS else CloudService.NEXTCLOUD)}
                    val before=row();val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
                    val completion=if(action!=null){action.permit.complete(Unit);runCatching{withTimeout(5000){action.finished.await()}}}
                        else{whole!!.permit.complete(Unit);runCatching{withTimeout(5000){whole.finished.await()}}}
                    withTimeout(5000){(action?.owner ?: whole!!.owner).join()}
                    assertEquals(expected,completion.exceptionOrNull()?.message)
                    assertEquals(before,row());assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
                    if(initialNodus){assertTrue(held.fetched.isEmpty());assertTrue(held.wholeCalls.tryReceive().isFailure)}else assertEquals(false,whole!!.expectedStorage)
                }finally{action?.permit?.complete(Unit);whole?.permit?.complete(Unit)}
            }
        }}catch(error:IllegalStateException){escaped=error}
        assertEquals(expected,escaped?.message) // Existing uncaught VM policy, not a new production handler/Keep result.
    }
    @Test fun nodusVmDispatchRejectsSwitchToLegacyBeforeDescriptionWrite()=rejectedVmAction(true)
    @Test fun legacyVmDispatchRejectsSwitchToNodusBeforeWholeNoteWrite()=rejectedVmAction(false)
    @Test fun privateVmDescriptionRejectsCurrentSharedFlagWithoutFallingThroughReceiptGate()=rejectedVmAction(true,true)
    @Test fun noNewerEditControlUpdatesOnlySelectedStableReferenceAndPreservesRawFields():Unit=runBlocking {
        val write=holdActualDescription();complete(write)
        val after=row();assertSelectedDescriptionOnly(after)
        assertEquals(hex(initial),hex(after));assertEquals(initial.copy(attachments=listOf(alias,target.copy(description=description),other),modifiedDate=after.modifiedDate),after)
        assertNotEquals(initial.modifiedDate,after.modifiedDate)
        assertTrue(held.calls.tryReceive().isFailure)
    }
}
