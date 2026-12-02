package org.qosp.notes.data.sync.nodus.integration

import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.msoul.datastore.defaultOf
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.sync.nodus.NodusConfiguration
import org.qosp.notes.data.sync.nodus.NodusOrigin
import org.qosp.notes.data.sync.nodus.storage.NodusConnection
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** Counts actual Room SQL, not duration or a mock DAO invocation estimate. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class NodusCaptureRootReadTest {
    private lateinit var db:AppDatabase
    private lateinit var bridge:NodusAppBridge
    private lateinit var directory:File
    private val recording=AtomicBoolean(false)
    private val rootReads=Collections.synchronizedList(mutableListOf<String>())
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-capture-root-read").toFile()
        Files.setPosixFilePermissions(directory.toPath(),PosixFilePermissions.fromString("rwx------"))
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"notes.db").path)
            .allowMainThreadQueries()
            .setQueryCallback({sql,args ->
                if(recording.get() && sql.trimStart().startsWith("SELECT",ignoreCase=true) && sql.contains("nodus_mappings",ignoreCase=true)) rootReads.add("$sql args=$args")
            },Executor{it.run()})
            .build()
        val config=NodusConfiguration(NodusOrigin.parse("https://notes.example"),"synthetic","epoch","device")
        bridge=NodusAppBridge(db){config}
        db.nodusDao.createConnection(NodusConnection("c",config.origin.toString(),"owner","device","epoch",realmId="realm-fixture"));bridge.activate("c")
    }
    @After fun close(){db.close();println("CAPTURE_ROOT_READ_PRIVATE_ROOM path=${directory.path}")}
    @Test fun rootReadQueriesStayConstantWhenExistingNoteCountGrows():Unit=runBlocking {
        suspend fun add(index:Int)=bridge.mutate { db.noteDao.insertNodusPreservingText(Note(title="note $index",content="\uFEFFexact $index\r\n",creationDate=100,modifiedDate=200).toEntity()) }
        suspend fun count():List<String> {
            val rows=db.noteDao.getAll(defaultOf()).first();val roots=db.nodusDao.mappings("c");val captures=db.nodusDao.captures("c");val integration=db.nodusDao.integration()
            rootReads.clear();recording.set(true)
            try{bridge.mutate { /* Existing-note NOOP, using the real graph/capture path. */ }}finally{recording.set(false)}
            val actual=rootReads.toList()
            assertEquals(rows,db.noteDao.getAll(defaultOf()).first());assertEquals(roots,db.nodusDao.mappings("c"))
            assertEquals(captures,db.nodusDao.captures("c"));assertEquals(integration,db.nodusDao.integration())
            return actual
        }
        add(1);val one=count()
        for(index in 2..6)add(index)
        val six=count()
        println("CAPTURE_ROOT_READ_SQL one_note=${one.size} six_notes=${six.size} one=$one six=$six no_row_mapping_capture_generation_changes=true")
        assertEquals(2,one.size) // One root query before and one after the mutation.
        assertEquals("Existing-note graph root reads must stay constant as the note count grows",one.size,six.size)
    }
}
