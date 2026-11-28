package org.qosp.notes.data.sync.nodus.integration

import androidx.lifecycle.viewModelScope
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
import org.qosp.notes.data.dao.NoteDao
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.repo.*
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.ActivityViewModel
import org.qosp.notes.ui.utils.collect
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/** Source-traced menu dispatch with actual owned SQL, Room, editor VM and Window shadow; not native gestures. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusEditorFlagCompletionTest(private val markdown:Boolean,private val enabled:Boolean) {
    companion object {@JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name="markdown={0},enabled={1}") fun cases()=listOf(arrayOf<Any>(true,true),arrayOf<Any>(true,false),arrayOf<Any>(false,true),arrayOf<Any>(false,false))}
    private lateinit var dir:File;private lateinit var db:AppDatabase;private lateinit var scope:CoroutineScope
    private lateinit var notes:NoteRepositoryImpl;private lateinit var repository:NoteRepository;private lateinit var model:ActivityViewModel;private lateinit var prefs:PreferenceRepository
    private lateinit var initial:Note;private var selected=true;private var failSql=false;private var originCurrent=true
    private lateinit var activity:org.robolectric.android.controller.ActivityController<androidx.activity.ComponentActivity>
    private val release=CompletableDeferred<Unit>();private val calls=Channel<Write>(Channel.UNLIMITED);private val writes=java.util.concurrent.CopyOnWriteArrayList<Write>()
    private val results=ConcurrentLinkedQueue<ActivityViewModel.NoteLifecycleResult>();private val actualSql=ConcurrentLinkedQueue<Long>()
    private var holdText=false;private var editorStore:androidx.lifecycle.ViewModelStore?=null;private var activityStopped=false
    private val textCalls=Channel<TextWrite>(Channel.UNLIMITED);private val textWrites=java.util.concurrent.CopyOnWriteArrayList<TextWrite>()
    private class TextWrite(val owner:Job){val permit=CompletableDeferred<Unit>();val finished=CompletableDeferred<Throwable?>()}
    private lateinit var integration:NodusIntegrationState;private lateinit var captures:List<NodusLocalCapture>
    private class Write(val owner:Job,val id:Long,val value:Boolean){val finished=CompletableDeferred<Throwable?>()}
    private fun desired(n:Note,value:Boolean=enabled)=if(markdown)n.copy(isMarkdownEnabled=value)else n.copy(screenAlwaysOn=value)
    private fun flag(n:Note)=if(markdown)n.isMarkdownEnabled else n.screenAlwaysOn
    private fun applyWindow(value:Boolean){if(value)activity.get().window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)else activity.get().window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)}
    private fun windowFlag()=activity.get().window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    @Before fun setup():Unit=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher());dir=Files.createTempDirectory("nodus-editor-flag-completion-room").toFile();db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(dir,"notes.db").path).allowMainThreadQueries().build();scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val cfg=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device");val bridge=NodusAppBridge(db,{selected}){cfg};db.nodusDao.createConnection(NodusConnection("c",cfg.origin.toString(),"owner","device","epoch",realmId="synthetic-realm"));bridge.activate("c")
        val dao=object:NoteDao by db.noteDao {
            override suspend fun patchActivityMarkdown(noteId:Long,enabled:Boolean,modified:Long):Int {val n=db.noteDao.patchActivityMarkdown(noteId,enabled,modified);actualSql+=noteId;if(failSql){assertEquals(enabled,db.noteDao.getById(noteId).first()!!.isMarkdownEnabled);throw android.database.sqlite.SQLiteException("synthetic_flag_after_sql")};return n}
            override suspend fun patchActivityScreenAlwaysOn(noteId:Long,enabled:Boolean):Int {val n=db.noteDao.patchActivityScreenAlwaysOn(noteId,enabled);actualSql+=noteId;if(failSql){assertEquals(enabled,db.noteDao.getById(noteId).first()!!.screenAlwaysOn);throw android.database.sqlite.SQLiteException("synthetic_flag_after_sql")};return n}
        }
        notes=NoteRepositoryImpl(dao,db.idMappingDao,db.reminderDao,mockk<BackendProvider>(relaxed=true).also{every{it.isSyncing}returns false},mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true),bridge)
        val id=notes.insertNote(desired(Note(title="\uFEFFflag title  ",content="\uFEFFsource\r\n\u0000  ",creationDate=100,modifiedDate=200),!enabled));db.nodusDao.existingRootFixture(id,"flag-map","flag-wire","flag-key");initial=requireNotNull(notes.getById(id).first());integration=requireNotNull(db.nodusDao.integration());captures=db.nodusDao.allCaptures()
        repository=object:NoteRepository by notes {
            private suspend fun held(id:Long,value:Boolean,write:suspend()->Unit){val w=Write(currentCoroutineContext()[Job]!!,id,value);writes+=w;calls.send(w);try{release.await();write();w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}}
            override suspend fun patchActivityMarkdown(noteId:Long,enabled:Boolean)=held(noteId,enabled){notes.patchActivityMarkdown(noteId,enabled)}
            override suspend fun patchActivityScreenAlwaysOn(noteId:Long,enabled:Boolean)=held(noteId,enabled){notes.patchActivityScreenAlwaysOn(noteId,enabled)}
            override suspend fun patchEditorText(noteId:Long,title:String?,content:String?){val w=TextWrite(currentCoroutineContext()[Job]!!);textWrites+=w;textCalls.send(w);try{if(holdText)w.permit.await();notes.patchEditorText(noteId,title,content);w.finished.complete(null)}catch(t:Throwable){w.finished.complete(t);throw t}}
        }
        prefs=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true));prefs.set(CloudService.NODUS);model=ActivityViewModel(repository,NotebookRepository(db.notebookDao,notes,bridge),prefs,mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),mockk(relaxed=true),SyncScope(scope),mockk(relaxed=true))
        activity=org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup();applyWindow(initial.screenAlwaysOn)
    }
    @After fun close():Unit=runBlocking {release.complete(Unit);textWrites.forEach{it.permit.complete(Unit)};editorStore?.clear();model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin();scope.cancel();scope.coroutineContext[Job]!!.join();db.close();if(activityStopped)activity.destroy()else activity.pause().stop().destroy();Dispatchers.resetMain();println("EDITOR_FLAG_COMPLETION_PRIVATE_ROOM markdown=$markdown enabled=$enabled path=${dir.path}")}
    private fun rawClick():Job=if(markdown)model.requestNoteMarkdown(listOf(initial),enabled){results+=it}else model.requestNoteScreenAlwaysOn(listOf(initial),enabled){results+=it}
    private suspend fun editor():org.qosp.notes.ui.editor.EditorViewModel {
        val e=org.qosp.notes.ui.editor.EditorViewModel(repository,NotebookRepository(db.notebookDao,notes),prefs);val store=androidx.lifecycle.ViewModelStore().also{editorStore=it};val factory=object:androidx.lifecycle.ViewModelProvider.Factory{@Suppress("UNCHECKED_CAST")override fun<T:androidx.lifecycle.ViewModel>create(modelClass:Class<T>):T=e as T};androidx.lifecycle.ViewModelProvider(store,factory)[org.qosp.notes.ui.editor.EditorViewModel::class.java];e.initialize(initial.id,"","",emptyList(),false,null);withTimeout(5000){e.data.first{it.note?.id==initial.id}};return e
    }
    private fun request(rows:List<Note>,expected:Boolean?=null)=if(markdown)model.requestNoteMarkdown(rows,enabled,expected){results+=it}else model.requestNoteScreenAlwaysOn(rows,enabled,expected){results+=it}
    private suspend fun unchanged(){assertEquals(initial,notes.getById(initial.id).first());assertEquals(integration,db.nodusDao.integration());assertEquals(captures,db.nodusDao.allCaptures())}
    @Test fun heldFlagCannotClaimCompletionOrChangeWindowBeforeOwnedCommit():Unit=runBlocking {
        val action=rawClick();val early=windowFlag();val held=withTimeout(5000){calls.receive()};assertEquals(enabled,held.value);unchanged();release.complete(Unit);withTimeout(5000){action.join();held.owner.join()};assertNull(held.finished.await())
        val current=requireNotNull(notes.getById(initial.id).first());assertEquals(enabled,flag(current));assertEquals(if(markdown)desired(initial).copy(modifiedDate=current.modifiedDate)else desired(initial),current)
        if(!markdown)assertEquals("Window must not optimistically acknowledge a held write",initial.screenAlwaysOn,early)
        assertEquals(listOf(initial.id),results.single().committedIds)
    }
    @Test fun ownedPostSqlRollbackReturnsFailureRatherThanEscaping() {
        var escaped:android.database.sqlite.SQLiteException?=null;var error:Throwable?=null;var checked=false
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            failSql=true;val action=rawClick();val held=withTimeout(5000){calls.receive()};release.complete(Unit);error=withTimeout(5000){held.finished.await()};withTimeout(5000){action.join();held.owner.join()};assertEquals("synthetic_flag_after_sql",error?.message);assertEquals(listOf(initial.id),actualSql.toList());unchanged();checked=true
        }}}catch(t:android.database.sqlite.SQLiteException){escaped=t}
        assertTrue(checked);assertNull("Flag rollback must be an ordinary local outcome",escaped);assertSame(error,results.single().failures[initial.id]);assertTrue(results.single().committedIds.isEmpty())
    }
    @Test fun heldProviderFlipCannotFallbackOrEscapeIntoEditor() {
        var escaped:IllegalStateException?=null;var error:Throwable?=null;var checked=false
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){
            val action=rawClick();val held=withTimeout(5000){calls.receive()};prefs.set(CloudService.NEXTCLOUD);selected=false;release.complete(Unit);error=withTimeout(5000){held.finished.await()};withTimeout(5000){action.join();held.owner.join()};assertEquals("nodus_storage_selection_changed",error?.message);assertTrue(actualSql.isEmpty());unchanged();checked=true
        }}}catch(t:IllegalStateException){escaped=t}
        assertTrue(checked);assertNull("Flag provider rejection must have honest local feedback",escaped);assertSame(error,results.single().failures[initial.id]);assertTrue(results.single().committedIds.isEmpty())
    }
    @Test fun screenRollbackCannotLeaveTheOriginalWindowShowingAnUncommittedFlag() {
        if(markdown)return
        var escaped:android.database.sqlite.SQLiteException?=null
        try{runTest{Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler));withContext(Dispatchers.Default){failSql=true;val action=rawClick();val held=withTimeout(5000){calls.receive()};release.complete(Unit);withTimeout(5000){held.finished.await();action.join();held.owner.join()};unchanged()}}}catch(t:android.database.sqlite.SQLiteException){escaped=t}
        assertEquals("Failed screen flag must retain the persisted window value",initial.screenAlwaysOn,windowFlag());assertNull(escaped)
    }
    @Test fun currentFieldsAndEachFieldsActualDateCaptureSemanticsArePreserved():Unit=runBlocking {
        val action=request(listOf(initial));withTimeout(5000){calls.receive()};notes.patchEditorText(initial.id,"\uFEFFnew current title","\uFEFFnew current body\r\n\u0000  ");val current=requireNotNull(notes.getById(initial.id).first());val before=requireNotNull(db.nodusDao.integration());val beforeCaptures=db.nodusDao.allCaptures();release.complete(Unit);val result=withTimeout(5000){action.await()};val after=requireNotNull(notes.getById(initial.id).first());assertEquals(listOf(initial.id),result.committedIds);assertEquals(if(markdown)desired(current).copy(modifiedDate=after.modifiedDate)else desired(current),after)
        if(markdown){assertTrue(after.modifiedDate>=current.modifiedDate);assertEquals(before.generation+1,db.nodusDao.integration()!!.generation);assertEquals(beforeCaptures.size+1,db.nodusDao.allCaptures().size)}else{assertEquals(before,db.nodusDao.integration());assertEquals(beforeCaptures,db.nodusDao.allCaptures())}
    }
    @Test fun editorBarrierDrainsRawInputBeforeFlagAndKeepsLaterInputInOpenEditor():Unit=runBlocking {
        holdText=true;val e=editor();val raw="\uFEFFbefore flag\r\n\u0000  ";val later="\uFEFFlater flag input\r\n\u0000  ";e.setNoteContent(raw);val text=withTimeout(5000){textCalls.receive()};var action:Deferred<ActivityViewModel.NoteLifecycleResult>?=null
        val prep=e.onBackRequested(prepareLocalInput={e.flushVisibleInput(initial.id,initial.title,raw,null);true}){action=request(listOf(initial),true);false};assertTrue(calls.tryReceive().isFailure);text.permit.complete(Unit);withTimeout(5000){prep!!.join();text.owner.join()};withTimeout(5000){calls.receive()};e.setNoteContent(later);val next=withTimeout(5000){textCalls.receive()};release.complete(Unit);withTimeout(5000){action!!.await()};assertEquals(later,e.localContentInput(initial.id));next.permit.complete(Unit);withTimeout(5000){next.owner.join()};assertEquals(later,notes.getById(initial.id).first()!!.content);assertEquals(enabled,flag(notes.getById(initial.id).first()!!))
    }
    @Test fun failedInputPreparationKeepsRawInputAndDoesNotSubmitAFlag():Unit=runBlocking {
        holdText=true;val e=editor();val raw="\uFEFFretained failed preparation\r\n\u0000  ";db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_flag_prep_insert BEFORE INSERT ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_flag_prep'); END");db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_flag_prep_update BEFORE UPDATE ON nodus_captures BEGIN SELECT RAISE(ABORT,'synthetic_flag_prep'); END");e.setNoteContent(raw);val text=withTimeout(5000){textCalls.receive()};var submitted=false;val kept=CompletableDeferred<Unit>();val prep=e.onBackRequested(prepareLocalInput={e.flushVisibleInput(initial.id,initial.title,raw,null);true},onLocalFailure={kept.complete(Unit)}){submitted=true;request(listOf(initial),true);false};text.permit.complete(Unit);withTimeout(5000){kept.await();prep!!.join()};assertFalse(submitted);assertTrue(calls.tryReceive().isFailure);assertEquals(raw,e.localContentInput(initial.id));unchanged()
    }
    @Test fun cancellationBeforeOwnedSqlCannotAcknowledgeFlagOrWindow():Unit=runBlocking {
        val action=request(listOf(initial));val held=withTimeout(5000){calls.receive()};action.cancelAndJoin();assertTrue(held.finished.await() is CancellationException);assertTrue(results.isEmpty());assertTrue(actualSql.isEmpty());unchanged();assertEquals(initial.screenAlwaysOn,windowFlag())
    }
    @Test fun legacyKeepsItsOwnDatesAndOrderedPrefixStop():Unit=runBlocking {
        val ids=(1..3).map{notes.insertNote(desired(Note(title="legacy flag $it",content="plain $it",modifiedDate=300+it.toLong()),!enabled))};val rows=ids.map{requireNotNull(notes.getById(it).first())};val beforeLegacy=db.nodusDao.integration();prefs.set(CloudService.NEXTCLOUD);selected=false;db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_legacy_flag BEFORE UPDATE ON notes WHEN NEW.id=${ids[1]} BEGIN SELECT RAISE(ABORT,'synthetic_legacy_flag'); END");val result=withTimeout(5000){request(rows,false).await()};assertFalse(result.nodus);assertEquals(listOf(ids[0]),result.committedIds);assertEquals(setOf(ids[1],ids[2]),result.failures.keys);assertSame(result.failures[ids[1]],result.failures[ids[2]]);val after=notes.getById(ids[0]).first()!!;assertEquals(if(markdown)desired(rows[0]).copy(modifiedDate=after.modifiedDate)else desired(rows[0]),after);if(markdown)assertTrue(after.modifiedDate>rows[0].modifiedDate);assertEquals(rows[1],notes.getById(ids[1]).first());assertEquals(rows[2],notes.getById(ids[2]).first());assertTrue(calls.tryReceive().isFailure);assertEquals(beforeLegacy,db.nodusDao.integration())
    }
    @Test fun actualStartedOwnerRoomObserverAppliesOnlyCommittedScreenValue():Unit=runBlocking {
        if(markdown)return@runBlocking
        val seen=Channel<Boolean>(Channel.UNLIMITED);notes.getById(initial.id).collect(activity.get()){n->n?.let{applyWindow(it.screenAlwaysOn);seen.send(it.screenAlwaysOn)}};withTimeout(5000){seen.receive()};val action=request(listOf(initial));withTimeout(5000){calls.receive()};assertEquals(initial.screenAlwaysOn,windowFlag());release.complete(Unit);withTimeout(5000){action.await();while(seen.receive()!=enabled){}};assertEquals(enabled,windowFlag())
    }
    @Test fun stoppedOriginalOwnerCannotTransferLateScreenEffectToAnotherScreen():Unit=runBlocking {
        if(markdown)return@runBlocking
        val seen=Channel<Boolean>(Channel.UNLIMITED);notes.getById(initial.id).collect(activity.get()){n->n?.let{applyWindow(it.screenAlwaysOn);seen.send(it.screenAlwaysOn)}};withTimeout(5000){seen.receive()};val action=request(listOf(initial));withTimeout(5000){calls.receive()};activity.pause().stop();activityStopped=true;applyWindow(!enabled);release.complete(Unit);withTimeout(5000){action.await()};assertEquals(enabled,notes.getById(initial.id).first()!!.screenAlwaysOn);assertEquals("Stopped owner's observer must not inherit another screen's window",!enabled,windowFlag())
    }
}
