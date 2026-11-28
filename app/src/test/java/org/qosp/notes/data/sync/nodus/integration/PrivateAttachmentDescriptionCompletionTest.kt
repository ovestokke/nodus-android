package org.qosp.notes.data.sync.nodus.integration

import android.os.Looper
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.qosp.notes.R
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.*
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.NodusConfiguration
import org.qosp.notes.data.sync.nodus.NodusOrigin
import org.qosp.notes.data.sync.nodus.storage.NodusConnection
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.attachments.dialog.AttachmentDialogViewModel
import org.qosp.notes.ui.attachments.dialog.EditAttachmentDialog
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentLinkedQueue

/** Actual Material DialogFragment button/input, real VM/owned repository/Room/capture.
 * The repository wrapper holds the genuine command, never replaces its mutation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class PrivateAttachmentDescriptionCompletionTest {
    private lateinit var directory:File
    private lateinit var db:AppDatabase
    private lateinit var appScope:CoroutineScope
    private lateinit var notes:NoteRepositoryImpl
    private lateinit var bridge:NodusAppBridge
    private lateinit var held:Held
    private lateinit var preferences:PreferenceRepository
    private lateinit var activity:FragmentActivity
    private lateinit var controller:ActivityController<FragmentActivity>
    private lateinit var initial:Note
    private lateinit var target:Attachment
    private lateinit var alias:Attachment
    private val models=mutableListOf<AttachmentDialogViewModel>()
    private val calls=mutableListOf<Write>()
    private val uncaught=ConcurrentLinkedQueue<Throwable>()
    private var oldHandler:Thread.UncaughtExceptionHandler?=null
    @Volatile private var selected=true
    private val raw="\uFEFFraw e\u0301 🌱\r\n\t\u0000trailing\u0000  "

    private class Write(val id:Long,val target:Attachment,val description:String,val owner:Job) {
        val permit=CompletableDeferred<Unit>();val finished=CompletableDeferred<Unit>()
    }
    private class Held(private val actual:NoteRepository):NoteRepository by actual {
        val writes=Channel<Write>(Channel.UNLIMITED)
        val fetched=ConcurrentLinkedQueue<Note>()
        val wholeAssertions=ConcurrentLinkedQueue<Boolean?>()
        override suspend fun updateNotes(vararg notes:Note,sync:Boolean,expectedStorage:Boolean?) {
            wholeAssertions+=expectedStorage
            actual.updateNotes(*notes,sync=sync,expectedStorage=expectedStorage)
        }
        override fun getById(noteId:Long):Flow<Note?> = actual.getById(noteId).onEach{if(it!=null)fetched+=it}
        override suspend fun patchPrivateAttachmentDescriptionTargets(noteId:Long,targets:List<Attachment>,description:String):List<Attachment> {
            val io=currentCoroutineContext()[Job]!!
            val command=io.parent?.takeIf{it is Deferred<*>} ?: io
            val write=Write(noteId,targets.first(),description,command)
            writes.send(write)
            try{write.permit.await();val result=actual.patchPrivateAttachmentDescriptionTargets(noteId,targets,description);write.finished.complete(Unit);return result}
            catch(error:Throwable){write.finished.completeExceptionally(error);throw error}
        }
        override suspend fun patchPrivateAttachmentDescription(noteId:Long,target:Attachment,description:String) {
            val write=Write(noteId,target,description,currentCoroutineContext()[Job]!!)
            writes.send(write)
            try{write.permit.await();actual.patchPrivateAttachmentDescription(noteId,target,description);write.finished.complete(Unit)}
            catch(error:Throwable){write.finished.completeExceptionally(error);throw error}
        }
    }
    @Before fun setup():Unit=runBlocking {
        oldHandler=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler{_,error->uncaught+=error;println("PRIVATE_DESCRIPTION_UNCAUGHT ${error.javaClass.name}:${error.message}")}
        directory=Files.createTempDirectory("nodus-private-description-completion-room").toFile()
        Files.setPosixFilePermissions(directory.toPath(),PosixFilePermissions.fromString("rwx------"))
        db=Room.databaseBuilder(org.robolectric.RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"notes.db").path).allowMainThreadQueries().build()
        appScope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        bridge=NodusAppBridge(db,{selected}){config}
        val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
        notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(appScope),mockk(relaxed=true),bridge)
        db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"));bridge.activate("c")
        val id=notes.insertNote(Note(title="\uFEFFtitle e\u0301\u0000  ",content="\uFEFFsource\r\n\u0000  ",isLocalOnly=true,creationDate=100,modifiedDate=150,attachments=listOf(
            Attachment(Attachment.Type.GENERIC,"content://unit/same","alias description","alias.bin"),
            Attachment(Attachment.Type.GENERIC,"content://unit/same","original description","target.bin"))))
        initial=requireNotNull(db.noteDao.getById(id).first());alias=initial.attachments[0];target=initial.attachments[1]
        assertNotEquals(alias.localKey,target.localKey)
        preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true)).also{it.set(CloudService.NODUS)}
        held=Held(notes)
        stopKoin()
        startKoin{modules(module{viewModel{AttachmentDialogViewModel(held,preferences).also{models+=it}}})}
        controller=Robolectric.buildActivity(FragmentActivity::class.java);activity=controller.get();activity.setTheme(R.style.AppTheme);controller.setup()
    }
    @After fun close():Unit=runBlocking {
        try {
            calls.forEach{it.permit.complete(Unit)}
            if(this@PrivateAttachmentDescriptionCompletionTest::controller.isInitialized){controller.pause().stop().destroy();settle()}
            for(model in models)withTimeout(5000){model.viewModelScope.coroutineContext[Job]!!.join()}
        } finally {
            if(this@PrivateAttachmentDescriptionCompletionTest::appScope.isInitialized){appScope.cancel();withTimeout(5000){appScope.coroutineContext[Job]!!.join()}}
            if(this@PrivateAttachmentDescriptionCompletionTest::db.isInitialized)db.close()
            stopKoin();Thread.setDefaultUncaughtExceptionHandler(oldHandler)
            if(this@PrivateAttachmentDescriptionCompletionTest::directory.isInitialized)println("PRIVATE_DESCRIPTION_COMPLETION_ROOM path=${directory.path}")
            assertTrue("unexpected uncaught VM/UI failures: $uncaught",uncaught.isEmpty())
        }
    }
    private fun settle(){shadowOf(Looper.getMainLooper()).idle()}
    private fun until(message:String,predicate:()->Boolean) {
        val deadline=System.nanoTime()+5_000_000_000L
        while(!predicate() && System.nanoTime()<deadline){settle();Thread.yield()}
        settle();assertTrue(message,predicate())
    }
    private fun open():Pair<EditAttachmentDialog,EditText> {
        val fragment=EditAttachmentDialog.build(initial.id,target)
        fragment.showNow(activity.supportFragmentManager,"private-description");settle()
        val input=requireNotNull(fragment.dialog.findViewById<EditText>(R.id.edit_text_description))
        until("real initial Room description reaches actual input"){input.text.toString()==target.description}
        return fragment to input
    }
    private fun begin(fragment:EditAttachmentDialog,input:EditText,value:String=raw):Pair<AlertDialog,Write> {
        val origin=fragment.dialog;input.setText(value);origin.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        // Run real queued UI messages one at a time. Stop as soon as its original listener
        // dismisses, before the later FragmentManager removal clears the real VM store.
        var observed=held.writes.tryReceive().getOrNull()
        val deadline=System.nanoTime()+5_000_000_000L
        while(observed==null && origin.isShowing && System.nanoTime()<deadline) {
            shadowOf(Looper.getMainLooper()).runOneTask();Thread.yield()
            observed=held.writes.tryReceive().getOrNull()
        }
        val write=observed ?: runBlocking{withTimeout(5000){held.writes.receive()}};calls+=write
        assertEquals(initial.id,write.id);assertEquals(target,write.target);assertEquals(value,write.description)
        return origin to write
    }
    private fun row()=runBlocking{requireNotNull(db.noteDao.getById(initial.id).first())}
    private fun finish(write:Write):Throwable? {
        write.permit.complete(Unit)
        val error=runBlocking{runCatching{withTimeout(5000){write.finished.await()}}.exceptionOrNull()}
        // SQL has already finished; now drive the real VM Deferred completion/UI delivery.
        until("actual VM command finishes"){write.owner.isCompleted}
        return error
    }

    @Test fun actualSaveMustKeepDialogAndVmAliveUntilOwnedLocalCommit() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        assertEquals(initial,row());assertTrue("actual Save dismissed before the held LOCAL write",origin.isShowing)
        assertFalse(write.owner.isCompleted)
        assertNull(finish(write));until("unchanged saved input closes only after commit"){!origin.isShowing}
        assertEquals(raw,row().attachments.single{it.localKey==target.localKey}.description)
    }
    @Test fun actualCaptureAbortKeepsEditableRawInputAndReportsLocalFailure() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        val before=row();val captures=runBlocking{db.nodusDao.captures("c")}
        for(event in listOf("INSERT","UPDATE"))db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_private_description_${event.lowercase()} BEFORE $event ON nodus_captures BEGIN SELECT RAISE(ABORT,'private_description_fixture'); END")
        val error=finish(write);assertNotNull(error);assertEquals(before,row());assertEquals(captures,runBlocking{db.nodusDao.captures("c")})
        assertTrue("capture rollback must keep the actual dialog",origin.isShowing)
        assertEquals(raw,input.text.toString());assertTrue(input.isEnabled);assertNotNull(input.error)
    }
    @Test fun providerChangeAtActualHeldPrivateWriteKeepsDialogAndInputWithoutFallback() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        selected=false;runBlocking{preferences.set(CloudService.NEXTCLOUD)};val before=row()
        assertEquals("nodus_storage_selection_changed",finish(write)?.message);assertEquals(before,row())
        assertTrue("provider rejection must keep the actual dialog",origin.isShowing);assertEquals(raw,input.text.toString());assertNotNull(input.error)
    }
    @Test fun currentSharedScopeAtActualHeldPrivateWriteKeepsInputInsteadOfRetargetingForm() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        runBlocking{db.noteDao.updateNodusPreservingText(row().copy(isLocalOnly=false).toEntity())};val before=row()
        assertEquals("nodus_attachment_description_scope_changed",finish(write)?.message);assertEquals(before,row())
        assertTrue("private-scope rejection must keep the actual dialog",origin.isShowing);assertEquals(raw,input.text.toString());assertNotNull(input.error)
    }
    @Test fun actualRoomEmissionsMustNotOverwriteNewerUnsavedDialogInput() {
        val(fragment,input)=open();val origin=fragment.dialog;input.setText(raw)
        runBlocking{notes.patchEditorText(initial.id,title="fresh unrelated title")}
        until("real repository emission observed"){held.fetched.any{it.title=="fresh unrelated title"}}
        assertTrue(origin.isShowing);assertEquals("new input lost to a fresh Room emission",raw,input.text.toString())
        assertEquals("fresh unrelated title",row().title)
    }

    @Test fun newerInputAfterHeldCommitStaysEditableAndExplicitNextSaveClosesIt() {
        val(fragment,input)=open();val(origin,first)=begin(fragment,input)
        input.setText("newer input\r\n  ")
        assertNull(finish(first));assertTrue(origin.isShowing);assertEquals("newer input\r\n  ",input.text.toString())
        assertEquals(raw,row().attachments.single{it.localKey==target.localKey}.description)
        assertTrue(origin.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled);assertTrue(held.writes.tryReceive().isFailure)
        val(_,second)=begin(fragment,input,"newer input\r\n  ")
        assertNull(finish(second));until("latest input may close after own commit"){!origin.isShowing}
        assertEquals("newer input\r\n  ",row().attachments.single{it.localKey==target.localKey}.description)
    }
    @Test fun inputAbaDoesNotMakeAnEarlierCompletionOwnTheNewerEdit() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        input.setText("intermediate");input.setText(raw)
        assertNull(finish(write));assertTrue(origin.isShowing);assertEquals(raw,input.text.toString())
        assertTrue(origin.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled);assertTrue(held.writes.tryReceive().isFailure)
    }
    @Test fun duplicateClicksUseOneHeldWriteAndKeepFreshUnrelatedFieldsAndAlias() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        repeat(3){origin.getButton(AlertDialog.BUTTON_POSITIVE).performClick()};settle()
        assertTrue(held.writes.tryReceive().isFailure);assertFalse(origin.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
        runBlocking{notes.patchEditorText(initial.id,title="new title",content="new source");notes.patchEditorColor(initial.id,NoteColor.Purple)}
        val before=row();assertNull(finish(write));until("one successful write closes"){!origin.isShowing}
        assertEquals(before.copy(attachments=before.attachments.map{if(it.localKey==target.localKey)it.copy(description=raw)else it},modifiedDate=row().modifiedDate),row())
        assertEquals(alias,row().attachments.single{it.localKey==alias.localKey});assertTrue(held.wholeAssertions.isEmpty())
    }
    @Test fun pausedSuccessIsPresentedOnResumeWithoutReplayingTheCommit() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        controller.pause().stop();settle();assertNull(finish(write))
        assertTrue(origin.isShowing);assertFalse(origin.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
        controller.restart().start().resume().visible();settle()
        until("resumed original dialog closes from accounted commit"){!origin.isShowing}
        assertEquals(raw,row().attachments.single{it.localKey==target.localKey}.description);assertTrue(held.writes.tryReceive().isFailure)
    }
    @Test fun pausedSuccessCannotDiscardInputEditedBeforeResume() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        controller.pause().stop();settle();input.setText("newer while paused");assertNull(finish(write))
        controller.restart().start().resume().visible();settle()
        assertTrue(origin.isShowing);assertEquals("newer while paused",input.text.toString())
        assertTrue(origin.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled);assertTrue(held.writes.tryReceive().isFailure)
    }
    @Test fun destroyedAndRecreatedDialogViewCannotReceiveOldCompletion() {
        val(fragment,input)=open();val(old,write)=begin(fragment,input)
        activity.supportFragmentManager.beginTransaction().detach(fragment).commitNow();settle()
        assertFalse(old.isShowing);assertFalse(write.owner.isCancelled)
        activity.supportFragmentManager.beginTransaction().attach(fragment).commitNow();settle()
        val replacement=fragment.dialog;assertNotSame(old,replacement)
        val fresh=requireNotNull(replacement.findViewById<EditText>(R.id.edit_text_description));fresh.setText("replacement input")
        assertNull(finish(write));assertTrue(replacement.isShowing);assertEquals("replacement input",fresh.text.toString())
        assertTrue(held.writes.tryReceive().isFailure)
    }
    @Test fun explicitCancelKeepsOriginalVmCancellationAndNeverClaimsSuccess() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        origin.cancel();settle();until("dialog VM owner cancelled"){write.owner.isCancelled}
        assertFalse(origin.isShowing);assertTrue(finish(write) is CancellationException);assertEquals(initial,row())
        assertTrue(held.writes.tryReceive().isFailure)
    }
    @Test fun failureRetryUsesRetainedInputOnlyAfterExplicitSecondClick() {
        val(fragment,input)=open();val(origin,first)=begin(fragment,input)
        for(event in listOf("INSERT","UPDATE"))db.openHelper.writableDatabase.execSQL("CREATE TRIGGER retry_description_${event.lowercase()} BEFORE $event ON nodus_captures BEGIN SELECT RAISE(ABORT,'retry_fixture'); END")
        assertNotNull(finish(first));assertTrue(origin.isShowing);assertNotNull(input.error);assertTrue(held.writes.tryReceive().isFailure)
        for(event in listOf("insert","update"))db.openHelper.writableDatabase.execSQL("DROP TRIGGER retry_description_$event")
        val(_,second)=begin(fragment,input)
        assertNull(finish(second));until("explicit successful retry closes"){!origin.isShowing}
        assertEquals(raw,row().attachments.single{it.localKey==target.localKey}.description)
    }
    @Test fun observedNodusModeChangedBeforeSaveDoesNotRouteToLegacyWholeWrite() {
        val(fragment,input)=open();fragment.requireArguments().putBoolean("EXPECTED_NODUS",true)
        // Rebuild the actual dialog so the production constructor argument is read before click.
        activity.supportFragmentManager.beginTransaction().detach(fragment).commitNow()
        activity.supportFragmentManager.beginTransaction().attach(fragment).commitNow();settle()
        val origin=fragment.dialog;val current=requireNotNull(origin.findViewById<EditText>(R.id.edit_text_description))
        runBlocking{preferences.set(CloudService.NEXTCLOUD)};selected=false;val before=row();current.setText(raw)
        origin.getButton(AlertDialog.BUTTON_POSITIVE).performClick();until("mode error shown"){current.error!=null}
        assertTrue(origin.isShowing);assertEquals(raw,current.text.toString());assertEquals(before,row())
        assertTrue(held.wholeAssertions.isEmpty());assertTrue(held.writes.tryReceive().isFailure)
    }
    @Test fun activeCommandCancellationShowsUncertaintyAndKeepsInputWithoutSuccess() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        fragment.viewModelStore.clear()
        assertTrue(finish(write) is CancellationException)
        assertTrue(origin.isShowing);assertEquals(raw,input.text.toString());assertEquals(initial,row())
        assertEquals(activity.getString(R.string.private_description_interrupted),input.error.toString())
        assertTrue(origin.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled);assertTrue(held.writes.tryReceive().isFailure)
    }
    @Test fun laterCancelAfterPausedCommitDoesNotReplayOrUndoSavedPrefix() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        controller.pause().stop();settle();assertNull(finish(write));val committed=row()
        origin.cancel();settle();assertFalse(origin.isShowing)
        controller.restart().start().resume().visible();settle()
        assertEquals(committed,row());assertEquals(raw,committed.attachments.single{it.localKey==target.localKey}.description)
        assertTrue(held.writes.tryReceive().isFailure)
    }
    @Test fun emptyDescriptionIsAnExplicitSavedValueNotUnchangedOrTrimmed() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input,"")
        assertNull(finish(write));until("empty description committed before close"){!origin.isShowing}
        assertEquals("",row().attachments.single{it.localKey==target.localKey}.description)
        assertEquals(alias,row().attachments.single{it.localKey==alias.localKey})
    }
    @Test fun disappearedStableReferenceKeepsExistingNoOpAndNeverRetargetsAlias() {
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        runBlocking{notes.removeEditorAttachment(initial.id,target)};val before=row()
        assertNull(finish(write));until("existing no-op command finishes"){!origin.isShowing}
        assertEquals(before.copy(modifiedDate=row().modifiedDate),row());assertEquals(listOf(alias),row().attachments)
        assertTrue(held.wholeAssertions.isEmpty())
    }
    @Test fun pausedSelectedNodusStillCommitsPrivateFieldWithoutLegacyRoutingOrReceiptWait() {
        runBlocking{bridge.deactivate()}
        val(fragment,input)=open();val(origin,write)=begin(fragment,input)
        val before=runBlocking{db.nodusDao.captures("c")}
        assertNull(finish(write));until("paused private local command closes"){!origin.isShowing}
        assertEquals(raw,row().attachments.single{it.localKey==target.localKey}.description)
        assertEquals(before,runBlocking{db.nodusDao.captures("c")});assertTrue(held.wholeAssertions.isEmpty())
    }
    @Test fun legacyDialogUsesSameLocalCompletionAndExistingFalseWholeWriterAssertion() {
        val(fragment,input)=open();selected=false;runBlocking{preferences.set(CloudService.NEXTCLOUD)}
        runBlocking{notes.updateNotes(row().copy(title="legacy title",content="legacy source"),expectedStorage=false)}
        val origin=fragment.dialog;input.setText(raw);origin.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        until("legacy SQL committed before close"){!origin.isShowing}
        assertEquals(listOf(false),held.wholeAssertions.toList());assertTrue(held.writes.tryReceive().isFailure)
        assertEquals(raw,row().attachments.single{it.localKey==target.localKey}.description)
        assertEquals("legacy title",row().title);assertEquals("legacy source",row().content)
    }
}
