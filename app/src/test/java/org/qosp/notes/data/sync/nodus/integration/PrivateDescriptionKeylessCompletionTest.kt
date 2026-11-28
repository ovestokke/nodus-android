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
class PrivateDescriptionKeylessCompletionTest {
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
            val write=Write(notes.single().id,Attachment(),"",currentCoroutineContext()[Job]!!)
            writes.send(write)
            try{write.permit.await();actual.updateNotes(*notes,sync=sync,expectedStorage=expectedStorage);write.finished.complete(Unit)}
            catch(error:Throwable){write.finished.completeExceptionally(error);throw error}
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
        directory=Files.createTempDirectory("nodus-private-description-keyless-room").toFile()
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
            if(this@PrivateDescriptionKeylessCompletionTest::controller.isInitialized){controller.pause().stop().destroy();settle()}
            for(model in models)withTimeout(5000){model.viewModelScope.coroutineContext[Job]!!.join()}
        } finally {
            if(this@PrivateDescriptionKeylessCompletionTest::appScope.isInitialized){appScope.cancel();withTimeout(5000){appScope.coroutineContext[Job]!!.join()}}
            if(this@PrivateDescriptionKeylessCompletionTest::db.isInitialized)db.close()
            stopKoin();Thread.setDefaultUncaughtExceptionHandler(oldHandler)
            if(this@PrivateDescriptionKeylessCompletionTest::directory.isInitialized)println("PRIVATE_DESCRIPTION_KEYLESS_ROOM path=${directory.path}")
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
        until("actual VM command finishes"){write.owner.isCompleted}
        return error
    }


    private fun keylessFixture(group:Int,nodusMode:Boolean,managedBridge:Boolean=true) {
        selected=nodusMode
        runBlocking{preferences.set(if(nodusMode)CloudService.NODUS else CloudService.NEXTCLOUD)}
        if(!managedBridge) {
            val backend=mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing} returns false}
            notes=NoteRepositoryImpl(db.noteDao,db.idMappingDao,db.reminderDao,backend,mockk(relaxed=true),mockk(relaxed=true),SyncScope(appScope),mockk(relaxed=true))
            held=Held(notes)
        }
        target=target.copy(localKey=null,description="original keyless",fileName="selected.bin")
        alias=target.copy(description="first A",fileName="same-path-alias.bin")
        // Explicit pre-normalization/migrated-row fixture, not a new-key minting path.
        val seeded=row().copy(title="plain title",content="plain source",attachments=listOf(alias)+List(group){target.copy()})
        runBlocking{db.noteDao.updateNodusPreservingText(seeded.toEntity())}
        initial=row();assertTrue(initial.attachments.all{it.localKey==null})
        assertEquals(alias.path,target.path);assertFalse(alias.sameReferenceAs(target))
    }
    private fun clickAndObserve(fragment:EditAttachmentDialog,input:EditText,value:String):Write? {
        val origin=fragment.dialog;input.setText(value);origin.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        var write=held.writes.tryReceive().getOrNull()
        val deadline=System.nanoTime()+5_000_000_000L
        while(write==null && input.error==null && origin.isShowing && System.nanoTime()<deadline) {
            shadowOf(Looper.getMainLooper()).runOneTask();Thread.yield()
            write=held.writes.tryReceive().getOrNull()
        }
        write?.let{calls+=it}
        return write
    }
    private fun repeatSave(group:Int,nodusMode:Boolean,managedBridge:Boolean=true) {
        keylessFixture(group,nodusMode,managedBridge)
        val(fragment,input)=open();val origin=fragment.dialog
        val first=requireNotNull(clickAndObserve(fragment,input,"first A"))
        input.setText("newer B")
        assertNull(finish(first));assertTrue(origin.isShowing);assertEquals("newer B",input.text.toString())
        val afterA=row()
        assertEquals(List(group){"first A"},afterA.attachments.drop(1).map{it.description})
        assertEquals("same-path-alias.bin",afterA.attachments.first().fileName)
        if(managedBridge)assertEquals(group+1,afterA.attachments.mapNotNull{it.localKey}.toSet().size)
        else assertTrue(afterA.attachments.all{it.localKey==null})
        val second=clickAndObserve(fragment,input,"newer B")
        if(second!=null)assertNull(finish(second)) else settle()
        val afterB=row()
        val saved=afterB.attachments.drop(1).map{it.description}==List(group){"newer B"}
        val retained=origin.isShowing && input.text.toString()=="newer B" && input.isEnabled && input.error!=null
        assertTrue("Newer keyless input must really save its entire committed reference group OR stay editable with a target-change error, never no-match-success dismissal; saved=$saved retained=$retained showing=${origin.isShowing} group=${afterB.attachments.drop(1).map{it.description}}",saved || retained)
        if(!saved) {
            assertTrue("honest reference/target-change copy",input.error.toString().let{it.contains("reference",true)||it.contains("target",true)})
            assertEquals(afterA.attachments,afterB.attachments)
        }
        assertEquals(afterA.attachments.first(),afterB.attachments.first()) // Same path/A value is not identity.
        assertEquals(afterA.copy(attachments=afterB.attachments,modifiedDate=afterB.modifiedDate),afterB)
    }
    @Test fun nodusNaturalRepeatActuallyPersistsTheWholeCommittedGroup() {
        repeatSave(2,true)
        assertEquals(listOf("newer B","newer B"),row().attachments.drop(1).map{it.description})
    }
    @Test fun ownedResultReturnsOnlyOriginalMatchedStableKeysNotNewEqualValueOrPathAliases() {
        keylessFixture(2,true)
        val proof=runBlocking{notes.patchPrivateAttachmentDescriptionTargets(initial.id,listOf(target),"first A")}
        val first=row();assertEquals(first.attachments.drop(1),proof)
        assertTrue(proof.all{it.localKey!=null});assertEquals(2,proof.map{it.localKey}.toSet().size)
        assertFalse(proof.any{it.localKey==first.attachments.first().localKey})
        runBlocking{notes.appendEditorAttachments(initial.id,listOf(proof.first().copy(localKey=null)))}
        val beforeB=row();val lookalike=beforeB.attachments.last()
        assertEquals(proof.first().copy(localKey=null),lookalike.copy(localKey=null))
        val next=runBlocking{notes.patchPrivateAttachmentDescriptionTargets(initial.id,proof,"newer B")}
        val after=row()
        assertEquals(proof.map{it.localKey},next.map{it.localKey})
        assertEquals(listOf("newer B","newer B"),after.attachments.subList(1,3).map{it.description})
        assertEquals(beforeB.attachments.first(),after.attachments.first());assertEquals(lookalike,after.attachments.last())
    }
    @Test fun captureAbortPublishesNoContinuationAndKeepsOriginalKeylessGroupForExplicitRetry() {
        keylessFixture(2,true);val before=row();var proof:List<Attachment>?=null
        for(event in listOf("INSERT","UPDATE"))db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_keyless_${event.lowercase()} BEFORE $event ON nodus_captures BEGIN SELECT RAISE(ABORT,'keyless_fixture'); END")
        val failed=runBlocking{runCatching{proof=notes.patchPrivateAttachmentDescriptionTargets(initial.id,listOf(target),"first A")}}
        assertTrue(failed.isFailure);assertNull(proof);assertEquals(before,row())
        for(event in listOf("insert","update"))db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_keyless_$event")
        val retry=runBlocking{notes.patchPrivateAttachmentDescriptionTargets(initial.id,listOf(target),"first A")}
        assertEquals(2,retry.size);assertEquals(row().attachments.drop(1),retry)
    }
    @Test fun recreatedViewQueuedSaveUsesPredecessorsCommittedGroupWithoutRebindingByValue() {
        keylessFixture(2,true);val(fragment,input)=open();val old=fragment.dialog
        val first=requireNotNull(clickAndObserve(fragment,input,"first A"))
        activity.supportFragmentManager.beginTransaction().detach(fragment).commitNow();settle()
        activity.supportFragmentManager.beginTransaction().attach(fragment).commitNow();settle()
        val origin=fragment.dialog;assertNotSame(old,origin)
        val fresh=requireNotNull(origin.findViewById<EditText>(R.id.edit_text_description));fresh.setText("newer B")
        origin.getButton(AlertDialog.BUTTON_POSITIVE).performClick();settle()
        assertTrue(held.writes.tryReceive().isFailure) // Waits for its original commit/identity, not a second guessed write.
        assertNull(finish(first))
        val second=runBlocking{withTimeout(5000){held.writes.receive()}};calls+=second
        assertNull(finish(second));until("replacement's own exact group commit closes it"){!origin.isShowing}
        assertEquals(listOf("newer B","newer B"),row().attachments.drop(1).map{it.description})
        assertEquals("first A",row().attachments.first().description)
    }
    @Test fun nodusKeylessFirstCommitCannotMakeSecondSaveDiscardNewerInput()=repeatSave(1,true)
    @Test fun nodusEqualKeylessGroupCannotRetargetSamePathAliasOrSaveOnlyOneMember()=repeatSave(2,true)
    @Test fun legacyManagedKeylessFirstCommitCannotDismissUnsavedNewerInput()=repeatSave(1,false)
    @Test fun legacyManagedEqualKeylessGroupCannotRebindByPathOrValue()=repeatSave(2,false)
    @Test fun legacyWithoutBridgeKeylessDescriptionChangeAlsoNeedsAValidRepeatTarget()=repeatSave(1,false,false)
    @Test fun legacyWithoutBridgeEqualGroupMustSaveAllOrRetainNewerInput()=repeatSave(2,false,false)
}
